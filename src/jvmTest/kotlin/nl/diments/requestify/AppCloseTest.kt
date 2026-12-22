package nl.diments.requestify

import java.awt.EventQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class AppCloseTest {
    @Test
    fun aStartDuringTheFatalMessageWaitsForThisOneToEnd() {
        val steps = mutableListOf<String>()
        stopForFatal(
            markQuitting = { steps += "quitting" },
            hideWindow = { steps += "hide window" },
            hideTray = { steps += "hide tray" },
            stop = { steps += "stop" },
            endForAStart = { steps += "end for a start" },
        )
        assertEquals(
            listOf("quitting", "hide window", "hide tray", "stop", "end for a start"),
            steps,
            "quitting first of all, or a new start brings this window back with everything behind it stopped; " +
                "and no start ends this one before it has stopped",
        )
    }

    @Test
    fun aTrayThatFailsDoesNotKeepTheAppRunningBehindTheMessage() {
        var stopped = false
        stopForFatal(
            markQuitting = {},
            hideWindow = {},
            hideTray = { throw IllegalStateException("no tray") },
            stop = { stopped = true },
            endForAStart = {},
        )
        assertTrue(stopped)
    }

    @Test
    fun aStopThatFailsStillLetsAStartTakeOver() {
        var endsForAStart = false
        stopForFatal(
            markQuitting = {},
            hideWindow = {},
            hideTray = {},
            stop = { throw IllegalStateException("stopping failed too") },
            endForAStart = { endsForAStart = true },
        )
        assertTrue(endsForAStart, "the message shows all the same, and says to start Requestify again")
    }

    @Test
    fun quitHidesStopsMarksAndExitsInOrder() = runBlocking {
        val steps = mutableListOf<String>()
        quitApp(
            markQuitting = { steps += "quitting" },
            hideTray = { steps += "hide tray" },
            hideWindow = { steps += "hide window" },
            stopGracefully = { steps += "stop" },
            markOrderlyEnd = { steps += "orderly end" },
            exit = { steps += "exit" },
        ).join()
        assertEquals(
            listOf("quitting", "hide tray", "hide window", "stop", "orderly end", "exit"),
            steps,
            "nothing hangs on screen while Twitch answers, and the next start knows this was no crash",
        )
    }

    @Test
    fun whatRunsOnTheUiThreadStillFinishesDuringAQuit() {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val saved = CompletableDeferred<Unit>()
        val nudged = CompletableDeferred<Unit>()
        var savedInTime = false
        val exited = CountDownLatch(1)
        // Like a paid rejection that waits to be saved: the stop asks for it now, and waits for it.
        app.launch {
            nudged.await()
            saved.complete(Unit)
        }
        EventQueue.invokeLater { // the tray's Quit
            app.quitApp(
                hideTray = {},
                hideWindow = {},
                stopGracefully = {
                    nudged.complete(Unit)
                    savedInTime = withTimeoutOrNull(2_000) { saved.await() } != null
                },
                markOrderlyEnd = {},
                exit = exited::countDown,
            )
        }
        try {
            assertTrue(exited.await(20, TimeUnit.SECONDS), "Quit ends")
            assertTrue(savedInTime, "the save that waited goes through before the app is gone")
        } finally {
            app.cancel()
        }
    }
}
