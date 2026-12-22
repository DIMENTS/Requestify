package nl.diments.requestify.core.overlay

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The overlay's one port, next to the Spotify login's: the link in OBS holds it, so it never changes. Below 49152,
 * where Windows hands out ports of its own accord.
 */
const val OVERLAY_PORT = 43822

/**
 * The most pages that can listen at once. Only a page on screen does (`overlay.js`), so there can be more scenes with a
 * source of their own; a browser never has more than six connections to one server. The rest is for the preview, and for
 * pages that just went off screen and are not missed yet.
 */
const val OVERLAY_MAX_PAGES = 8

/**
 * How often a listening page hears something when nothing changes: only then is a page that went away noticed. Soon, as
 * every change of scene can end one page and start another.
 */
private const val KEEP_ALIVE_MS = 2_000L

/** Room for the page's own files beside [OVERLAY_MAX_PAGES] listening pages. */
private const val SHORT_REQUESTS = 8

/**
 * Album art comes straight from Spotify's image servers; everything else from this server. Nothing inline, nothing
 * framed, nothing sent anywhere.
 */
private const val CONTENT_SECURITY_POLICY =
    "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; " +
        "img-src https://i.scdn.co https://*.scdn.co https://*.spotifycdn.com; " +
        "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

/**
 * The overlay's local web server: the page's files, and its state as Server-Sent Events, at once and again whenever it
 * changes. Only this PC reaches it (127.0.0.1), it only answers GET, and only for its own address: the `Host` header
 * keeps out a web page whose own domain points here (DNS rebinding), `Sec-Fetch-Site` one that loads it from another
 * site. No CORS header, so no other site can read an answer.
 *
 * Every listening page keeps one thread of a small pool of daemon threads busy; beyond [maxPages] a page is refused (it
 * tries again by itself), and beyond the pool a connection is simply closed.
 */
