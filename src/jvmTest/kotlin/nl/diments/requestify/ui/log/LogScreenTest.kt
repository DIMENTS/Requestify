package nl.diments.requestify.ui.log

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import nl.diments.requestify.core.log.LogConnectionState
import nl.diments.requestify.core.log.LogRecord
import nl.diments.requestify.core.log.LogService
import nl.diments.requestify.core.log.LogStep
import nl.diments.requestify.core.log.LogStreamChange
import nl.diments.requestify.core.log.foldRows
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.ui.theme.BrandSeed
import nl.diments.requestify.ui.theme.RequestifyTheme

@OptIn(ExperimentalTestApi::class)
class LogScreenTest {
    private val originalLocale = Locale.getDefault()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @BeforeTest fun useEnglish() = Locale.setDefault(Locale.ENGLISH)
    @AfterTest fun restore() {
        Locale.setDefault(originalLocale)
        scope.cancel()
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }

    private val at = Instant.parse("2026-11-18T21:42:00Z").toEpochMilli()
    private val track = Track("t1", "spotify:track:t1", "Mr. Brightside", listOf("The Killers"), 222_000, false, null)

    private val rows = foldRows(
        listOf(
            LogRecord.RequestReceived("r1", at, RequestSource.DONOLINK, Requester("Jan"), "https://open.spotify.com/track/t1", Payment.Money(300, "EUR")),
            LogRecord.RequestStep("r1", at, LogStep.Resolved(track)),
            LogRecord.RequestStep("r1", at, LogStep.Queued(2)),
            LogRecord.RequestStep("r1", at + 240_000, LogStep.Played),
        ),
    )

    private fun vm(error: String? = null) =
        LogViewModel(MutableStateFlow(rows), MutableStateFlow(error), scope, ZoneOffset.UTC, Dispatchers.Unconfined)

    @Test
    fun positionsAreNeverZero() = runComposeUiTest {
        val next = foldRows(
            listOf(
                LogRecord.RequestReceived("r2", at, RequestSource.CHAT, Requester("Piet"), "despacito"),
                LogRecord.RequestStep("r2", at, LogStep.Queued(0)), // handed to Spotify before its place was read
            ),
        )
        val vm = LogViewModel(MutableStateFlow(next), MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }
        onNodeWithText("In queue, up next").assertIsDisplayed()
        onAllNodesWithText("#0", substring = true).assertCountEquals(0)
    }

    @Test
    fun rowsShowTimeSourceAndState() = runComposeUiTest {
        val vm = vm()
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onNodeWithText("21:42").assertIsDisplayed()
        onNodeWithText("Jan · Mr. Brightside").assertIsDisplayed()
        onNodeWithText("Played").assertIsDisplayed()
        onNodeWithText("DonoLink €3").assertIsDisplayed()
    }

    @Test
    fun aModeratorWhoStartedTheLastRoundIsNamed() = runComposeUiTest {
        val rows = foldRows(
            listOf(
                LogRecord.StreamChanged("s1", at, LogStreamChange.LastRound, by = "Mod_Anna"),
                LogRecord.StreamChanged("s2", at + 1, LogStreamChange.ClosedByHand),
            ),
        )
        val vm = LogViewModel(MutableStateFlow(rows), MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }
        onNodeWithText("Last round started by Mod_Anna").assertIsDisplayed()
        onNodeWithText("Requests closed by hand").assertIsDisplayed()
    }

    /** Back from a drop, or confirmed after a restart: then requests can just as well be closed, or in the last round. */
    @Test
    fun goingLiveDoesNotSayThatRequestsOpened() = runComposeUiTest {
        val rows = foldRows(listOf(LogRecord.StreamChanged("s1", at, LogStreamChange.Live)))
        val vm = LogViewModel(MutableStateFlow(rows), MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }
        onNodeWithText("You’re live").assertIsDisplayed()
    }

    @Test
    fun clickingARowShowsItsTimeline() = runComposeUiTest {
        val vm = vm()
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onAllNodesWithTag(LOG_ROW_TAG).onFirst().performClick()
        waitForIdle()

        onNodeWithText("What happened").assertIsDisplayed()
        onNodeWithText("Received").assertIsDisplayed()
        onNodeWithText("In queue, #2").assertIsDisplayed()
        onNodeWithText("21:46").assertIsDisplayed()
    }

