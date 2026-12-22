package nl.diments.requestify.core.log

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.stream.GateEvent
import nl.diments.requestify.core.twitch.eventsub.EventSubState

@OptIn(ExperimentalCoroutinesApi::class)
class BitsGapWatcherTest {
    private val minute = 60_000L

    /** Wall-clock time at virtual time 0. */
    private val base = 1_000_000_000L

    private val eventSub = MutableStateFlow<EventSubState>(EventSubState.Stopped)
    private val gate = MutableSharedFlow<GateEvent>(extraBufferCapacity = 16)

    private fun TestScope.now() = base + testScheduler.currentTime

    /** A watcher started now; returns the gaps it reports. */
    private fun TestScope.watch(loadedLastSeenLiveMs: Long? = null): List<LogRecord.GapNoticed> {
        val watcher = BitsGapWatcher(eventSub, gate, loadedLastSeenLiveMs, backgroundScope, clock = { now() })
        val gaps = mutableListOf<LogRecord.GapNoticed>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { watcher.gaps.collect { gaps += it } }
        watcher.start()
        runCurrent()
        return gaps
    }

    private fun TestScope.wait(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun gap(from: Long?, to: Long) = LogRecord.GapNoticed("gap:BITS:$to", to, RequestSource.BITS, from, to)

    @Test
    fun aStreamThatEndedWhileOffLeavesAGap() = runTest {
        val gaps = watch(loadedLastSeenLiveMs = base - 600_000) // the last run saw the stream live 10 minutes before
        gate.emit(GateEvent.WentOffline(base + 5_000)) // this run finds it offline: it ended while the app was off
        runCurrent()
        val gap = gaps.single()
        assertEquals(base - 600_000, gap.fromEpochMs)
        assertEquals(base + 5_000, gap.toEpochMs)
    }

    @Test
    fun aDisconnectDuringALiveStreamIsAGap() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        gate.emit(GateEvent.WentLive(now(), byRead = false))
        wait(minute)

        val lostAt = now()
        eventSub.value = EventSubState.Disconnected(lostAt)
        wait(4 * minute)
        eventSub.value = EventSubState.Connecting
        runCurrent()
        assertTrue(gaps.isEmpty(), "reported once it is over")
        eventSub.value = EventSubState.Connected
        runCurrent()

        assertEquals(listOf(gap(lostAt, now())), gaps)
    }

    @Test
    fun aReconnectWithinTheSessionIsNoGap() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        gate.emit(GateEvent.WentLive(now(), byRead = false))
        wait(30 * minute) // session_reconnect hands over without ever leaving Connected
        eventSub.value = EventSubState.Connected
        runCurrent()

