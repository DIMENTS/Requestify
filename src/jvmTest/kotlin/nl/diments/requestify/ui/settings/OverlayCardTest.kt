package nl.diments.requestify.ui.settings

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import nl.diments.requestify.core.overlay.OverlayStatus
import nl.diments.requestify.core.settings.OverlayLayout
import nl.diments.requestify.core.settings.OverlaySettings
import nl.diments.requestify.core.settings.OverlayVisibility
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.deleteTestDir
import nl.diments.requestify.core.storage.inCallerSaveContext
import nl.diments.requestify.ui.theme.BrandSeed
import nl.diments.requestify.ui.theme.RequestifyTheme

@OptIn(ExperimentalTestApi::class)
class OverlayCardTest {
    private lateinit var dir: Path
    private val originalLocale = Locale.getDefault()
    private val status = MutableStateFlow<OverlayStatus>(OverlayStatus.Off)
    private val opened = mutableListOf<String>()
    private var retries = 0

    private val store by lazy {
        SettingsStore(JsonFileStore(dir.resolve("settings.json"), Settings.serializer()) { Settings() }, inCallerSaveContext())
    }
    private val overlay get() = store.settings.value.overlay

    @BeforeTest fun setUp() {
        dir = createTempDirectory("requestify-overlay-card")
        Locale.setDefault(Locale.ENGLISH)
    }

    @AfterTest fun tearDown() {
        Locale.setDefault(originalLocale)
        dir.deleteTestDir()
    }

    private fun shows(settings: OverlaySettings = OverlaySettings(), test: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 900, height = 1300) {
            store.tryUpdate { it.copy(overlay = settings) }
            val vm = OverlaySetupViewModel(store, status, retry = { retries++ }, openUrl = { opened += it }, port = 43822)
            setContent { RequestifyTheme(BrandSeed, dark = true) { OverlayCard(vm) } }
            waitForIdle()
            test()
        }

    private val running = OverlayStatus.Running(43822)

    private fun ComposeUiTest.nothingWith(text: String) =
        assertTrue(onAllNodes(hasText(text)).fetchSemanticsNodes().isEmpty(), "\"$text\" shows")

    @Test
    fun offIsOneSwitchThatOpensTheRest() = shows {
        onNodeWithTag(OVERLAY_ENABLED_TAG).assertIsOff()
        nothingWith("Copy link")
        onNodeWithTag(OVERLAY_ENABLED_TAG).performClick()
        waitForIdle()
        assertTrue(overlay.enabled)
        onNodeWithTag(OVERLAY_ENABLED_TAG).assertIsOn()
        onNodeWithText("http://127.0.0.1:43822/overlay").assertIsDisplayed()
        onNodeWithText("Copy link").assertIsDisplayed()
    }

    /** The title is a text of its own next to the switch, so a screen reader needs it on the switch too. */
    @Test
    fun aScreenReaderHearsWhatEachSwitchIsFor() = shows(OverlaySettings(enabled = true)) {
        onNodeWithTag(OVERLAY_ENABLED_TAG).assert(hasContentDescription("Use the overlay"))
        onNodeWithTag(OVERLAY_NEXT_TAG).assert(hasContentDescription("Show the next requests"))
        onNodeWithTag(OVERLAY_HIDE_DONORS_TAG).assert(hasContentDescription("Hide donor names"))
    }

    @Test
    fun theSizeForObsFollowsTheLayout() = shows(OverlaySettings(enabled = true)) {
        onNodeWithText("Set the width to 480 and the height to 120.").assertIsDisplayed()
        onNodeWithText("Large").performClick()
        waitForIdle()
        assertEquals(OverlayLayout.Large, overlay.layout)
        onNodeWithText("Set the width to 440 and the height to 640.").assertIsDisplayed()
    }

    @Test
    fun everyChoiceIsKept() = shows(OverlaySettings(enabled = true)) {
        onNodeWithText("10 s per song").performClick()
        onNodeWithTag(OVERLAY_NEXT_TAG).performClick()
        onNodeWithTag(OVERLAY_HIDE_DONORS_TAG).performClick()
        waitForIdle()
        assertEquals(
            OverlaySettings(enabled = true, visibility = OverlayVisibility.PerSong, showNext = true, hideDonorNames = true),
            overlay,
        )
        onNodeWithText("Every new song shows for 10 seconds.").assertIsDisplayed()
    }

    @Test
    fun thePreviewOpensWhileThePageIsThere() = shows(OverlaySettings(enabled = true)) {
        onNodeWithText("Open preview").assertIsNotEnabled()
        status.value = running
        waitForIdle()
        onNodeWithText("Open preview").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(listOf("http://127.0.0.1:43822/overlay?preview=1"), opened)
    }

    @Test
    fun aTakenPortSaysSoAndCanBeTriedAgain() = shows(OverlaySettings(enabled = true)) {
        nothingWith("Try again")
        status.value = OverlayStatus.PortTaken(43822)
        waitForIdle()
        onNodeWithText("Another program is using port 43822, so the overlay can’t start. Close that program; Requestify keeps trying.").assertIsDisplayed()
        onNodeWithText("http://127.0.0.1:43822/overlay").assertIsDisplayed()
        onNodeWithText("Try again").performClick()
        waitForIdle()
        assertEquals(1, retries)
        status.value = running
        waitForIdle()
        nothingWith("Try again")
    }
}