    @Test
    fun anOutageSaysHowLongItLasted() = runComposeUiTest {
        val outage = foldRows(
            listOf(
                LogRecord.ConnectionChanged("c1", at, LogService.Twitch, LogConnectionState.Lost),
                LogRecord.ConnectionChanged("c1", at + 4_000, LogService.Twitch, LogConnectionState.Restored),
            ),
        )
        val vm = LogViewModel(MutableStateFlow(outage), MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onNodeWithText("Connection lost · restored after 4 s").assertIsDisplayed()
        onNodeWithText("Twitch").assertIsDisplayed()
    }

    @Test
    fun anOutageSaysWhyItStarted() = runComposeUiTest {
        val outage = foldRows(
            listOf(
                LogRecord.ConnectionChanged("c1", at, LogService.Spotify, LogConnectionState.Lost, detail = "HTTP 503"),
                LogRecord.ConnectionChanged("c1", at + 60_000, LogService.Spotify, LogConnectionState.Restored),
            ),
        )
        val vm = LogViewModel(MutableStateFlow(outage), MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onAllNodesWithTag(LOG_ROW_TAG).onFirst().performClick()
        waitForIdle()
        onNodeWithText("Connection lost: HTTP 503").assertIsDisplayed()
    }

    @Test
    fun anOpenOutageSaysWhyInItsTitle() = runComposeUiTest {
        val outage = foldRows(
            listOf(LogRecord.ConnectionChanged("c1", at, LogService.Spotify, LogConnectionState.Lost, detail = "timeout")),
        )
        val vm = LogViewModel(MutableStateFlow(outage), MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onNodeWithText("Connection lost: timeout").assertIsDisplayed()
    }

    @Test
    fun aLimitSpotifyHoldsSaysWhichAndHowLong() = runComposeUiTest {
        val limited = LogRecord.ConnectionChanged("c1", at, LogService.Spotify, LogConnectionState.LimitReached, detail = "QUOTA_EXCEEDED")
        val rows = MutableStateFlow(foldRows(listOf(limited)))
        val vm = LogViewModel(rows, MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }
        onNodeWithText("Spotify limit reached: QUOTA_EXCEEDED").assertIsDisplayed()

        rows.value = foldRows(listOf(limited, LogRecord.ConnectionChanged("c1", at + 40_000, LogService.Spotify, LogConnectionState.Restored)))
        waitForIdle()
        onNodeWithText("Spotify limit reached · over after 40 s").assertIsDisplayed()
    }

    /** The Log with only [records]. */
    private fun vmOf(vararg records: LogRecord) =
        LogViewModel(MutableStateFlow(foldRows(records.toList())), MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)

    private fun change(row: String, atMs: Long, service: LogService, state: LogConnectionState, detail: String? = null) =
        LogRecord.ConnectionChanged(row, atMs, service, state, detail)

    @Test
    fun onlyALostConnectionIsCalledOne() = runComposeUiTest {
        val vm = vmOf(
            change("c1", at, LogService.TwitchChat, LogConnectionState.MessagesDropped, "Slow mode"),
            change("c1", at + 12 * MINUTE, LogService.TwitchChat, LogConnectionState.Restored),
            // Renewed three days later; a short drop in between does not make it three days without donations.
            change("c2", at, LogService.DonoLink, LogConnectionState.KeyExpiring),
            change("c2", at + 24 * HOUR, LogService.DonoLink, LogConnectionState.Lost),
            change("c2", at + 24 * HOUR + MINUTE, LogService.DonoLink, LogConnectionState.KeyExpiring),
            change("c2", at + 72 * HOUR, LogService.DonoLink, LogConnectionState.Restored),
            change("c3", at, LogService.Twitch, LogConnectionState.LoginExpired),
            change("c3", at + 2 * HOUR, LogService.Twitch, LogConnectionState.Restored),
        )
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onAllNodesWithText("Connection lost", substring = true).assertCountEquals(0)
        onNodeWithText("Messages held back · over after 12 min").assertIsDisplayed()
        onNodeWithText("Key expires soon · solved after 72 h").assertIsDisplayed()
        onNodeWithText("Login expired · solved after 2 h").assertIsDisplayed()
    }

    @Test
    fun aDropInOneRowWithAKeyAboutToExpireLastedOnlyUntilThen() = runComposeUiTest {
        // As an older version saved it: the key was renewed three days after a drop of one minute.
        val vm = vmOf(
            change("c1", at, LogService.DonoLink, LogConnectionState.Lost),
            change("c1", at + MINUTE, LogService.DonoLink, LogConnectionState.KeyExpiring),
            change("c1", at + 72 * HOUR, LogService.DonoLink, LogConnectionState.Restored),
        )
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onNodeWithText("Connection lost · restored after 1 min").assertIsDisplayed()
    }

    @Test
    fun aFileThatCouldNotBeSavedIsNoLostConnectionInItsDetails() = runComposeUiTest {
        val vm = vmOf(
            change("c1", at, LogService.Files, LogConnectionState.Lost, "queue.json: disk full"),
            change("c1", at + MINUTE, LogService.Files, LogConnectionState.Restored),
        )
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onAllNodesWithTag(LOG_ROW_TAG).onFirst().performClick()
        waitForIdle()
        onNodeWithText("Can’t save: queue.json: disk full").assertIsDisplayed()
        onAllNodesWithText("Connection lost", substring = true).assertCountEquals(0)
    }

    @Test
    fun aMomentOnAnotherDayThanItsRowNamesThatDay() = runComposeUiTest {
        fun gap(id: String, fromMs: Long) = LogRecord.GapNoticed(id, at, RequestSource.STREAMELEMENTS, fromMs, at)
        val vm = vmOf(
            gap("g1", at - 28 * MINUTE),
            gap("g2", at - 70 * HOUR), // Sunday, seen on Wednesday
            gap("g3", at - 240 * HOUR), // ten days before: the weekday alone would not say which week
            LogRecord.AppStopped("app:1", at, lastAliveEpochMs = at - 70 * HOUR),
        )
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onNodeWithText("Possible missed tips between 21:14 and 21:42").assertIsDisplayed()
        onNodeWithText("Possible missed tips between Sun 23:42 and 21:42").assertIsDisplayed()
        onNodeWithText("Possible missed tips between 8 Nov 21:42 and 21:42").assertIsDisplayed()
        onNodeWithText("Requestify stopped unexpectedly (last active Sun 23:42)").assertIsDisplayed()
    }

    @Test
    fun theDetailsOfAnOutageOfDaysNameTheDays() = runComposeUiTest {
        val vm = vmOf(
            change("c1", at, LogService.Twitch, LogConnectionState.Lost),
            change("c1", at + 36 * HOUR, LogService.Twitch, LogConnectionState.Restored),
        )
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onAllNodesWithTag(LOG_ROW_TAG).onFirst().performClick()
        waitForIdle()
        onNodeWithText("Fri 09:42").assertIsDisplayed()
    }

    @Test
    fun yesterdaysRowsStopBeingTodaysAfterMidnight() = runComposeUiTest {
        var now = Instant.parse("2026-11-18T23:59:30Z").toEpochMilli()
        val vm = vm()
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm, clock = { now }) } }
        onNodeWithText("Today").assertIsDisplayed()

        now += MINUTE // nothing new is logged meanwhile
        mainClock.advanceTimeBy(MINUTE)
        waitForIdle()
        onNodeWithText("Yesterday").assertIsDisplayed()
        onAllNodesWithText("Today").assertCountEquals(0)
    }