        assertTrue(gaps.isEmpty())
    }

    @Test
    fun anAppClosedDuringTheStreamLeavesAGap() = runTest {
        val lastSeen = base - 10 * minute
        eventSub.value = EventSubState.Connected
        val gaps = watch(loadedLastSeenLiveMs = lastSeen)
        wait(minute)
        gate.emit(GateEvent.WentLive(now(), byRead = true))
        runCurrent()

        assertEquals(listOf(gap(lastSeen, now())), gaps)

        gate.emit(GateEvent.WentOffline(now()))
        gate.emit(GateEvent.WentLive(now(), byRead = true)) // a drop later on: not the start of the run
        runCurrent()
        assertEquals(1, gaps.size)
    }

    @Test
    fun startingDuringALiveStreamLeavesAGapOfUnknownStart() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        wait(minute)
        gate.emit(GateEvent.WentLive(now(), byRead = true))
        runCurrent()

        assertEquals(listOf(gap(null, base)), gaps)
    }

    @Test
    fun noGapWhileOffline() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        eventSub.value = EventSubState.Disconnected(now())
        wait(5 * minute)
        eventSub.value = EventSubState.Connected
        runCurrent()
        gate.emit(GateEvent.WentLive(now(), byRead = false)) // stream.online while running: nothing was missed
        runCurrent()

        assertTrue(gaps.isEmpty())
    }

    @Test
    fun aLoginThatDiesDuringALiveStreamIsAGap() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        gate.emit(GateEvent.WentLive(now(), byRead = false))
        wait(minute)

        val lostAt = now()
        eventSub.value = EventSubState.LoginNeeded // Twitch refused the login
        runCurrent()
        eventSub.value = EventSubState.Stopped
        wait(40 * minute)
        eventSub.value = EventSubState.Connecting // logged in again
        runCurrent()
        assertTrue(gaps.isEmpty(), "reported once it is over")
        eventSub.value = EventSubState.Connected
        runCurrent()

        assertEquals(listOf(gap(lostAt, now())), gaps)
    }

    @Test
    fun aStreamThatStartedWhileTheConnectionWasDownLeavesAGap() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()

        val expected = (1..2).map { // the first stream of the run and a later one alike
            wait(180 * minute)
            val lostAt = now()
            eventSub.value = EventSubState.Disconnected(lostAt)
            wait(5 * minute)
            eventSub.value = EventSubState.Connected
            runCurrent()
            val backAt = now()
            wait(1_000)
            gate.emit(GateEvent.WentLive(now(), byRead = true)) // its stream.online was lost: the read finds it
            wait(60 * minute)
            gate.emit(GateEvent.WentOffline(now()))
            runCurrent()
            gap(lostAt, backAt)
        }

        assertEquals(expected, gaps)
    }

    @Test
    fun aStreamFoundLiveWhileTheConnectionIsDownIsReportedOnceItIsBack() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        wait(180 * minute)
        val lostAt = now()
        eventSub.value = EventSubState.Disconnected(lostAt)
        wait(minute)
        gate.emit(GateEvent.WentLive(now(), byRead = true)) // Twitch answers over Helix meanwhile
        runCurrent()
        assertTrue(gaps.isEmpty(), "everything until the loss was heard; the rest is reported once it is over")
        wait(minute)
        eventSub.value = EventSubState.Connected
        runCurrent()

        assertEquals(listOf(gap(lostAt, now())), gaps)
    }

    @Test
    fun anOutageBeforeAStreamThatWasHeardIsNeverReportedLater() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        eventSub.value = EventSubState.Disconnected(now())
        wait(5 * minute)
        eventSub.value = EventSubState.Connected
        runCurrent()
        gate.emit(GateEvent.WentLive(now(), byRead = false))
        wait(60 * minute)
        gate.emit(GateEvent.WentOffline(now()))
        gate.emit(GateEvent.WentLive(now(), byRead = true)) // a drop, found by a read
        runCurrent()

        assertTrue(gaps.isEmpty())
    }

    @Test
    fun anOutageIsNotForgottenWhenTheConnectionDropsAgainBeforeTheReads() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        wait(180 * minute)
        val lostAt = now()
        eventSub.value = EventSubState.Disconnected(lostAt)
        wait(40 * minute)
        repeat(2) { // it keeps dropping right after its welcome
            eventSub.value = EventSubState.Connected
            wait(10_000)
            eventSub.value = EventSubState.Disconnected(now())
            wait(minute)
        }
        eventSub.value = EventSubState.Connected
        runCurrent()
        val backAt = now()
        wait(minute) // the first read was still behind: a confirming one finds the stream
        gate.emit(GateEvent.WentLive(now(), byRead = true))
        runCurrent()

        assertEquals(listOf(gap(lostAt, backAt)), gaps)
    }

    @Test
    fun aStreamFoundLiveDuringTheSecondDropIsUnheardSinceTheFirst() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        wait(180 * minute)
        val lostAt = now()
        eventSub.value = EventSubState.Disconnected(lostAt)
        wait(40 * minute)
        eventSub.value = EventSubState.Connected
        wait(10_000)
        eventSub.value = EventSubState.Disconnected(now())
        wait(5_000)
        gate.emit(GateEvent.WentLive(now(), byRead = true))
        wait(minute)
        assertTrue(gaps.isEmpty(), "reported once it is over")
        eventSub.value = EventSubState.Connected
        runCurrent()

        assertEquals(listOf(gap(lostAt, now())), gaps)
    }

    @Test
    fun aStartWithoutAConnectionStaysOfUnknownStartWhenItDropsAgain() = runTest {
        val gaps = watch()
        eventSub.value = EventSubState.Disconnected(now()) // no network yet
        wait(60 * minute)
        eventSub.value = EventSubState.Connected
        wait(10_000)
        eventSub.value = EventSubState.Disconnected(now())
        wait(minute)
        eventSub.value = EventSubState.Connected
        runCurrent()
        val backAt = now()
        wait(1_000)
        gate.emit(GateEvent.WentLive(now(), byRead = true))
        runCurrent()

        assertEquals(listOf(gap(null, backAt)), gaps)
    }

    @Test
    fun anOutageTheReadsHadTimeForIsNotPartOfTheNextOne() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        eventSub.value = EventSubState.Disconnected(now())
        wait(40 * minute)
        eventSub.value = EventSubState.Connected
        wait(10 * minute) // every read said offline, which the gate does not report
        val lostAt = now()
        eventSub.value = EventSubState.Disconnected(lostAt)
        wait(minute)
        eventSub.value = EventSubState.Connected
        runCurrent()
        val backAt = now()
        gate.emit(GateEvent.WentLive(now(), byRead = true))
        runCurrent()

        assertEquals(listOf(gap(lostAt, backAt)), gaps)
    }

    @Test
    fun aStreamHeardBetweenTwoDropsOnlyMissesTheSecond() = runTest {
        eventSub.value = EventSubState.Connected
        val gaps = watch()
        eventSub.value = EventSubState.Disconnected(now())
        wait(40 * minute)
        eventSub.value = EventSubState.Connected
        wait(10_000)
        val lostAt = now()
        eventSub.value = EventSubState.Disconnected(lostAt)
        runCurrent()
        gate.emit(GateEvent.WentLive(now(), byRead = false)) // its stream.online came just before the drop
        wait(minute)
        eventSub.value = EventSubState.Connected
        runCurrent()

        assertEquals(listOf(gap(lostAt, now())), gaps)
    }

    @Test
    fun aStartWithoutAConnectionIsUnheardUntilTheFirstOne() = runTest {
        val gaps = watch()
        eventSub.value = EventSubState.Connecting
        runCurrent()
        eventSub.value = EventSubState.Disconnected(now()) // no network yet
        wait(60 * minute)
        eventSub.value = EventSubState.Connected
        runCurrent()
        val connectedAt = now()
        wait(1_000)
        gate.emit(GateEvent.WentLive(now(), byRead = true))
        runCurrent()

        assertEquals(listOf(gap(null, connectedAt)), gaps, "not only until the app started")
    }

    @Test
    fun aLiveStreamFoundBeforeTheFirstConnectionIsOneGap() = runTest {
        val gaps = watch()
        wait(60 * minute) // no login that works yet
        eventSub.value = EventSubState.Connecting
        wait(1_000)
        val foundAt = now()
        gate.emit(GateEvent.WentLive(foundAt, byRead = true)) // Helix answers before EventSub is up
        wait(1_000)
        eventSub.value = EventSubState.Connected
        runCurrent()

        assertEquals(listOf(gap(null, foundAt)), gaps)
    }

    @Test
    fun aFirstConnectionThatFailsDuringALiveStreamGoesOnWhereTheFirstGapEnded() = runTest {
        val lastSeen = base - 10 * minute
        val gaps = watch(loadedLastSeenLiveMs = lastSeen)
        eventSub.value = EventSubState.Disconnected(now())
        wait(minute)
        val foundAt = now()
        gate.emit(GateEvent.WentLive(foundAt, byRead = true))
        wait(10 * minute)
        eventSub.value = EventSubState.Connected
        runCurrent()

        assertEquals(listOf(gap(lastSeen, foundAt), gap(foundAt, now())), gaps)
    }
}
