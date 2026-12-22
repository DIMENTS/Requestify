package nl.diments.requestify.core.donations.streamelements

import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import nl.diments.requestify.core.model.IgnoredReason
import nl.diments.requestify.core.storage.SaveContext
import nl.diments.requestify.core.storage.deleteTestDir
import nl.diments.requestify.core.storage.inCallerSaveContext
import nl.diments.requestify.core.donations.Donation
import nl.diments.requestify.core.donations.DonationCursor
import nl.diments.requestify.core.donations.DonationCursorStore
import nl.diments.requestify.core.donations.DonationCursors
import nl.diments.requestify.core.donations.DonationStatus
import nl.diments.requestify.core.log.LogRecord
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.settings.DonationSourceKind
import nl.diments.requestify.core.storage.JsonFileStore

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class StreamElementsSourceTest {
    private lateinit var dir: Path

    @BeforeTest fun setUp() { dir = createTempDirectory("requestify-se") }
    @AfterTest fun tearDown() { dir.deleteTestDir() }

    private val base = Instant.parse("2026-11-18T20:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()

    private class FakeFeed : AstroFeed {
        override val tips = MutableSharedFlow<JsonObject>(extraBufferCapacity = 16)
        override val state = MutableStateFlow<AstroState>(AstroState.Stopped)
        var starts = 0
        var stops = 0
        override fun start() {
            starts++
            state.value = AstroState.Connecting
        }
        override fun stop() {
            stops++
            state.value = AstroState.Stopped
        }
    }

    private class Sink {
        val calls = mutableListOf<String>()
        val kept = mutableListOf<Donation>()
        val ignored = mutableListOf<Pair<String, IgnoredReason>>()

        /** What was kept on its arrival; while [arriveFails], nothing can be. */
        val arrived = mutableListOf<String>()
        var arriveFails = false

        fun arrive(d: Donation) {
            if (arriveFails) throw IllegalStateException("odd tip")
            arrived += d.id
        }

        /** What was kept for the next start. */
        val forLater = mutableListOf<Donation>()
        var failures = 0

        /** While set, every hand-over waits for it. */
        var hold: CompletableDeferred<Unit>? = null

        suspend fun handle(d: Donation) {
            calls += d.id
            hold?.await()
            if (failures > 0) {
                failures--
                throw IllegalStateException("store busy")
            }
            if (kept.none { it.id == d.id }) kept += d
        }
    }

    private fun cursors() = DonationCursorStore(
        JsonFileStore(dir.resolve("donations.json"), DonationCursors.serializer(), retryDelaysMs = emptyList()) { DonationCursors() },
        inCallerSaveContext(),
    )

    /** A store whose donations.json cannot be read yet (a folder is in its place); [becomesReadable] ends that. */
    private fun TestScope.unreadableCursors(): DonationCursorStore {
        dir.resolve("donations.json").resolve("blocker").createDirectories()
        return DonationCursorStore(
            JsonFileStore(dir.resolve("donations.json"), DonationCursors.serializer(), retryDelaysMs = emptyList()) { DonationCursors() },
            SaveContext(backgroundScope, { now() }, StandardTestDispatcher(testScheduler)),
        )
    }

    /** donations.json can be read again: last connected at [sinceMs]. The store reads it within 5 s. */
    private fun becomesReadable(sinceMs: Long) {
        dir.resolve("donations.json").deleteRecursively()
        dir.resolve("donations.json").writeText("""{"streamElements":{"since":"${iso(sinceMs)}"}}""")
    }

    private fun tip(id: String) = buildJsonObject {
        put("_id", id)
        put("approved", "allowed")
        put("status", "success")
        put("donation", buildJsonObject {
            put("user", buildJsonObject { put("username", "Jan") })
            put("message", "https://open.spotify.com/track/${"A".repeat(22)}")
            put("amount", 3)
            put("currency", "USD")
        })
    }

    private class Run(val source: StreamElementsSource, val feed: FakeFeed, val sink: Sink, val gaps: List<LogRecord.GapNoticed>)

    /** How long the PC slept so far: the clock went on, the app did not. */
    private var slept = 0L

    private fun TestScope.now() = base + testScheduler.currentTime + slept

    private fun TestScope.start(store: DonationCursorStore = cursors()): Run {
        val feed = FakeFeed()
        val sink = Sink()
        val source = StreamElementsSource(
            feed, sink::arrive, sink::handle, { sink.forLater += it }, store, backgroundScope,
            clock = { now() },
            ignore = { d, reason -> sink.ignored += d.id to reason },
            handling = StandardTestDispatcher(testScheduler),
        )
        val gaps = mutableListOf<LogRecord.GapNoticed>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { source.gaps.collect { gaps += it } }
        source.start()
        runCurrent()
        return Run(source, feed, sink, gaps)
    }

    private fun TestScope.wait(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun gap(from: Long?, to: Long) =
        LogRecord.GapNoticed("gap:STREAMELEMENTS:$to", to, RequestSource.STREAMELEMENTS, from, to)

    @Test
    fun aLiveTipIsHandedOver() = runTest {
        val r = start()
        assertEquals(1, r.feed.starts)
        r.feed.state.value = AstroState.Connected
        r.feed.tips.emit(tip("t1"))
        runCurrent()

        assertEquals(listOf("se-t1"), r.sink.calls)
        assertEquals(DonationStatus.Connected, r.source.health.value.status)
        assertFalse(r.source.health.value.canCatchUp, "tips made while Requestify is off are not picked up")
    }

    @Test
    fun moderatedAndFailedTipsReachTheLog() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        r.feed.tips.emit(JsonObject(tip("m1") + ("approved" to JsonPrimitive("rejected"))))
        r.feed.tips.emit(JsonObject(tip("f1") + ("status" to JsonPrimitive("failed"))))
        runCurrent()
        assertEquals(emptyList(), r.sink.calls, "no request")
        assertEquals(listOf("se-m1" to IgnoredReason.ModerationRejected, "se-f1" to IgnoredReason.TipFailed), r.sink.ignored)
    }

    @Test
    fun aRepeatedTipIsKeptOnce() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        r.feed.tips.emit(tip("t1"))
        r.feed.tips.emit(tip("t1"))
        runCurrent()
        assertEquals(1, r.sink.kept.size)
    }

    @Test
    fun aLostConnectionLogsAGap() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        wait(minute)
        val lost = now()
        r.feed.state.value = AstroState.Disconnected(lost)
        runCurrent()
        assertEquals(DonationStatus.Retrying, r.source.health.value.status)
        wait(3 * minute)
        r.feed.state.value = AstroState.Connected
        runCurrent()

        assertEquals(listOf(gap(lost, now())), r.gaps)
    }

    @Test
    fun aShortBlipIsNoGap() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        r.feed.state.value = AstroState.Disconnected(now())
        wait(5_000)
        r.feed.state.value = AstroState.Connected
        runCurrent()
        assertTrue(r.gaps.isEmpty())
    }

    @Test
    fun theTimeTheAppWasOffLogsAGap() = runTest {
        val store = cursors()
        store.save(DonationSourceKind.StreamElements, DonationCursor(iso(base - 30 * minute))) // last seen connected
        val r = start(store)
        wait(5_000)
        r.feed.state.value = AstroState.Connected
        runCurrent()

        assertEquals(listOf(gap(base - 30 * minute, now())), r.gaps)
    }

    @Test
    fun theLastConnectedMomentIsRemembered() = runTest {
        val store = cursors()
        val r = start(store)
        r.feed.state.value = AstroState.Connected
        wait(2 * minute + 30_000)
        assertEquals(iso(base + 2 * minute), store.get(DonationSourceKind.StreamElements)?.since, "every minute while connected")

        r.source.stop()
        assertEquals(iso(now()), store.get(DonationSourceKind.StreamElements)?.since, "and when it stops")
        assertEquals(1, r.feed.stops)
    }

    @Test
    fun aRefusedJwtSaysSo() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Refused
        runCurrent()
        assertEquals(DonationStatus.KeyRefused, r.source.health.value.status)
    }

    @Test
    fun aSleepLeavesAGap() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        wait(5 * minute)
        val lastBeat = now()
        wait(30_000)
        slept = 600 * minute
        wait(30_000) // the PC is awake: the app notices before the connection does
        val awake = now()
        assertEquals(listOf(gap(lastBeat, awake)), r.gaps)

        r.feed.state.value = AstroState.Disconnected(now())
        wait(1_000)
        r.feed.state.value = AstroState.Connected
        wait(5 * minute)
        assertEquals(1, r.gaps.size, "reported once")
        assertEquals(iso(now()), cursors().get(DonationSourceKind.StreamElements)?.since)
    }

    @Test
    fun aSleepThatTheConnectionNoticesFirstLeavesOneGap() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        wait(5 * minute)
        val lastBeat = now()
        wait(30_000)
        slept = 600 * minute
        r.feed.state.value = AstroState.Disconnected(now())
        wait(1_000)
        r.feed.state.value = AstroState.Connected
        wait(5 * minute)
        assertEquals(listOf(gap(lastBeat, now() - 5 * minute)), r.gaps)
    }

    @Test
    fun aTipReceivedBeforeItStopsIsStillHandedOver() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        val slowSpotify = CompletableDeferred<Unit>()
        r.sink.hold = slowSpotify
        r.feed.tips.emit(tip("t1"))
        runCurrent()
        r.feed.tips.emit(tip("t2")) // waits its turn
        r.source.stop()
        val handled = backgroundScope.launch { r.source.awaitHandled() }
        wait(1_000)
        assertFalse(handled.isCompleted)

        r.source.start() // e.g. a new token was pasted
        r.feed.tips.emit(tip("t3"))
        runCurrent()
        assertEquals(listOf("se-t1"), r.sink.calls, "still one at a time")
        slowSpotify.complete(Unit)
        runCurrent()
        assertEquals(listOf("se-t1", "se-t2", "se-t3"), r.sink.kept.map { it.id })
        assertTrue(handled.isCompleted)
    }

    /** A kill or a power cut can come before its turn, and StreamElements sends a tip once. */
    @Test
    fun aTipIsKeptOnItsArrivalNotInItsTurn() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        r.sink.hold = CompletableDeferred() // a slow Spotify
        r.feed.tips.emit(tip("t1"))
        runCurrent()
        r.feed.tips.emit(tip("t2"))
        r.feed.tips.emit(JsonObject(tip("m1") + ("approved" to JsonPrimitive("rejected"))))
        assertEquals(listOf("se-t1", "se-t2"), r.sink.arrived, "at once, and only what is a tip")
        assertEquals(listOf("se-t1"), r.sink.calls)
    }

    @Test
    fun aTipThatCannotBeKeptOnItsArrivalStillHasItsTurn() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        r.sink.arriveFails = true
        r.feed.tips.emit(tip("t1"))
        r.feed.tips.emit(tip("t2"))
        runCurrent()
        assertEquals(listOf("se-t1", "se-t2"), r.sink.kept.map { it.id })
    }

    @Test
    fun tipsTheExitCannotWaitForAreKept() = runTest {
        val r = start()
        r.feed.state.value = AstroState.Connected
        r.feed.tips.emit(tip("t0"))
        runCurrent()
        val slowSpotify = CompletableDeferred<Unit>()
        r.sink.hold = slowSpotify
        r.feed.tips.emit(tip("t1"))
        runCurrent()
        r.feed.tips.emit(tip("t2"))
        r.feed.tips.emit(JsonObject(tip("m1") + ("approved" to JsonPrimitive("rejected"))))
        r.source.stop()
        r.source.keepUnhandled()
        assertEquals(listOf("se-t1", "se-t2"), r.sink.forLater.map { it.id }, "the one being looked up too")
        assertEquals(listOf("se-m1" to IgnoredReason.ModerationRejected), r.sink.ignored)

        slowSpotify.complete(Unit)
        runCurrent()
        assertEquals(listOf("se-t0"), r.sink.kept.map { it.id }, "not handled as well")
    }

    /** A fatal error blocks the UI thread, the app scope's only one, until the tips are handled. */
    @Test
    fun tipsAreHandledWhileTheAppsOwnThreadWaitsForThem() = runBlocking {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + ui)
        val feed = FakeFeed()
        val handled = CopyOnWriteArrayList<String>()
        val source = StreamElementsSource(feed, {}, { delay(100); handled += it.id }, { fail("kept: $it") }, cursors(), scope, System::currentTimeMillis)
        try {
            val inTime = withContext(ui) {
                source.start()
                feed.tips.emit(tip("t1"))
                feed.tips.emit(tip("t2"))
                source.stop()
                runBlocking { withTimeoutOrNull(3_000) { source.awaitHandled() } }
            }
            assertEquals(listOf("se-t1", "se-t2"), handled.toList())
            assertTrue(inTime != null, "and it does not wait any longer")
        } finally {
            scope.cancel()
            ui.close()
        }
    }

    @Test
    fun aTipTheHandlerFailsOnIsTriedAgain() = runTest {
        val r = start()
        r.sink.failures = 2
        r.feed.state.value = AstroState.Connected
        r.feed.tips.emit(tip("t1"))
        runCurrent()
        assertTrue(r.sink.kept.isEmpty())

        wait(5_000 + 10_000)
        assertEquals(listOf("se-t1"), r.sink.kept.map { it.id }, "a paid tip is never dropped")
        assertEquals(3, r.sink.calls.size)
    }

    @Test
    fun theTimeTheAppWasOffIsReportedOnceItCanBeRead() = runTest {
        val r = start(unreadableCursors())
        wait(2_000)
        r.feed.state.value = AstroState.Connected
        r.feed.tips.emit(tip("t1"))
        runCurrent()
        val connectedAt = now()
        assertEquals(listOf("se-t1"), r.sink.calls, "tips do not wait for the file")
        assertTrue(r.gaps.isEmpty(), "not known yet")

        wait(2 * minute)
        becomesReadable(sinceMs = base - 30 * minute)
        wait(5_000)
        assertEquals(listOf(gap(base - 30 * minute, connectedAt)), r.gaps, "off until it connected")
        assertEquals(DonationStatus.Connected, r.source.health.value.status)
        r.source.stop()
        runCurrent()
        assertEquals(iso(now()), cursors().get(DonationSourceKind.StreamElements)?.since)
    }

    @Test
    fun theTimeTheAppWasOffReadBeforeItConnectsIsOneGap() = runTest {
        val r = start(unreadableCursors())
        r.feed.state.value = AstroState.Disconnected(now())
        becomesReadable(sinceMs = base - 30 * minute)
        wait(5_000)
        assertTrue(r.gaps.isEmpty())
        r.feed.state.value = AstroState.Connected
        runCurrent()
        assertEquals(listOf(gap(base - 30 * minute, now())), r.gaps)
    }
}
