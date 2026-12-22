package nl.diments.requestify.core.stream

import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.SaveContext

/**
 * Every state of [RequestsGate] times everything that can happen to it, as one table: a row is where requests stand
 * and how they came there, a column what happens then.
 *
 * A cell says how they stand after it: `Open`, `Last` (round) or `Closed`; `*`: the free requests were cleared;
 * `~`: that clear waits until the streamer closes requests.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class RequestsGateTableTest {
    private val table = """
        |                              | live   | offline | back   | end     | restart | r.live | r.new  | r.offline | toggle  | open  | last  | close
        |live, follows it              | Open   | Closed  | Open   | Closed* | Closed  | Open   | Open*  | Closed*   | Closed  | Open  | Last  | Closed
        |live, opened by hand          | Open   | Closed  | Open   | Closed* | Closed  | Open   | Open*  | Closed*   | Closed  | Open  | Last  | Closed
        |live, last round              | Last   | Closed  | Last   | Closed* | Closed  | Last   | Open*  | Closed*   | Open    | Open  | Last  | Closed
        |live, closed by hand          | Closed | Closed  | Closed | Closed* | Closed  | Closed | Open*  | Closed*   | Open    | Open  | Last  | Closed
        |drop, was open                | Open   | Closed  | Open   | Closed* | Closed  | Open   | Open*  | Closed*   | Open~   | Open~ | Last~ | Closed
        |drop, was in the last round   | Last   | Closed  | Last   | Closed* | Closed  | Last   | Open*  | Closed*   | Open~   | Open~ | Last~ | Closed
        |drop, was closed              | Closed | Closed  | Closed | Closed* | Closed  | Closed | Open*  | Closed*   | Open~   | Open~ | Last~ | Closed
        |drop, opened in it            | Open   | Open~   | Open   | Open~   | Open~   | Open   | Open   | Open~     | Closed  | Open~ | Last~ | Closed
        |drop, last round in it        | Last   | Last~   | Last   | Last~   | Last~   | Last   | Open   | Last~     | Open~   | Open~ | Last~ | Closed
        |drop, closed in it            | Closed | Closed  | Closed | Closed* | Closed  | Closed | Open*  | Closed*   | Open~   | Open~ | Last~ | Closed
        |offline                       | Open   | Closed  | Open   | Closed  | Closed  | Open   | Open   | Closed    | Open~   | Open~ | Last  | Closed
        |offline, opened by hand       | Open   | Open~   | Open   | Open~   | Open~   | Open   | Open   | Open~     | Closed* | Open~ | Last~ | Closed*
        |offline, opened, last round   | Open   | Last~   | Open   | Last~   | Last~   | Open   | Open   | Last~     | Open~   | Open~ | Last~ | Closed*
        |offline, last round           | Open   | Last    | Open   | Last    | Last    | Open   | Open   | Last      | Open~   | Open~ | Last  | Closed
        |offline, opened, closed       | Open   | Closed  | Open   | Closed  | Closed  | Open   | Open   | Closed    | Open~   | Open~ | Last  | Closed
        |unconfirmed, was open         | Open   | Closed  | Open   | Closed* | Closed  | Open   | Open*  | Closed*   | Open    | Open  | Last  | Closed
        |unconfirmed, was last round   | Last   | Closed  | Last   | Closed* | Closed  | Last   | Open*  | Closed*   | Open    | Open  | Last  | Closed
        |unconfirmed, was closed       | Closed | Closed  | Closed | Closed* | Closed  | Closed | Open*  | Closed*   | Open    | Open  | Last  | Closed
        |unconfirmed, opened since     | Open   | Open~   | Open   | Open~   | Closed  | Open   | Open*  | Closed*   | Closed  | Open  | Last  | Closed
        |unconfirmed, last round since | Last   | Last~   | Last   | Last~   | Closed  | Last   | Open*  | Closed*   | Open    | Open  | Last  | Closed
        |unconfirmed, closed since     | Closed | Closed  | Closed | Closed* | Closed  | Closed | Open*  | Closed*   | Open    | Open  | Last  | Closed
        |no Twitch, open               | Open   | Open    | Open   | Open    | Open    | Open   | Open   | Open      | Closed  | Open  | Last  | Closed
        |no Twitch, last round         | Last   | Last    | Last   | Last    | Last    | Last   | Last   | Last      | Open    | Open  | Last  | Closed
        |no Twitch, closed             | Closed | Closed  | Closed | Closed  | Closed  | Closed | Closed | Closed    | Open    | Open  | Last  | Closed
    """

    private val open: Run.() -> Unit = { gate.setMode(RequestsMode.Open) }
    private val last: Run.() -> Unit = { gate.setMode(RequestsMode.LastRound) }
    private val close: Run.() -> Unit = { gate.setMode(RequestsMode.Closed) }

    /** How each row comes to stand as it does. */
    private val rows: Map<String, Run.() -> Unit> = mapOf(
        "live, follows it" to { live() },
        "live, opened by hand" to { live(); close(); open() },
        "live, last round" to { live(); last() },
        "live, closed by hand" to { live(); close() },
        "drop, was open" to { live(); drop() },
        "drop, was in the last round" to { live(); last(); drop() },
        "drop, was closed" to { live(); close(); drop() },
        "drop, opened in it" to { live(); drop(); open() },
        "drop, last round in it" to { live(); drop(); last() },
        "drop, closed in it" to { live(); drop(); close() },
        "offline" to { live(); end() },
        "offline, opened by hand" to { live(); end(); open() },
        "offline, opened, last round" to { live(); end(); open(); last() },
        "offline, last round" to { live(); end(); last() },
        "offline, opened, closed" to { live(); end(); open(); close() },
        "unconfirmed, was open" to { live(); restart() },
        "unconfirmed, was last round" to { live(); last(); restart() },
        "unconfirmed, was closed" to { live(); close(); restart() },
        "unconfirmed, opened since" to { live(); restart(); open() },
        "unconfirmed, last round since" to { live(); restart(); last() },
        "unconfirmed, closed since" to { live(); restart(); close() },
        "no Twitch, open" to { twitch.value = false; pass(0) },
        "no Twitch, last round" to { twitch.value = false; pass(0); last() },
        "no Twitch, closed" to { twitch.value = false; pass(0); close() },
    )

    /** What each column does. "r.": the app restarts first, and then Twitch is asked. */
    private val columns: Map<String, Run.() -> Unit> = mapOf(
        "live" to { gate.onLive(true) },
        "offline" to { gate.onLive(false) },
        "back" to { drop(); gate.onLive(true) },
        "end" to { end() },
        "restart" to { restart() },
        "r.live" to { restart(); gate.onLive(true, read = true, startedAtMs = 0) },
        "r.new" to { restart(after = HOUR); gate.onLive(true, read = true, startedAtMs = now()) },
        "r.offline" to { restart(after = HOUR); gate.onLive(false, read = true) },
        "toggle" to { gate.toggle() },
        "open" to open,
        "last" to last,
        "close" to close,
    )

    @Test
    fun everyStateTimesEveryEvent() {
        val lines = table.trimMargin().trim('\n').lines().map { line -> line.split("|").map(String::trim) }
        val events = lines.first().drop(1)
        assertEquals(columns.keys.toList(), events, "the table has a column for everything that can happen")
        assertEquals(rows.keys.toList(), lines.drop(1).map { it.first() }.filter { it.isNotEmpty() }, "and a row for every state")
        val wrong = lines.drop(1).filter { it.size > 1 }.flatMap { cells ->
            events.mapIndexedNotNull { i, event ->
                val expected = cells[i + 1]
                val actual = outcome(rows.getValue(cells.first()), columns.getValue(event))
                "${cells.first()} + $event: $actual, not $expected".takeIf { actual != expected }
            }
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} cells:\n" + wrong.joinToString("\n"))
    }

    /** What the table says of a gate that came to its state by [setup] after [event]. */
    private fun outcome(setup: Run.() -> Unit, event: Run.() -> Unit): String {
        var result = ""
        val dir = createTempDirectory("requestify-gate-table")
        try {
            runTest {
                val run = Run(this, dir)
                run.setup()
                run.pass(0)
                val before = run.cleared
                run.event()
                run.pass(0)
                val status = run.gate.status.value
                assertEquals(status.mode == RequestsMode.Open, run.gate.open.value)
                assertEquals(status.mode != RequestsMode.Closed, run.gate.playing.value)
                val name = if (status.mode == RequestsMode.LastRound) "Last" else status.mode.name
                result = name + (if (run.cleared > before) "*" else "") + (if (status.clearPostponed) "~" else "")
            }
        } finally {
            dir.deleteRecursively()
        }
        return result
    }

    /** A gate that lives through one cell, with its restarts. */
    private class Run(private val test: TestScope, private val dir: Path) {
        val twitch = MutableStateFlow(true)

        /** How often the free requests were cleared, across every restart. */
        var cleared = 0
        private var app = CoroutineScope(Job())
        var gate: RequestsGate = startApp()
            private set

        fun now() = test.testScheduler.currentTime

        fun pass(ms: Long) {
            test.advanceTimeBy(ms)
            test.runCurrent()
        }

        fun live() {
            gate.onLive(true, read = true, startedAtMs = 0)
            pass(MINUTE)
        }

        fun drop() {
            gate.onLive(false)
            pass(2 * MINUTE)
        }

        /** The stream stops, and does not come back within the grace. */
        fun end() {
            gate.onLive(false)
            pass(10 * MINUTE)
        }

        /** The app stops (nothing says so to the gate, as in a crash) and starts again [after] a while. */
        fun restart(after: Long = MINUTE) {
            pass(0) // what was changed is saved
            app.cancel()
            pass(after)
            gate = startApp()
            pass(0)
        }

        private fun startApp(): RequestsGate {
            app = CoroutineScope(test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext[Job]))
            return RequestsGate(
                file = JsonFileStore(dir.resolve("stream.json"), StreamState.serializer(), retryDelaysMs = emptyList()) { StreamState() },
                twitchConnected = twitch,
                scope = app,
                clock = ::now,
                onStreamEnded = { cleared++ },
                context = SaveContext(app, ::now, StandardTestDispatcher(test.testScheduler)),
            ).also { it.start() }
        }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