class OverlayServer(
    /** What the page shows, as JSON. */
    private val state: StateFlow<String>,
    /** The same, for the preview (`/overlay?preview=1`). */
    private val preview: StateFlow<String>,
    private val port: Int = OVERLAY_PORT,
    private val maxPages: Int = OVERLAY_MAX_PAGES,
    private val keepAliveMs: Long = KEEP_ALIVE_MS,
) {
    private var server: HttpServer? = null
    private var threads: ExecutorService? = null
    private val openPages = AtomicInteger()

    /** The port it listens on, or null while it does not run. */
    @get:Synchronized
    val boundPort: Int? get() = server?.address?.port

    /**
     * Starts listening; does nothing while it runs. False when the port is not available: another program has it. Call it
     * from a daemon thread: the server's own thread is one like its creator.
     */
    @Synchronized
    fun start(): Boolean {
        if (server != null) return true
        val address = InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)
        val created = try {
            // Tried with a plain socket first: HttpServer never closes its own when it cannot have the port, and a port
            // that stays taken is tried again and again.
            ServerSocket().use { it.bind(address) }
            HttpServer.create(address, 0)
        } catch (_: IOException) {
            return false
        }
        threads = pool(maxPages + SHORT_REQUESTS).also { created.executor = it }
        created.createContext("/") { exchange -> exchange.use { answer(it) } }
        created.start()
        server = created
        return true
    }

    /** Stops listening and closes every open page's connection; does nothing while it does not run. */
    @Synchronized
    fun stop() {
        server?.stop(0)
        threads?.shutdownNow()
        server = null
        threads = null
    }

    private fun answer(exchange: HttpExchange) {
        val headers = exchange.responseHeaders
        headers["Content-Security-Policy"] = CONTENT_SECURITY_POLICY
        headers["X-Content-Type-Options"] = "nosniff"
        headers["Referrer-Policy"] = "no-referrer"
        headers["Cross-Origin-Resource-Policy"] = "same-origin"
        headers["Cache-Control"] = "no-store" // after an update of Requestify the page is the new one at once
        headers["Connection"] = "close" // an idle connection never keeps a place
        val path = exchange.requestURI.path.removeSuffix("/")
        val file = OverlayFiles.byPath[path]
        when {
            !isOwnAddress(exchange) || isFromAnotherSite(exchange) -> refuse(exchange, 403)
            exchange.requestMethod != "GET" -> {
                headers["Allow"] = "GET"
                refuse(exchange, 405)
            }
            path == EVENTS_PATH -> events(exchange)
            file != null -> {
                headers["Content-Type"] = file.type
                exchange.sendResponseHeaders(200, file.bytes.size.toLong())
                exchange.responseBody.write(file.bytes)
            }
            else -> refuse(exchange, 404)
        }
    }

    private fun refuse(exchange: HttpExchange, status: Int) = exchange.sendResponseHeaders(status, -1)

    private fun isOwnAddress(exchange: HttpExchange): Boolean {
        val host = exchange.requestHeaders["Host"]?.singleOrNull() ?: return false
        val own = exchange.localAddress.port
        return host.equals("127.0.0.1:$own", ignoreCase = true) || host.equals("localhost:$own", ignoreCase = true)
    }

    /** Browsers say themselves which site a request comes from; "none" is a link opened by hand. */
    private fun isFromAnotherSite(exchange: HttpExchange): Boolean =
        exchange.requestHeaders.getFirst("Sec-Fetch-Site").let { it != null && it != "same-origin" && it != "none" }

    private fun events(exchange: HttpExchange) {
        if (openPages.incrementAndGet() > maxPages) {
            openPages.decrementAndGet()
            exchange.responseHeaders["Retry-After"] = "5"
            return refuse(exchange, 503)
        }
        try {
            exchange.responseHeaders["Content-Type"] = "text/event-stream; charset=utf-8"
            exchange.sendResponseHeaders(200, 0)
            val isPreview = exchange.requestURI.rawQuery.orEmpty().split('&').any { it.substringBefore('=') == "preview" }
            stream(exchange, if (isPreview) preview else state)
        } catch (_: IOException) {
            // The page went away, or the server stopped.
        } catch (_: InterruptedException) {
            // The server stopped.
        } finally {
            openPages.decrementAndGet()
        }
    }

    /** Sends the newest [from] for as long as the page listens (a slow one skips what is in between). Never returns. */
    private fun stream(exchange: HttpExchange, from: StateFlow<String>): Nothing {
        val out = exchange.responseBody
        fun send(text: String) {
            out.write(text.toByteArray())
            out.flush()
        }
        // An open page that finds another version here after an update loads itself again.
        send("event: page\ndata: ${OverlayFiles.version}\n\n")
        var sent: String? = null
        while (true) {
            val next = runBlocking { withTimeoutOrNull(keepAliveMs) { from.first { it != sent } } }
            // JSON has no line breaks of its own, so it is always one line of data.
            send(if (next == null) ": still here\n\n" else "data: $next\n\n")
            if (next != null) sent = next
        }
    }

    private companion object {
        const val EVENTS_PATH = "/overlay/events"

        fun pool(size: Int): ExecutorService {
            val number = AtomicInteger()
            return ThreadPoolExecutor(0, size, 30, TimeUnit.SECONDS, SynchronousQueue()) { task ->
                Thread(task, "overlay-${number.incrementAndGet()}").apply { isDaemon = true }
            }
        }
    }
}

/** The page's files, from the app's resources (`src/jvmMain/resources/overlay`). */
private object OverlayFiles {
    class File(val type: String, val bytes: ByteArray)

    val byPath: Map<String, File> = mapOf(
        "/overlay" to file("overlay.html", "text/html; charset=utf-8"),
        "/overlay/overlay.css" to file("overlay.css", "text/css; charset=utf-8"),
        "/overlay/overlay.js" to file("overlay.js", "text/javascript; charset=utf-8"),
    )

    /** Another one for every version of the page. */
    val version: String = MessageDigest.getInstance("SHA-256")
        .apply { byPath.values.forEach { update(it.bytes) } }
        .digest().take(8).joinToString("") { "%02x".format(it) }

    private fun file(name: String, type: String): File =
        File(type, checkNotNull(javaClass.getResourceAsStream("/overlay/$name")) { "missing overlay/$name" }.use { it.readBytes() })
}
