package nl.diments.requestify.ui.window

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import nl.diments.requestify.core.stream.GateStatus
import nl.diments.requestify.core.stream.RequestsMode
import nl.diments.requestify.ui.theme.BrandSeed
import nl.diments.requestify.ui.theme.RequestifyTheme

@OptIn(ExperimentalTestApi::class)
class RequestsToggleTest {
    private val originalLocale = Locale.getDefault()

    @BeforeTest fun useEnglish() = Locale.setDefault(Locale.ENGLISH)
    @AfterTest fun restoreLocale() = Locale.setDefault(originalLocale)

    private fun status(open: Boolean, twitch: Boolean, live: Boolean = false) =
        GateStatus(open = open, twitch = twitch, live = live, manual = false, clearAtEpochMs = null, clearPostponed = false)

    @Test
    fun toggleLabelsForEveryState() = runComposeUiTest {
        val status = mutableStateOf(status(open = true, twitch = true, live = true))
        setContent { RequestifyTheme(BrandSeed, dark = true) { RequestsToggle(status.value, onToggle = {}) } }
        onNodeWithText("Live · requests open").assertIsDisplayed()

        status.value = status(open = false, twitch = true, live = false)
        waitForIdle()
        onNodeWithText("Offline · requests closed").assertIsDisplayed()

        status.value = status(open = true, twitch = false)
        waitForIdle()
        onNodeWithText("Requests open").assertIsDisplayed()

        status.value = status(open = false, twitch = false)
        waitForIdle()
        onNodeWithText("Requests closed").assertIsDisplayed()

        // A manual override combines the stream's state with the switch's.
        status.value = status(open = true, twitch = true, live = false).copy(manual = true)
        waitForIdle()
        onNodeWithText("Offline · requests open").assertIsDisplayed()

        status.value = status(open = false, twitch = true, live = true).copy(manual = true, lastRound = true)
        waitForIdle()
        onNodeWithText("Live · last round").assertIsDisplayed()

        status.value = status(open = false, twitch = true).copy(manual = true, lastRound = true)
        waitForIdle()
        onNodeWithText("Offline · last round").assertIsDisplayed()

        status.value = status(open = false, twitch = false).copy(lastRound = true)
        waitForIdle()
        onNodeWithText("Last round").assertIsDisplayed()
    }

    /** The three states of the menu, with the one that is on selected (so a screen reader says so). */
    @Test
    fun theArrowOpensAMenuWithTheThreeStates() = runComposeUiTest {
        val status = mutableStateOf(status(open = false, twitch = true, live = true).copy(lastRound = true))
        val picked = mutableListOf<RequestsMode>()
        var toggles = 0
        setContent {
            RequestifyTheme(BrandSeed, dark = true) { RequestsToggle(status.value, onToggle = { toggles++ }, onMode = { picked += it }) }
        }
        val states = listOf("Requests open", "Last round", "Requests closed")
        states.forEach { onNodeWithText(it).assertDoesNotExist() }

        onNodeWithContentDescription(ARROW).performClick()
        waitForIdle()
        onNodeWithText("Requests open").assertIsNotSelected()
        onNodeWithText("Last round").assertIsSelected()
        onNodeWithText("Requests closed").assertIsNotSelected()
        onNodeWithText("Requests closed").performClick()
        waitForIdle()
        assertEquals(listOf(RequestsMode.Closed), picked)
        states.forEach { onNodeWithText(it).assertDoesNotExist() }

        status.value = status(open = true, twitch = true, live = true)
        onNodeWithContentDescription(ARROW).performClick()
        waitForIdle()
        onNodeWithText("Requests open").assertIsSelected()
        onNodeWithText("Last round").performClick()
        waitForIdle()
        assertEquals(listOf(RequestsMode.Closed, RequestsMode.LastRound), picked)
        assertEquals(0, toggles, "the arrow is not the button")
    }

    @Test
    fun theMenuWorksByKeyboard() = runComposeUiTest {
        val picked = mutableListOf<RequestsMode>()
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                RequestsToggle(status(open = true, twitch = false), onToggle = {}, onMode = { picked += it })
            }
        }
        val arrow = onNodeWithContentDescription(ARROW)
        arrow.requestFocus()
        arrow.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNode(isPopup()).performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionDown)
        }
        waitForIdle()
        onNodeWithText("Last round").assertIsFocused()
        onNodeWithText("Last round").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(listOf(RequestsMode.LastRound), picked)
    }

    @Test
    fun toggleClickCallsOnToggle() = runComposeUiTest {
        var toggles = 0
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                RequestsToggle(status(open = false, twitch = false), onToggle = { toggles++ })
            }
        }
        onNodeWithText("Requests closed").performClick()
        assertEquals(1, toggles)
    }

    private fun tip(status: GateStatus, zone: java.time.ZoneId = java.time.ZoneId.of("UTC")): String {
        var text = ""
        runComposeUiTest { setContent { text = tooltipText(status, zone) } ; waitForIdle() }
        return text
    }

    @Test
    fun tooltipSaysWhenFreeRequestsClearInTheGivenZone() {
        val at = java.time.Instant.parse("2026-11-17T22:41:00Z").toEpochMilli()
        val grace = status(open = true, twitch = true).copy(clearAtEpochMs = at)
        assertEquals(
            "Requests are open because you’re live. Click to close them for now.\nFree requests clear at 22:41",
            tip(grace),
        )
        // The same moment on the clock of another zone (Amsterdam is UTC+1 in November).
        assertEquals(true, tip(grace, java.time.ZoneId.of("Europe/Amsterdam")).endsWith("Free requests clear at 23:41"))
        // Single-digit hours keep their zero.
        val early = java.time.Instant.parse("2026-11-17T05:07:00Z").toEpochMilli()
        assertEquals(true, tip(grace.copy(clearAtEpochMs = early)).endsWith("clear at 05:07"))
    }

    @Test
    fun tooltipSaysClearingWaitsWhilePostponed() {
        val text = tip(status(open = true, twitch = true).copy(clearPostponed = true))
        assertEquals(true, text.endsWith("Clearing waits until you close requests"), text)
        assertEquals(false, text.contains("Free requests clear at"))
    }

    /** A moderator can do it too, with `!requests`: the tooltip never says it was the streamer. */
    @Test
    fun tooltipExplainsAManualOverrideAndHasNoClearLineWithoutAGrace() {
        assertEquals(
            "This was set by hand, by you or a moderator. Requests follow your stream again the next time it goes live or offline.",
            tip(status(open = true, twitch = true).copy(manual = true)),
        )
        assertEquals("Requests are closed. Click to open them.", tip(status(open = false, twitch = false)))
    }

    @Test
    fun tooltipExplainsTheLastRound() {
        val lastRound = "Last round: no new free requests, but the queue plays on. Click to open requests again."
        assertEquals(lastRound, tip(status(open = false, twitch = false).copy(lastRound = true)))
        assertEquals(
            "$lastRound\nClearing waits until you close requests",
            tip(status(open = false, twitch = true).copy(manual = true, lastRound = true, clearPostponed = true)),
        )
    }

    private companion object {
        /** What a screen reader calls the arrow. */
        const val ARROW = "Requests: open, last round or closed"
    }
}
