package nl.diments.requestify.core.overlay

import java.io.BufferedReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

/** The overlay's server as a browser on this PC finds it, on a port of its own choice. */
class OverlayServerTest {
    private val state = MutableStateFlow("""{"song":"first"}""")
    private val preview = MutableStateFlow("""{"song":"example"}""")
    private val servers = mutableListOf<OverlayServer>()
    private val client = HttpClient.newHttpClient()

    @AfterTest fun tearDown() = servers.forEach { it.stop() }

    private fun started(maxPages: Int = OVERLAY_MAX_PAGES, keepAliveMs: Long = 10_000) =
        OverlayServer(state, preview, port = 0, maxPages, keepAliveMs).also {
            servers += it
            assertTrue(it.start())
        }

    private fun OverlayServer.get(path: String, vararg headers: Pair<String, String>, method: String = "GET"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$boundPort$path"))
            .method(method, HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(10))
        headers.forEach { (name, value) -> request.header(name, value) }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** Tries until [holds], for 10 s at most. */
    private fun waitFor(what: String, holds: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!holds()) {
            assertTrue(System.nanoTime() < deadline, "still no $what")
            Thread.sleep(50)
        }
    }

    /** A page that listens, line by line. */
    private class Page(port: Int, path: String = "/overlay/events", host: String = "127.0.0.1:$port") : AutoCloseable {
        private val socket = Socket(InetAddress.getByName("127.0.0.1"), port).apply { soTimeout = 10_000 }
        private val lines: BufferedReader = socket.getInputStream().bufferedReader()
        val status: String

        init {
            socket.getOutputStream().apply {
                write("GET $path HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray())
                flush()
            }
            status = lines.readLine().orEmpty().split(' ').getOrElse(1) { "" }
        }

        /** The next line that starts with [prefix], without it; null at the end of the connection. */
        fun next(prefix: String): String? = lines.lineWhere { it.startsWith(prefix) }?.removePrefix(prefix)

        /** The next state (JSON), not the page's version. */
        fun nextState(): String? = next("data: {")?.let { "{$it" }

        override fun close() = socket.close()
    }

    @Test
    fun servesThePageAndItsFiles() {
        val server = started()
        val page = server.get("/overlay")
        assertEquals(200, page.statusCode())
        assertEquals("text/html; charset=utf-8", page.headers().firstValue("Content-Type").get())
        assertEquals("text/css; charset=utf-8", server.get("/overlay/overlay.css").headers().firstValue("Content-Type").get())
        assertEquals("text/javascript; charset=utf-8", server.get("/overlay/overlay.js").headers().firstValue("Content-Type").get())
        assertEquals(200, server.get("/overlay?preview=1").statusCode())
        assertEquals(200, server.get("/overlay/").statusCode())
        assertEquals(404, server.get("/").statusCode())
        assertEquals(404, server.get("/overlay/../settings.json").statusCode())
    }

    /** The policy allows nothing inline, so the page may hold nothing inline: it would silently not work. */
    @Test
    fun thePageHoldsNothingInline() {
        val html = started().get("/overlay").body()
        assertFalse(Regex("<script(?![^>]*\\bsrc=)").containsMatchIn(html), "a script in the page")
        assertFalse(Regex("<style|\\sstyle=|\\son[a-z]+=").containsMatchIn(html), "a style or handler in the page")
    }

    @Test
    fun everyAnswerIsStrictAndSharedWithNobody() {
        val server = started()
        for (path in listOf("/overlay", "/overlay/overlay.js", "/nothing")) {
            val headers = server.get(path).headers()
            val policy = headers.firstValue("Content-Security-Policy").get()
            assertTrue("default-src 'none'" in policy && "unsafe" !in policy, policy)
            assertEquals("nosniff", headers.firstValue("X-Content-Type-Options").get())
            assertEquals("no-store", headers.firstValue("Cache-Control").get())
            assertTrue(headers.map().keys.none { it.lowercase().startsWith("access-control") }, "no CORS header")
        }
    }

    @Test
    fun onlyAnswersGet() {
        val server = started()
        for (method in listOf("POST", "PUT", "DELETE", "OPTIONS")) {
            val answer = server.get("/overlay", method = method)
            assertEquals(405, answer.statusCode(), method)
            assertEquals("GET", answer.headers().firstValue("Allow").get())
        }
    }

    /** DNS rebinding: a web page whose own domain points to this PC sends that domain as the host. */
    @Test
    fun onlyAnswersToItsOwnAddress() {
        val port = started().boundPort!!
        for (host in listOf("evil.example:$port", "evil.example", "127.0.0.1", "127.0.0.1:1", "")) {
            Page(port, host = host).use { assertFalse(it.status == "200", "answered to \"$host\"") }
            Page(port, "/overlay", host).use { assertFalse(it.status == "200", "answered to \"$host\"") }
        }
        Page(port, host = "localhost:$port").use { assertEquals("200", it.status) }
    }