    @Test
    fun aWriteErrorShowsTheBanner() = runComposeUiTest {
        val vm = vm(error = "disk full")
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }

        onNodeWithText("The Log can’t save right now: disk full").assertIsDisplayed()
    }

    @Test
    fun titlesLineUpWhateverTheChipBeside() = runComposeUiTest {
        val mixed = foldRows(
            listOf(
                LogRecord.RequestReceived("r1", at, RequestSource.CHAT, Requester("Jan"), "despacito"),
                LogRecord.RequestStep("r1", at, LogStep.Resolved(track)),
                LogRecord.RequestReceived("r2", at + 1_000, RequestSource.CHANNEL_POINTS, Requester("Piet"), "despacito"),
                LogRecord.RequestStep("r2", at + 1_000, LogStep.Resolved(track)),
                LogRecord.RequestReceived("r3", at + 2_000, RequestSource.STREAMELEMENTS, Requester("Kees"), "x", Payment.Money(123456, "EUR")),
                LogRecord.RequestStep("r3", at + 2_000, LogStep.Resolved(track)),
            ),
        )
        val vm = LogViewModel(MutableStateFlow(mixed), MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }
        val starts = listOf("Jan", "Piet", "Kees").map { onNodeWithText("$it · Mr. Brightside").getBoundsInRoot().left }
        assertEquals(1, starts.distinct().size, "the titles start at $starts")
    }

    @Test
    fun theRowsAFilterKeepsSlideIntoPlace() = runComposeUiTest {
        val mixed = foldRows(
            listOf(
                LogRecord.RequestReceived("r1", at, RequestSource.CHAT, Requester("Jan"), "despacito"),
                LogRecord.RequestStep("r1", at, LogStep.Resolved(track)),
                LogRecord.ConnectionChanged("c1", at + 1_000, LogService.Twitch, LogConnectionState.Lost), // newest: on top
            ),
        )
        val vm = LogViewModel(MutableStateFlow(mixed), MutableStateFlow(null), scope, ZoneOffset.UTC, Dispatchers.Unconfined)
        setContent { RequestifyTheme(BrandSeed, dark = true) { LogScreen(vm) } }
        waitForIdle()
        val before = onNodeWithText("Jan · Mr. Brightside").getBoundsInRoot().top
        mainClock.autoAdvance = false
        vm.setFilter(LogFilter.Requests)
        mainClock.advanceTimeBy(64)
        val during = onNodeWithText("Jan · Mr. Brightside").getBoundsInRoot().top
        mainClock.advanceTimeBy(1_000)
        val after = onNodeWithText("Jan · Mr. Brightside").getBoundsInRoot().top
        assertTrue(after < during && during < before, "the row slides up: $before, $during, $after")
    }
}
