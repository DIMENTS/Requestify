package nl.diments.requestify.core.overlay

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.queue.RequestQueue
import nl.diments.requestify.core.settings.OverlaySettings
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.ThemeMode

/** The overlay as the app runs it: it follows the setting, and the page hears what the app knows. */
class OverlayTest {
    private lateinit var scope: CoroutineScope
    private val settings = MutableStateFlow(Settings(overlay = OverlaySettings(enabled = true, showNext = true)))
    private val nowPlaying = MutableStateFlow<NowPlaying?>(null)
    private val handedOver = MutableStateFlow<Request?>(null)
    private val queue = MutableStateFlow(RequestQueue())
    private val gateOpen = MutableStateFlow(true)

    /** The art each palette was asked for. */
    private val paletteCalls = CopyOnWriteArrayList<String?>()
    private var palette: suspend (String?, ThemeMode) -> OverlayPalette = { art, _ -> testPalette(art ?: "no art") }

    @BeforeTest fun setUp() { scope = CoroutineScope(SupervisorJob() + Dispatchers.Default) }

    @AfterTest fun tearDown() = scope.cancel()

    private fun overlay(port: Int = 0) = Overlay(
        settings, nowPlaying, handedOver, queue, gateOpen,
        palette = { art, mode -> paletteCalls += art; palette(art, mode) },
        scope = scope, port = port, words = { testWords },
    )

    private fun within(block: suspend () -> Unit) = runBlocking { withTimeout(20.seconds) { block() } }

    private suspend fun Overlay.runningPort(): Int = (status.first { it is OverlayStatus.Running } as OverlayStatus.Running).port

    /** The states a page on [port] gets, until [wanted] holds for one. */
    private fun until(port: Int, path: String = "/overlay/events", wanted: (String) -> Boolean): String =
        Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().apply { write("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray()); flush() }
            socket.getInputStream().bufferedReader().lineSequence().first { it.startsWith("data: {") && wanted(it) }
        }

    @Test
    fun followsTheSetting() = within {
        settings.value = Settings()
        val overlay = overlay()
        overlay.start()
        assertEquals(OverlayStatus.Off, overlay.status.value)
        settings.value = Settings(overlay = OverlaySettings(enabled = true))
        val port = overlay.runningPort()
        until(port) { "\"song\":null" in it }
        settings.value = Settings()
        overlay.status.first { it == OverlayStatus.Off }
        assertTrue(runCatching { Socket(InetAddress.getByName("127.0.0.1"), port).close() }.isFailure, "off: nobody listens")
        settings.value = Settings(overlay = OverlaySettings(enabled = true))
        overlay.runningPort()
        overlay.stop()
    }

    @Test
    fun thePageHearsWhatPlaysAndWhatIsNext() = within {
        val overlay = overlay()
        overlay.start()
        val port = overlay.runningPort()
        nowPlaying.value = playing(testRequest("a", name = "PixelPanda"))
        queue.value = RequestQueue(listOf(testRequest("b", name = "nachtuil")))
        until(port) { "PixelPanda" in it && "nachtuil" in it && "i.scdn.co/image/t-a\",\"row\"" in it }
        gateOpen.value = false
        until(port) { "PixelPanda" in it && "nachtuil" !in it }
        nowPlaying.value = playing(testRequest("a"), isPlaying = false)
        until(port) { "\"song\":null" in it }
        until(port, "/overlay/events?preview=1") { "Example song" in it }
        overlay.stop()
    }

    /** Every poll moves the position: the colours are not worked out again for that. */
    @Test
    fun coloursAreWorkedOutOncePerSong() = within {
        val overlay = overlay()
        overlay.start()
        val port = overlay.runningPort()
        nowPlaying.value = playing(testRequest("a"))
        until(port) { "\"card\":\"https://i.scdn.co/image/t-a\"" in it }
        nowPlaying.value = playing(testRequest("a")).copy(progressMs = 61_000)
        until(port) { "\"progressMs\":61000" in it }
        assertEquals(1, paletteCalls.count { it != null })
        overlay.stop()
    }

    @Test
    fun artThatCannotBeReadGivesTheDefaultColours() = within {
        palette = { art, _ -> if (art == null) testPalette("no art") else error("no picture") }
        val overlay = overlay()
        overlay.start()
        nowPlaying.value = playing(testRequest("a"))
        until(overlay.runningPort()) { "Song t-a" in it && "\"card\":\"no art\"" in it }
        overlay.stop()
    }

    @Test
    fun aTakenPortIsSaidAndTriedAgainOnRequest() = within {
        val other = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = other.localPort
        val overlay = overlay(port)
        overlay.start()
        assertEquals(OverlayStatus.PortTaken(port), overlay.status.first { it != OverlayStatus.Off })
        other.close()
        overlay.retry()
        assertEquals(port, overlay.runningPort())
        overlay.stop()
    }

    @Test
    fun startsAgainRightAfterAStop() = within {
        val overlay = overlay()
        repeat(5) {
            overlay.start()
            overlay.start()
            overlay.runningPort()
            overlay.stop()
        }
        overlay.start()
        // The end of the run before never stops this one.
        while (true) if (runCatching { until(overlay.runningPort()) { true } }.isSuccess) break
        delay(200)
        until(overlay.runningPort()) { true }
        overlay.stop()
        overlay.status.first { it == OverlayStatus.Off }
        assertFalse(scope.coroutineContext[kotlinx.coroutines.Job]!!.isCancelled, "nothing threw into the app")
    }
}