    @Test
    fun aPageOfAnotherSiteGetsNothing() {
        val server = started()
        assertEquals(403, server.get("/overlay", "Sec-Fetch-Site" to "cross-site").statusCode())
        assertEquals(403, server.get("/overlay", "Sec-Fetch-Site" to "same-site").statusCode())
        assertEquals(200, server.get("/overlay", "Sec-Fetch-Site" to "none").statusCode())
        assertEquals(200, server.get("/overlay", "Sec-Fetch-Site" to "same-origin").statusCode())
    }

    @Test
    fun aPageGetsTheStateAtOnceAndEveryChange() {
        Page(started().boundPort!!).use { page ->
            assertEquals("200", page.status)
            assertEquals("page", page.next("event: "), "the page's version first")
            assertTrue(page.next("data: ")!!.isNotEmpty())
            assertEquals(state.value, page.nextState())
            state.value = """{"song":"second"}"""
            assertEquals("""{"song":"second"}""", page.nextState())
        }
    }

    @Test
    fun thePreviewHasItsOwnState() {
        val port = started().boundPort!!
        Page(port, "/overlay/events?preview=1").use { assertEquals(preview.value, it.nextState()) }
    }

    @Test
    fun aQuietPageHearsThatTheServerIsStillThere() {
        Page(started(keepAliveMs = 50).boundPort!!).use { page ->
            page.nextState()
            assertNotNull(page.next(":"))
            assertNotNull(page.next(":"))
        }
    }

    @Test
    fun onePageTooManyIsRefusedUntilAnotherGoes() {
        val port = started(maxPages = 2, keepAliveMs = 50).boundPort!!
        val first = Page(port).also { it.nextState() }
        val second = Page(port).also { it.nextState() }
        Page(port).use { assertEquals("503", it.status) }
        assertEquals("404", Page(port, "/nothing").use { it.status }, "other requests still have room")
        first.close()
        // Noticed when the server next says something.
        waitFor("the place of the page that went away") { Page(port).use { it.status } == "200" }
        second.close()
    }

    @Test
    fun stoppingClosesEveryPageAndThePort() {
        val server = started()
        val port = server.boundPort!!
        Page(port).use { page ->
            page.nextState()
            server.stop()
            assertNull(runCatching { page.nextState() }.getOrNull(), "the connection is closed")
        }
        assertNull(server.boundPort)
        assertTrue(runCatching { Socket(InetAddress.getByName("127.0.0.1"), port).close() }.isFailure, "nobody listens any more")
    }

    /** Its thread hangs in the write. The exit stops the overlay before it saves the rest, so that may never wait for it. */
    @Test
    fun aPageThatStopsReadingHoldsUpNobody() {
        val server = started()
        val port = server.boundPort!!
        fun threads() = Thread.getAllStackTraces().filterKeys { it.name.startsWith("overlay-") }
        Socket().use { stuck ->
            stuck.receiveBufferSize = 4_096
            stuck.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            stuck.getOutputStream().apply { write("GET /overlay/events HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray()); flush() }
            state.value = "x".repeat(16_000_000) // far more than any socket buffer
            var writing = 0
            waitFor("a write that hangs") {
                writing = if (threads().values.any { stack -> stack.any { it.methodName == "write" } }) writing + 1 else 0
                writing == 10 // in a row: no write of a page that reads takes that long
            }
            assertEquals(200, server.get("/overlay").statusCode())
            Page(port, "/overlay/events?preview=1").use { assertEquals(preview.value, it.nextState()) }
            val before = System.nanoTime()
            server.stop()
            assertTrue(System.nanoTime() - before < 2_000_000_000, "stopping waited for the page")
            waitFor("the end of every thread") { threads().isEmpty() }
        }
    }

    @Test
    fun startsAgainAfterAStop() {
        val server = started()
        server.stop()
        server.stop()
        assertTrue(server.start())
        assertTrue(server.start(), "already runs")
        assertEquals(200, server.get("/overlay").statusCode())
        Page(server.boundPort!!).use { assertEquals(state.value, it.nextState()) }
    }

    @Test
    fun aTakenPortIsReportedAndWorksOnceItIsFree() {
        val other = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val server = OverlayServer(state, preview, other.localPort).also { servers += it }
        assertFalse(server.start())
        assertFalse(server.start())
        assertNull(server.boundPort)
        other.close()
        assertTrue(server.start())
        assertEquals(other.localPort, server.boundPort)
    }

    @Test
    fun thePortIsFixedAndNobodyElses() {
        assertTrue(OVERLAY_PORT in 1024 until 49152, "Windows hands out the ports from 49152 to anyone")
        assertFalse(OVERLAY_PORT == nl.diments.requestify.core.spotify.auth.SPOTIFY_REDIRECT_PORT)
    }
}
