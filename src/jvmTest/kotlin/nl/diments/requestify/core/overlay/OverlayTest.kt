package nl.diments.requestify.core.overlay

import java.io.BufferedReader
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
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

    /** What time it is: just when [playing] was heard. */
    private var clock: () -> Long = { 1_000_000 }
    private var palette: suspend (String?, ThemeMode) -> OverlayPalette = { art, _ -> testPalette(art ?: "no art") }

    @BeforeTest fun setUp() { scope = CoroutineScope(SupervisorJob() + Dispatchers.Default) }

    @AfterTest fun tearDown() = scope.cancel()

    private fun overlay(port: Int = 0, io: CoroutineDispatcher = Dispatchers.IO) = Overlay(
        settings, nowPlaying, handedOver, queue, gateOpen,
        palette = { art, mode -> paletteCalls += art; palette(art, mode) },
        scope = scope, port = port, words = { testWords }, ioDispatcher = io, clock = { clock() },
    )

    private fun within(block: suspend () -> Unit) = runBlocking { withTimeout(20.seconds) { block() } }

    private suspend fun Overlay.runningPort(): Int = (status.first { it is OverlayStatus.Running } as OverlayStatus.Running).port

    /** A page on [port], for as long as [read] reads. */
    private fun <T> page(port: Int, path: String = "/overlay/events", read: BufferedReader.() -> T): T =
        Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().apply { write("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray()); flush() }
            read(socket.getInputStream().bufferedReader())
        }

    /** The next state this page gets for which [wanted] holds. */
    private fun BufferedReader.state(wanted: (String) -> Boolean): String =
        lineWhere { it.startsWith("data: {") && wanted(it) } ?: throw IOException("the connection was closed")

    /** The first state a page on [port] gets for which [wanted] holds. */
    private fun until(port: Int, path: String = "/overlay/events", wanted: (String) -> Boolean): String =
        page(port, path) { state(wanted) }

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

    /** Spotify can be silent for hours; the song it named last then goes by itself, and the next answer shows again. */
    @Test
    fun aSongThatEndedWhileSpotifyIsSilentLeavesThePage() = within {
        clock = System::currentTimeMillis
        val overlay = overlay()
        overlay.start()
        page(overlay.runningPort()) {
            state { "\"song\":null" in it }
            val song = playing(testRequest("a"))
            val overAt = clock() + 1_500
            nowPlaying.value = song.copy(sampledAtEpochMs = overAt - OVERLAY_SONG_GRACE_MS - (song.track.durationMs - song.progressMs))
            state { "Song t-a" in it }
            state { "\"song\":null" in it }
            assertTrue(clock() >= overAt, "not before its time")
            nowPlaying.value = playing(testRequest("b")).copy(sampledAtEpochMs = clock())
            state { "Song t-b" in it }
        }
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
        // The port can still be that of a run before, where nobody listens any more. Only that is tried again.
        while (true) {
            try {
                until(overlay.runningPort()) { true }
                break
            } catch (_: IOException) {
                delay(10)
            }
        }
        overlay.stop()
        overlay.status.first { it == OverlayStatus.Off }
        assertFalse(scope.coroutineContext[kotlinx.coroutines.Job]!!.isCancelled, "nothing threw into the app")
    }

    /**
     * The last steps of a run can take a while on a busy PC. A later one waits for them, also past one between them that
     * was stopped before it began.
     */
    @Test
    fun theEndOfARunNeverStopsALaterOne() = within {
        val io = HoldingDispatcher()
        val overlay = overlay(io = io)
        overlay.start()
        overlay.runningPort()
        val end = io.holdNext()
        overlay.stop()
        val lastSteps = end.await()
        overlay.start()
        delay(100)
        overlay.stop()
        overlay.start()
        delay(300) // long enough for one that does not wait
        lastSteps.run()
        until(overlay.runningPort()) { true }
        overlay.stop()
    }

    /** Runs all it gets on [Dispatchers.IO], but for what [holdNext] keeps for the test to run. */
    private class HoldingDispatcher : CoroutineDispatcher() {
        private val held = AtomicReference<CompletableDeferred<Runnable>?>()

        /** Gets the next task, which waits until the test runs it. */
        fun holdNext() = CompletableDeferred<Runnable>().also(held::set)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            held.getAndSet(null)?.complete(block) ?: Dispatchers.IO.dispatch(context, block)
        }
    }
}
