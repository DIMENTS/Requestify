package nl.diments.requestify.core.stream

import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import nl.diments.requestify.core.storage.SaveContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.storage.JsonFileStore

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class RequestsGateTest {
    private lateinit var dir: Path

    @BeforeTest fun setUp() { dir = createTempDirectory("requestify-stream") }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private val minute = 60_000L
    private val grace = 10 * minute

    /** How often the end-of-stream clear ran, across every gate of the test. */
    private var cleared = 0

    /** How long the PC slept: the clock went on, the timers did not. */
    private var slept = 0L

    /** Every dispatch of the gates' background saves. */
    private var ioDispatches = 0

    /** A gate on the file in [dir]; calling it again (a restart) builds a second one on the same file. */
    private fun TestScope.gate(
        twitch: MutableStateFlow<Boolean> = MutableStateFlow(true),
        scope: CoroutineScope = backgroundScope,
        session: () -> Boolean = { true },
        onStreamEnded: suspend () -> Unit = { cleared++ },
    ) = RequestsGate(
        file = JsonFileStore(dir.resolve("stream.json"), StreamState.serializer(), retryDelaysMs = emptyList()) { StreamState() },
        twitchConnected = twitch,
        scope = scope,
        clock = { testScheduler.currentTime + slept },
        onStreamEnded = onStreamEnded,
        sessionConnected = session,
        context = SaveContext(scope, { testScheduler.currentTime }, countingIo(StandardTestDispatcher(testScheduler))),
    ).also { it.start() }

    /** Counts [inner]'s dispatches; its virtual-time delays stay (the writer's retries wait on the test clock). */
    @OptIn(InternalCoroutinesApi::class)
    private fun countingIo(inner: CoroutineDispatcher): CoroutineDispatcher = object : CoroutineDispatcher(), Delay by (inner as Delay) {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            ioDispatches++
            inner.dispatch(context, block)
        }
    }

    @Test
    fun aRestartAfterADropInTheSameStreamClearsNothing() = runTest {
        val first = appScope()
        val gate = gate(scope = first)
        gate.onLive(true) // stream.online at 0
        wait(30 * minute)
        gate.onLive(false) // the IRL connection drops
        wait(2 * minute)
        gate.onLive(true) // back within the grace: Twitch's started_at is now this moment
        val reconnectedAt = testScheduler.currentTime
        runCurrent()
        wait(20 * minute)
        first.cancel() // the app restarts (a crash, or a language change)
        val after = gate()
        after.onLive(true, read = true, startedAtMs = reconnectedAt)
        runCurrent()
        assertEquals(0, cleared, "the same stream: no end-of-stream clear, no refunds")
        assertTrue(after.open.value)
    }

    @Test
    fun theHeartbeatTicksOnlyWhileTheSessionIsConnected() = runTest {
        var connected = true
        val gate = gate(session = { connected })
        gate.onLive(true)
        runCurrent()
        wait(minute)
        assertEquals(minute, saved().lastSeenLiveMs)
        connected = false // EventSub lost: nothing tells the app the stream is still live
        wait(3 * minute)
        assertEquals(minute, saved().lastSeenLiveMs, "no heartbeat while the session is down")
    }

    @Test
    fun closedAfterARestartIsNoDecisionUntilTwitchOrTheStreamerSaysSo() = runTest {
        val first = appScope()
        gate(scope = first).onLive(true)
        runCurrent()
        first.cancel() // a crash during the stream

        val second = appScope()
        val after = gate(scope = second)
        runCurrent()
        assertFalse(after.open.value)
        assertFalse(after.openKnown.value)
        after.onLive(true, read = true)
        assertTrue(after.open.value && after.openKnown.value)
        after.onLive(false)
        assertTrue(!after.open.value && after.openKnown.value, "closed, and known")
        runCurrent()
        second.cancel()

        val third = appScope()
        val byHand = gate(scope = third)
        assertFalse(byHand.openKnown.value)
        byHand.toggle()
        assertTrue(byHand.open.value && byHand.openKnown.value)
        runCurrent()
        third.cancel()
        assertTrue(gate().openKnown.value, "still open by hand")
    }

    @Test
    fun aChangeDoesNotWaitForTheFile() = runTest {
        val gate = gate()
        runCurrent()
        val events = mutableListOf<GateEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { gate.events.collect { events += it } }

        gate.onLive(true)
        assertTrue(gate.open.value)
        assertEquals<List<GateEvent>>(listOf(GateEvent.WentLive(0, byRead = false)), events, "the change and its event come at once")
        assertFalse(saved().live, "the file is written in the background")
        runCurrent()
        assertTrue(saved().live)
    }

    @Test
    fun theHeartbeatWritesOffTheCallerThread() = runTest {
        val gate = gate()
        gate.onLive(true)
        runCurrent()
        val before = ioDispatches

        wait(minute)
        assertEquals(minute, saved().lastSeenLiveMs, "the heartbeat saved the time it saw the stream live")
        assertTrue(ioDispatches > before, "through the background writer")
    }

    /** A scope that ends like the app does when it closes: [cancel] it. */
    private fun TestScope.appScope() = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))

    private fun TestScope.wait(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun followsTheStream() = runTest {
        val gate = gate()
        runCurrent()
        assertFalse(gate.open.value, "offline: closed")

        gate.onLive(true)
        assertTrue(gate.open.value, "live: open")

        gate.onLive(false)
        assertFalse(gate.open.value, "offline: closed at once")

        wait(minute)
        gate.onLive(true)
        assertTrue(gate.open.value, "back within the grace: open again")
        assertEquals(0, cleared)
    }

    @Test
    fun shortDropKeepsFreeRequestsAndManualClose() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.toggle()
        assertFalse(gate.open.value)
        assertTrue(gate.status.value.manual)

        gate.onLive(false)
        wait(2 * minute)
        gate.onLive(true)
        assertFalse(gate.open.value, "the manual close survives the drop")
        assertTrue(gate.status.value.manual)
        wait(grace)
        assertEquals(0, cleared, "a drop changes nothing")

        // The real end ends the override; the next start follows the stream again.
        gate.onLive(false)
        wait(grace)
        assertEquals(1, cleared)
        assertFalse(gate.status.value.manual)
        gate.onLive(true)
        assertTrue(gate.open.value)
    }

    @Test
    fun tenMinutesOfflineEndsTheStreamOnce() = runTest {
        val gate = gate()
        gate.onLive(true)
        wait(minute)
        gate.onLive(false)

        wait(5 * minute)
        gate.onLive(false) // the REST check repeats it: the grace does not start again
        wait(5 * minute - 1)
        assertEquals(0, cleared)
        wait(1)
        assertEquals(1, cleared)
        assertFalse(gate.open.value)
        assertNull(gate.status.value.clearAtEpochMs)

        gate.onLive(false)
        wait(60 * minute)
        assertEquals(1, cleared, "exactly one clear per stream end")
    }

    @Test
    fun restartDuringGraceStillClearsOnTime() = runTest {
        val first = appScope()
        val before = gate(scope = first)
        before.onLive(true)
        before.onLive(false)
        wait(5 * minute)
        first.cancel() // the app closes

        val after = gate()
        runCurrent()
        assertFalse(after.open.value)
        assertEquals(grace, after.status.value.clearAtEpochMs)
        wait(5 * minute - 1)
        assertEquals(0, cleared)
        wait(1)
        assertEquals(1, cleared)
    }

    @Test
    fun restartAfterGraceClearsAtStart() = runTest {
        val first = appScope()
        val before = gate(scope = first)
        before.onLive(true)
        before.onLive(false)
        wait(minute)
        first.cancel() // the app closes during the grace and stays off past it
        wait(30 * minute)
        assertEquals(0, cleared)

        val after = gate()
        runCurrent()
        assertEquals(1, cleared)
        assertNull(after.status.value.clearAtEpochMs)

        gate() // another restart: the stream has ended already
        wait(grace)
        assertEquals(1, cleared)
    }

    @Test
    fun manualOpenAfterStreamPostponesClearUntilClosed() = runTest {
        val first = appScope()
        val gate = gate(scope = first)
        gate.onLive(true)
        gate.onLive(false)
        assertTrue(gate.status.value.inGrace)
        wait(3 * minute)
        gate.toggle()
        assertTrue(gate.open.value, "opened by hand after the stream")
        assertTrue(gate.status.value.manual)
        assertTrue(gate.status.value.inGrace, "the stream may still come back")

        wait(7 * minute)
        assertFalse(gate.status.value.inGrace)
        assertEquals(0, cleared, "the clear waits while requests are open")
        assertTrue(gate.open.value)
        assertTrue(gate.status.value.clearPostponed)
        assertNull(gate.status.value.clearAtEpochMs)

        wait(60 * minute)
        first.cancel() // a restart keeps the manual open and the postponed clear
        val after = gate()
        runCurrent()
        assertTrue(after.open.value)
        assertTrue(after.status.value.clearPostponed)
        assertEquals(0, cleared)

        after.toggle()
        runCurrent()
        assertFalse(after.open.value)
        assertEquals(1, cleared, "closing again clears at once")
        assertFalse(after.status.value.clearPostponed)
    }

    @Test
    fun closingAfterAManualOpenAfterTheClearClearsAgain() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.onLive(false)
        wait(grace)
        assertEquals(1, cleared)

        gate.toggle() // a listening party after the stream: free requests come in
        assertTrue(gate.open.value)
        assertTrue(gate.status.value.clearPostponed)
        gate.toggle()
        runCurrent()
        assertFalse(gate.open.value)
        assertEquals(2, cleared, "the close clears what came in while open")
        assertFalse(gate.status.value.clearPostponed)
    }

    @Test
    fun goingLiveCancelsTheClearOwedByAManualOpenAfterTheClear() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.onLive(false)
        wait(grace)
        gate.toggle()

        gate.onLive(true)
        assertFalse(gate.status.value.clearPostponed)
        gate.toggle()
        runCurrent()
        assertFalse(gate.open.value)
        assertEquals(1, cleared, "no clear for a close while live")
    }

    @Test
    fun closingInsideTheGraceLeavesTheClearToTheGraceEnd() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.onLive(false)
        wait(minute)
        gate.toggle()
        assertTrue(gate.status.value.clearPostponed)
        assertNull(gate.status.value.clearAtEpochMs, "the clear waits for the close")

        gate.toggle()
        runCurrent()
        assertEquals(0, cleared)
        assertFalse(gate.status.value.clearPostponed)
        assertEquals(grace, gate.status.value.clearAtEpochMs)

        wait(grace)
        assertEquals(1, cleared, "exactly once, at the grace's end")
    }

    @Test
    fun goingLiveCancelsAPostponedClear() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.onLive(false)
        gate.toggle()
        wait(grace)
        assertTrue(gate.status.value.clearPostponed)

        gate.onLive(true)
        assertTrue(gate.open.value)
        assertFalse(gate.status.value.clearPostponed)
        assertFalse(gate.status.value.manual, "a real start ends the override")
        gate.toggle()
        runCurrent()
        assertEquals(0, cleared)
    }

    @Test
    fun manualOpenWhileOfflineEndsAtNextRealStartAndEnd() = runTest {
        val gate = gate()
        runCurrent()
        assertFalse(gate.open.value)
        gate.toggle()
        assertTrue(gate.open.value)
        assertTrue(gate.status.value.manual)

        gate.onLive(true)
        assertTrue(gate.open.value)
        assertFalse(gate.status.value.manual, "the real start ends the override")

        gate.onLive(false)
        assertFalse(gate.open.value, "follows the stream again: closed at once")
        wait(grace)
        assertEquals(1, cleared)
        assertFalse(gate.open.value)
        assertFalse(gate.status.value.clearPostponed)
    }

    @Test
    fun openDuringADropCountsAsAnOverrideOfTheStreamItReturnsTo() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.onLive(false)
        wait(minute)
        gate.toggle()
        assertTrue(gate.open.value)
        gate.onLive(true)
        assertTrue(gate.open.value)
        assertFalse(gate.status.value.clearPostponed, "the return cancels the clear the open postponed")

        gate.onLive(false)
        assertFalse(gate.open.value, "the stream's end still closes at once")
        wait(grace)
        assertEquals(1, cleared, "and clears: the open was made during this stream")
        assertFalse(gate.status.value.manual)
    }

    @Test
    fun aChangeWhoseFileCannotBeWrittenAppliesAndIsSavedOnceItWorks() = runTest {
        val first = appScope()
        val gate = gate(scope = first)
        gate.onLive(true)
        runCurrent()
        breakWrites()

        gate.onLive(false)
        runCurrent()
        assertFalse(gate.open.value, "closed although the save failed")
        assertEquals(grace, gate.status.value.clearAtEpochMs)
        assertTrue(saved().live, "the file still has the stream live")
        assertEquals("stream.json", gate.saveProblem.value?.file)

        gate.toggle()
        assertTrue(gate.open.value, "a toggle applies at once; its save is retried")

        healWrites()
        wait(minute)
        assertEquals(null, gate.saveProblem.value)
        assertFalse(saved().live, "saved once the file works again")
        assertEquals(true, saved().override)
    }

    @Test
    fun theGraceRunsFromMemoryWhenItCannotBeSaved() = runTest {
        val first = appScope()
        val gate = gate(scope = first)
        gate.onLive(true)
        runCurrent()
        breakWrites()
        gate.onLive(false)

        wait(grace)
        assertEquals(1, cleared)
        assertNull(gate.status.value.clearAtEpochMs)
        assertEquals(StreamState(live = true, lastSeenLiveMs = 0, streamStartedAtEpochMs = 0), saved(), "nothing saved since the stream went live")

        healWrites()
        wait(minute)
        assertEquals(StreamState(live = false, lastSeenLiveMs = 0, streamStartedAtEpochMs = 0), saved(), "the stream's end is saved once the file works")
        first.cancel()
        gate()
        wait(grace)
        assertEquals(1, cleared, "no second clear after a restart")
    }

    @Test
    fun anUnreadableFileIsNeverWrittenOverAndCatchesUpOnceReadable() = runTest {
        val file = dir.resolve("stream.json")
        file.toFile().mkdirs() // reading it fails: not missing, not corrupt
        val gate = gate()
        gate.onLive(true)
        assertTrue(gate.open.value, "events still apply")
        gate.toggle()
        assertTrue(gate.open.value, "a toggle is not applied while the file cannot be read")
        assertTrue(file.toFile().isDirectory, "nothing written over it")

        file.toFile().delete()
        JsonFileStore(file, StreamState.serializer()) { StreamState() }.write(StreamState(openWithoutTwitch = false))
        gate.onLive(false)
        runCurrent()
        assertEquals(StreamState(live = false, offlineSinceMs = 0, openWithoutTwitch = false, lastSeenLiveMs = 0, streamStartedAtEpochMs = 0), saved())
        assertFalse(gate.open.value)
    }

    private fun saved() = JsonFileStore(dir.resolve("stream.json"), StreamState.serializer()) { StreamState() }.read()

    /** Makes writes fail (a directory sits where the temp file goes) until [healWrites]. */
    private fun breakWrites() { dir.resolve("stream.json.tmp").toFile().mkdirs() }
    private fun healWrites() { dir.resolve("stream.json.tmp").toFile().deleteRecursively() }

    @Test
    fun withoutTwitchItIsAPlainRememberedSwitchDefaultOpen() = runTest {
        val twitch = MutableStateFlow(false)
        val first = appScope()
        val gate = gate(twitch, first)
        assertTrue(gate.open.value, "default open")
        assertFalse(gate.status.value.twitch)

        gate.toggle()
        assertFalse(gate.open.value)
        gate.onLive(true)
        assertFalse(gate.open.value, "the stream does not move it")
        runCurrent() // the quit waits for the save
        first.cancel()

        val after = gate(twitch)
        assertFalse(after.open.value, "remembered")
        after.toggle()
        assertTrue(after.open.value)
        assertFalse(after.status.value.manual)

        after.onLive(false)
        twitch.value = true
        runCurrent()
        assertFalse(after.open.value, "with Twitch it follows the stream: offline")
        assertTrue(after.status.value.twitch)
    }

    @Test
    fun statusShowsClearTimeDuringGrace() = runTest {
        val gate = gate()
        gate.onLive(true)
        wait(minute)
        assertNull(gate.status.value.clearAtEpochMs)

        gate.onLive(false)
        val status = gate.status.value
        assertEquals(minute + grace, status.clearAtEpochMs)
        assertFalse(status.open)
        assertFalse(status.live)
        assertTrue(status.twitch)
        assertFalse(status.clearPostponed)

        wait(2 * minute)
        gate.onLive(true)
        assertNull(gate.status.value.clearAtEpochMs)
        assertTrue(gate.status.value.live)
        assertTrue(gate.status.value.open)
    }

    // A stream that was live when the app closed (stream.offline never came).

    @Test
    fun aSavedLiveStreamKeepsRequestsClosedUntilTwitchConfirmsIt() = runTest {
        val first = appScope()
        gate(scope = first).onLive(true)
        runCurrent() // the quit waits for the save
        first.cancel() // the app closes (or crashes, or the PC shuts down) while live

        val after = gate()
        runCurrent()
        assertFalse(after.open.value, "the saved live is a leftover until Twitch confirms it")
        assertFalse(after.status.value.live)
        after.onLive(true, read = true)
        assertTrue(after.open.value)
        assertTrue(after.status.value.live)
        assertEquals(0, cleared)
    }

    @Test
    fun aSavedLiveStreamMayStillRunUntilTwitchTells() = runTest {
        val first = appScope()
        val gate = gate(scope = first)
        assertFalse(gate.status.value.unconfirmed, "no stream on record")
        gate.onLive(true)
        assertFalse(gate.status.value.unconfirmed, "Twitch said so")
        runCurrent()
        first.cancel()

        val second = appScope()
        val after = gate(scope = second)
        assertTrue(after.status.value.unconfirmed)
        after.setMode(RequestsMode.Closed)
        assertTrue(after.status.value.unconfirmed, "closing by hand says nothing about the stream")
        after.onLive(true, read = true)
        assertFalse(after.status.value.unconfirmed)
        runCurrent()
        second.cancel()

        val third = appScope()
        val offline = gate(scope = third)
        assertTrue(offline.status.value.unconfirmed)
        offline.onLive(false, read = true)
        assertFalse(offline.status.value.unconfirmed)
        third.cancel()
    }

    @Test
    fun aSavedLiveStreamThatTwitchNeverConfirmsDoesNotRunForEver() = runTest {
        val first = appScope()
        gate(scope = first).onLive(true)
        runCurrent()
        first.cancel()
        wait(60 * minute)

        val second = appScope()
        val after = gate(scope = second)
        wait(10 * 60 * minute)
        assertTrue(after.status.value.unconfirmed)
        wait(61 * minute)
        assertFalse(after.status.value.unconfirmed, "twelve hours after it was last seen it has most likely ended")
        assertFalse(after.open.value, "requests still wait for Twitch")
        second.cancel()

        assertFalse(gate().status.value.unconfirmed, "nor does a restart begin that anew")
    }

    @Test
    fun aToggleStillOpensWhileTheSavedLiveIsUnconfirmed() = runTest {
        val first = appScope()
        gate(scope = first).onLive(true)
        runCurrent() // the quit waits for the save
        first.cancel()

        val after = gate()
        after.toggle()
        assertTrue(after.open.value, "the streamer's click decides")
        assertTrue(after.status.value.manual)
        after.onLive(true, read = true)
        assertTrue(after.open.value)
        after.toggle()
        assertFalse(after.open.value)
    }

    @Test
    fun aRestartLongAfterTheStreamEndedEndsItAtOnce() = runTest {
        val first = appScope()
        val before = gate(scope = first)
        before.onLive(true)
        before.toggle() // closed by hand during that stream
        wait(5 * minute)
        first.cancel() // closed while live
        wait(60 * minute)

        val after = gate()
        runCurrent()
        after.onLive(false, read = true) // Twitch: offline, since some time
        runCurrent()
        assertEquals(1, cleared, "it ended long ago: its free requests are cleared at once")
        assertNull(after.status.value.clearAtEpochMs)

        wait(2 * minute)
        after.onLive(true) // the next stream, within ten minutes of the restart: not a drop
        assertTrue(after.open.value, "the manual close of the last stream is over")
        assertFalse(after.status.value.manual)
        wait(grace)
        assertEquals(1, cleared)
    }

    @Test
    fun aQuickRestartCarriesOnWithTheGraceFromWhenTheStreamWasLastSeen() = runTest {
        val first = appScope()
        val before = gate(scope = first)
        before.onLive(true)
        wait(5 * minute) // the heartbeat remembers the stream live until now
        first.cancel() // a crash: no stop()
        wait(3 * minute)

        val after = gate()
        after.onLive(false, read = true)
        assertEquals(5 * minute + grace, after.status.value.clearAtEpochMs)
        wait(7 * minute - 1)
        assertEquals(0, cleared)
        wait(1)
        assertEquals(1, cleared)
    }

    @Test
    fun anOfflineEventAfterARestartStartsTheGraceNow() = runTest {
        val first = appScope()
        gate(scope = first).onLive(true)
        runCurrent() // the quit waits for the save
        first.cancel()
        wait(30 * minute)

        val after = gate()
        after.onLive(false) // stream.offline: it went offline just now
        assertEquals(30 * minute + grace, after.status.value.clearAtEpochMs)
        assertEquals(0, cleared)
    }

    @Test
    fun theStreamIsRememberedLiveEveryMinuteAndAtStop() = runTest {
        val gate = gate()
        gate.onLive(true)
        runCurrent()
        assertEquals(0L, saved().lastSeenLiveMs)
        wait(3 * minute)
        assertEquals(3 * minute, saved().lastSeenLiveMs)
        wait(minute / 2)
        gate.stop()
        runCurrent()
        assertEquals(3 * minute + minute / 2, saved().lastSeenLiveMs)
        wait(5 * minute)
        assertEquals(3 * minute + minute / 2, saved().lastSeenLiveMs, "no heartbeat after stop()")

        gate.onLive(false)
        gate.start()
        wait(5 * minute)
        assertEquals(3 * minute + minute / 2, saved().lastSeenLiveMs, "no heartbeat while offline")
    }

    /** Collects [RequestsGate.events] from now on. */
    private fun TestScope.eventsOf(gate: RequestsGate): List<GateEvent> {
        val seen = mutableListOf<GateEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { gate.events.collect { seen += it } }
        return seen
    }

    @Test
    fun eventsFollowEveryChange() = runTest {
        val gate = gate()
        val events = eventsOf(gate)
        runCurrent()

        gate.onLive(true)
        wait(minute)
        gate.toggle() // close by hand
        gate.toggle() // open by hand
        gate.onLive(false)
        wait(grace)

        assertEquals(
            listOf(
                GateEvent.WentLive(0, byRead = false),
                GateEvent.ClosedByHand(minute),
                GateEvent.OpenedByHand(minute),
                GateEvent.WentOffline(minute),
                GateEvent.StreamEnded(minute + grace),
            ),
            events,
        )
        assertEquals(1, cleared)
    }

    @Test
    fun aLiveReadAndADropSayWhatHappened() = runTest {
        val gate = gate()
        val events = eventsOf(gate)
        runCurrent()

        gate.onLive(true, read = true)
        gate.onLive(true) // the same again: nothing new
        gate.onLive(false)
        wait(minute)
        gate.onLive(true) // back within the grace

        assertEquals(
            listOf(GateEvent.WentLive(0, byRead = true), GateEvent.WentOffline(0), GateEvent.WentLive(minute, byRead = false)),
            events,
        )
    }

    @Test
    fun aDropInTheGraceStillHoldsBackAnUpdateAtStart() = runTest {
        val first = gate()
        first.onLive(true)
        wait(5 * minute)
        first.onLive(false) // the stream dropped: the grace runs
        wait(minute)
        first.stop() // the streamer restarts Requestify
        runCurrent()
        val stream = nl.diments.requestify.core.update.streamAtStart(gate(), now = testScheduler.currentTime)
        val at = (stream as? nl.diments.requestify.core.update.StreamAtStart.LastSeenLive)?.atMs
        assertTrue(at != null && at in (4 * minute)..(6 * minute), "the drop is a live moment for the updater: $stream")
    }

    @Test
    fun theUpdaterLearnsWhetherTheFileWasReadable() = runTest {
        assertEquals(false, gate().loadedUnreadable, "a missing file is no problem: no stream seen yet")
        dir.resolve("stream.json").toFile().mkdirs() // reading it fails
        assertEquals(true, gate().loadedUnreadable)
    }

    @Test
    fun loadedLastSeenLiveIsKept() = runTest {
        val first = gate()
        assertNull(first.loadedLastSeenLiveMs, "nothing saved yet")
        first.onLive(true)
        wait(5 * minute)
        first.stop() // the app closes during the stream
        runCurrent() // the quit waits for the save

        val second = gate()
        assertEquals(5 * minute, second.loadedLastSeenLiveMs)
        second.onLive(false)
        second.stop()
        runCurrent()

        assertNull(gate().loadedLastSeenLiveMs, "saved offline: no live moment to report")
    }

    // The PC slept with Requestify running: the clock jumps, nothing else happens.

    private val night = 15 * 60 * minute

    @Test
    fun aStreamAfterASleepLongerThanTheGraceIsANewOne() = runTest {
        val gate = gate()
        val events = eventsOf(gate)
        gate.onLive(true)
        gate.toggle() // closed by hand yesterday
        gate.onLive(false)
        slept = night

        gate.onLive(true)
        runCurrent()
        assertEquals(1, cleared, "yesterday's stream ended")
        assertTrue(gate.open.value, "and its manual close with it")
        assertFalse(gate.status.value.manual)
        assertEquals(listOf(GateEvent.StreamEnded(night), GateEvent.WentLive(night, byRead = false)), events.takeLast(2))
    }

    @Test
    fun aManualOpenAfterTheStreamEndsAtTheNextOneAlsoAfterASleep() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.onLive(false)
        gate.toggle() // a listening party
        slept = night

        gate.onLive(true)
        runCurrent()
        assertEquals(0, cleared, "going live cancels the clear it postponed")
        assertTrue(gate.open.value)
        assertFalse(gate.status.value.manual)
        assertFalse(gate.status.value.clearPostponed)
    }

    @Test
    fun theGraceEndsWithinAMinuteAfterASleep() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.onLive(false)
        wait(minute / 2)
        slept = night
        wait(minute)
        assertEquals(1, cleared)
        assertNull(gate.status.value.clearAtEpochMs)
    }

    @Test
    fun aStreamThatEndedWhileThePcSleptEndsAtOnce() = runTest {
        val gate = gate()
        gate.onLive(true)
        wait(minute)
        slept = night
        wait(minute) // the heartbeat runs before Twitch is asked
        assertEquals(minute, saved().lastSeenLiveMs, "nobody saw the stream live since")

        gate.onLive(false, read = true)
        runCurrent()
        assertEquals(1, cleared)
        assertNull(gate.status.value.clearAtEpochMs, "no new grace")
    }

    @Test
    fun aNewStreamAfterASleepEndsTheOldOne() = runTest {
        val gate = gate()
        gate.onLive(true, read = true, startedAtMs = 0)
        gate.toggle()
        wait(minute)
        slept = night

        gate.onLive(true, read = true, startedAtMs = night)
        runCurrent()
        assertEquals(1, cleared)
        assertTrue(gate.open.value, "the manual close was yesterday's")
    }

    @Test
    fun aStreamThatWentOnWhileThePcSleptCarriesOn() = runTest {
        val gate = gate()
        val events = eventsOf(gate)
        gate.onLive(true, read = true, startedAtMs = 0)
        gate.toggle()
        wait(minute)
        slept = night

        gate.onLive(true, read = true, startedAtMs = 0)
        runCurrent()
        assertEquals(0, cleared)
        assertFalse(gate.open.value, "closed by hand, in this stream")
        assertEquals(2, events.size, "live once, closed once: $events")
        wait(minute)
        assertEquals(night + 2 * minute, saved().lastSeenLiveMs, "the heartbeat goes on")
    }

    @Test
    fun aDropDuringAShortTwitchOutageIsStillTheSameStream() = runTest {
        var connected = true
        val gate = gate(session = { connected })
        gate.onLive(true, read = true, startedAtMs = 0)
        connected = false
        wait(grace - 1)
        gate.onLive(true, read = true, startedAtMs = 5 * minute)
        runCurrent()
        assertEquals(0, cleared)
    }

    // Twitch's events are down while the app is awake: that says nothing about the stream.

    @Test
    fun aDropDuringALongTwitchOutageIsStillTheSameStream() = runTest {
        var connected = true
        val gate = gate(session = { connected })
        gate.onLive(true, read = true, startedAtMs = 0)
        gate.toggle() // closed by hand
        connected = false
        wait(grace + 5 * minute)
        connected = true
        gate.onLive(true, read = true, startedAtMs = minute) // OBS reconnected meanwhile: Twitch counts that as the start
        runCurrent()
        assertEquals(0, cleared, "no end-of-stream clear during a live stream")
        assertFalse(gate.open.value, "closed by hand, in this stream")
        assertTrue(gate.status.value.manual)
        wait(minute)
        assertEquals(grace + 6 * minute, saved().lastSeenLiveMs)
        assertEquals(minute, saved().streamStartedAtEpochMs)
    }

    @Test
    fun aStaleOfflineAnswerAfterALongTwitchOutageGetsTheGrace() = runTest {
        var connected = true
        val gate = gate(session = { connected })
        gate.onLive(true, read = true, startedAtMs = 0)
        connected = false
        wait(grace)
        connected = true
        gate.onLive(false, read = true)
        assertEquals(2 * grace, gate.status.value.clearAtEpochMs, "offline from this answer on")
        wait(minute)
        gate.onLive(true, read = true, startedAtMs = 0) // the confirming read
        wait(grace)
        assertEquals(0, cleared)
        assertTrue(gate.open.value)
    }

    @Test
    fun aSleepDuringATwitchOutageStillEndsTheStream() = runTest {
        val gate = gate(session = { false })
        gate.onLive(true, read = true, startedAtMs = 0)
        wait(grace + minute)
        slept = night
        wait(minute) // the heartbeat runs before Twitch is asked
        gate.onLive(true, read = true, startedAtMs = night)
        runCurrent()
        assertEquals(1, cleared)
    }

    @Test
    fun aStreamAfterALongLogoutIsANewOne() = runTest {
        val twitch = MutableStateFlow(true)
        val gate = gate(twitch)
        gate.onLive(true, read = true, startedAtMs = 0)
        twitch.value = false
        wait(night)
        twitch.value = true
        gate.onLive(true, read = true, startedAtMs = night)
        runCurrent()
        assertEquals(1, cleared)
    }

    @Test
    fun stoppingWhileTheSessionIsDownKeepsTheLastTimeItWasSeenLive() = runTest {
        var connected = true
        val gate = gate(session = { connected })
        gate.onLive(true)
        wait(minute)
        connected = false
        wait(3 * minute)
        gate.stop()
        runCurrent()
        assertEquals(minute, saved().lastSeenLiveMs, "Bits since then may be missed")
    }

    /** The app was closed while live, [ago] ago. */
    private fun TestScope.closedWhileLive(ago: Long) {
        JsonFileStore(dir.resolve("stream.json"), StreamState.serializer()) { StreamState() }
            .write(StreamState(live = true, lastSeenLiveMs = 0, streamStartedAtEpochMs = 0))
        slept = ago - testScheduler.currentTime
    }

    @Test
    fun requestsOpenedByHandBeforeTwitchSaysOfflineStayOpen() = runTest {
        closedWhileLive(60 * minute)
        val gate = gate()
        gate.toggle()
        gate.onLive(false, read = true)
        runCurrent()
        assertTrue(gate.open.value)
        assertTrue(gate.status.value.manual)
        assertTrue(gate.status.value.clearPostponed)
        assertEquals(0, cleared)

        gate.toggle()
        runCurrent()
        assertEquals(1, cleared, "closing clears, as after any manual open while offline")
    }

    @Test
    fun requestsOpenedByHandBeforeAnOfflineEventStayOpenThroughTheGrace() = runTest {
        closedWhileLive(2 * minute)
        val gate = gate()
        gate.toggle()
        gate.onLive(false)
        assertTrue(gate.open.value)
        wait(grace)
        assertTrue(gate.open.value)
        assertEquals(0, cleared)
    }

    @Test
    fun anOpenAndCloseBeforeTwitchAnswersFollowsTheNormalEnd() = runTest {
        closedWhileLive(60 * minute)
        val gate = gate()
        gate.toggle()
        gate.toggle()
        gate.onLive(false, read = true)
        runCurrent()
        assertFalse(gate.open.value)
        assertEquals(1, cleared)
    }

    // The end-of-stream clear is not over until the queue is saved without those requests.

    /** A gate whose stream ended, and whose app ended ([CoroutineScope.cancel]) before the clear was done. */
    private suspend fun TestScope.killedDuringTheClear() {
        val first = appScope()
        val gate = gate(scope = first, onStreamEnded = { kotlinx.coroutines.awaitCancellation() })
        gate.onLive(true)
        gate.onLive(false)
        wait(grace)
        first.cancel()
    }

    @Test
    fun aClearCutOffByAKillRunsAtTheNextStart() = runTest {
        killedDuringTheClear()
        assertEquals(0, cleared)
        val after = gate()
        val events = eventsOf(after)
        runCurrent()
        assertEquals(1, cleared)
        assertTrue(events.isEmpty(), "the stream ended before, not now")

        gate()
        runCurrent()
        assertEquals(1, cleared, "done: not again at the next start")
    }

    @Test
    fun aClearCutOffAfterClosingByHandRunsAtTheNextStart() = runTest {
        val first = appScope()
        val gate = gate(scope = first, onStreamEnded = { kotlinx.coroutines.awaitCancellation() })
        gate.toggle()
        gate.toggle()
        runCurrent()
        first.cancel()
        gate()
        runCurrent()
        assertEquals(1, cleared)
    }

    @Test
    fun aClearThatIsStillOwedNeverClearsTheNextStream() = runTest {
        val first = appScope()
        val gate = gate(scope = first, onStreamEnded = { kotlinx.coroutines.awaitCancellation() }) // queue.json cannot be saved
        gate.onLive(true)
        gate.onLive(false)
        wait(grace)
        gate.onLive(true)
        runCurrent()
        first.cancel()
        gate()
        runCurrent()
        assertEquals(0, cleared)
    }

    @Test
    fun openingByHandWhileAClearIsStillOwedKeepsWhatComesIn() = runTest {
        val first = appScope()
        val gate = gate(scope = first, onStreamEnded = { kotlinx.coroutines.awaitCancellation() })
        gate.onLive(true)
        gate.onLive(false)
        wait(grace)
        gate.toggle()
        runCurrent()
        first.cancel()
        val after = gate()
        runCurrent()
        assertTrue(after.open.value)
        assertEquals(0, cleared, "the clear waits until the streamer closes requests")
    }

    // The last round: no new free requests, but the queue plays on. Which event does what is in RequestsGateTableTest.

    @Test
    fun theLastRoundTakesNoNewRequestsButPlaysOn() = runTest {
        val gate = gate()
        gate.onLive(true)
        assertTrue(gate.setMode(RequestsMode.LastRound))
        assertFalse(gate.open.value)
        assertTrue(gate.playing.value)
        assertEquals(RequestsMode.LastRound, gate.status.value.mode)
        assertTrue(gate.status.value.manual)
        runCurrent()
        assertEquals(false, saved().override, "an older version reads it as closed by hand")
        assertTrue(saved().lastRound)
        assertEquals(0, cleared, "the queue is left alone")
    }

    @Test
    fun aDropPausesTheLastRoundAndItsReturnResumesIt() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.setMode(RequestsMode.LastRound)
        gate.onLive(false)
        assertFalse(gate.playing.value, "nothing plays while the stream is away")
        wait(3 * minute)
        gate.onLive(true)
        assertTrue(gate.playing.value)
        assertFalse(gate.open.value)

        gate.onLive(false)
        wait(grace)
        assertFalse(gate.playing.value)
        assertEquals(1, cleared, "the stream really ended, as after any close by hand")
        gate.onLive(true)
        assertTrue(gate.open.value, "the next stream starts open")
    }

    @Test
    fun onlyAStreamThatMayComeBackLeavesRequestsClosedForNow() = runTest {
        val first = appScope()
        val gate = gate(scope = first)
        gate.onLive(true)
        assertFalse(gate.status.value.closedForNow, "open")
        gate.onLive(false)
        assertTrue(gate.status.value.closedForNow, "they open again when the stream is back")
        gate.setMode(RequestsMode.Closed)
        assertFalse(gate.status.value.closedForNow, "closed for good")
        gate.onLive(true)
        assertEquals(RequestsMode.Closed, gate.status.value.mode)
        assertFalse(gate.status.value.closedForNow)

        gate.setMode(RequestsMode.LastRound)
        gate.onLive(false)
        assertTrue(gate.status.value.closedForNow, "the last round goes on when the stream is back")
        wait(grace)
        assertFalse(gate.status.value.closedForNow, "the stream ended")
        gate.onLive(true)
        runCurrent()
        first.cancel()

        val twitch = MutableStateFlow(true)
        val after = gate(twitch = twitch)
        assertTrue(after.status.value.closedForNow, "Twitch did not say yet that the stream is live")
        twitch.value = false
        runCurrent()
        after.setMode(RequestsMode.Closed)
        assertFalse(after.status.value.closedForNow, "without Twitch closed is closed")
    }

    @Test
    fun aLastRoundAfterALateOpenLeavesTheClearToTheRealClose() = runTest {
        val gate = gate()
        gate.onLive(true)
        gate.onLive(false)
        wait(grace)
        gate.setMode(RequestsMode.Open) // a listening party after the stream
        gate.setMode(RequestsMode.LastRound)
        runCurrent()
        assertEquals(1, cleared, "only the stream's end cleared so far")
        assertTrue(gate.playing.value)
        assertTrue(gate.status.value.clearPostponed)

        wait(60 * minute)
        assertTrue(gate.playing.value, "it stays until somebody ends it")
        gate.setMode(RequestsMode.Closed)
        runCurrent()
        assertFalse(gate.playing.value)
        assertEquals(2, cleared)
    }

    @Test
    fun aSavedLastRoundPlaysNothingUntilTwitchConfirmsTheStream() = runTest {
        val first = appScope()
        val gate = gate(scope = first)
        gate.onLive(true)
        gate.setMode(RequestsMode.LastRound)
        runCurrent()
        first.cancel()

        val after = gate()
        runCurrent()
        assertFalse(after.playing.value)
        assertFalse(after.openKnown.value, "closed only because Twitch did not answer yet")
        after.onLive(true, read = true, startedAtMs = 0)
        assertTrue(after.playing.value)
        assertFalse(after.open.value)
        assertTrue(after.openKnown.value)
    }

    @Test
    fun eachLoginKeepsItsOwnLastRound() = runTest {
        val twitch = MutableStateFlow(false)
        val gate = gate(twitch)
        gate.setMode(RequestsMode.LastRound)
        twitch.value = true
        runCurrent()
        assertFalse(gate.playing.value, "with Twitch it follows the stream: offline")
        gate.onLive(true)
        assertEquals(RequestsMode.Open, gate.status.value.mode)
        twitch.value = false
        runCurrent()
        assertEquals(RequestsMode.LastRound, gate.status.value.mode)
    }

    @Test
    fun theLogHearsWhoChoseWhat() = runTest {
        val gate = gate()
        val events = eventsOf(gate)
        gate.onLive(true)
        gate.setMode(RequestsMode.LastRound, by = "Mod_Anna")
        gate.setMode(RequestsMode.Closed, by = "Mod_Anna")
        gate.setMode(RequestsMode.Open)
        assertEquals(
            listOf(GateEvent.LastRoundByHand(0, "Mod_Anna"), GateEvent.ClosedByHand(0, "Mod_Anna"), GateEvent.OpenedByHand(0)),
            events.drop(1),
        )
    }

    @Test
    fun choosingWhatRequestsAlreadyAreChangesNothing() = runTest {
        val gate = gate()
        val events = eventsOf(gate)
        gate.onLive(true)
        assertTrue(gate.setMode(RequestsMode.Open, by = "Mod_Anna"))
        assertFalse(gate.status.value.manual, "it still follows the stream")
        gate.setMode(RequestsMode.LastRound)
        gate.setMode(RequestsMode.LastRound)
        assertEquals(1, events.count { it is GateEvent.LastRoundByHand })
        gate.onLive(false)
        wait(grace)
        assertTrue(gate.setMode(RequestsMode.Closed))
        assertEquals(0, events.count { it is GateEvent.ClosedByHand }, "they were closed")
    }

    @Test
    fun aCloseDuringADropLastsWhenTheStreamReturns() = runTest {
        val gate = gate()
        val events = eventsOf(gate)
        gate.onLive(true)
        gate.setMode(RequestsMode.LastRound)
        gate.onLive(false)
        gate.setMode(RequestsMode.Closed) // already shown as closed, but the last round would go on
        gate.setMode(RequestsMode.Closed)
        assertEquals(1, events.count { it is GateEvent.ClosedByHand })
        gate.onLive(true)
        assertEquals(RequestsMode.Closed, gate.status.value.mode)
    }

    @Test
    fun aChoiceIsNotAppliedWhileTheFileCannotBeRead() = runTest {
        JsonFileStore(dir.resolve("stream.json"), StreamState.serializer()) { StreamState() }.write(StreamState(openWithoutTwitch = false))
        val file = dir.resolve("stream.json").toFile()
        val content = file.readBytes()
        file.delete()
        file.mkdirs() // reading it fails
        val gate = gate(MutableStateFlow(false))
        val events = eventsOf(gate)
        val before = gate.status.value
        assertFalse(gate.setMode(if (before.open) RequestsMode.LastRound else RequestsMode.Open))
        assertEquals(before, gate.status.value)
        assertTrue(events.isEmpty())

        file.delete()
        file.writeBytes(content)
        assertTrue(gate.setMode(RequestsMode.LastRound))
        assertTrue(gate.playing.value)
    }
}
