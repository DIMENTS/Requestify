package nl.diments.requestify.ui.setup

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.jsonPrimitive
import nl.diments.requestify.core.storage.deleteTestDir
import nl.diments.requestify.core.settings.ChannelPointsSettings
import nl.diments.requestify.core.settings.ChatPermission
import nl.diments.requestify.core.settings.TwitchAccount
import nl.diments.requestify.core.twitch.FakeTwitch
import nl.diments.requestify.ui.theme.BrandSeed
import nl.diments.requestify.ui.theme.RequestifyTheme

@OptIn(ExperimentalTestApi::class, ExperimentalPathApi::class)
class TwitchCardTest {
    private val originalLocale = Locale.getDefault()
    private lateinit var dir: Path
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @BeforeTest fun setUp() {
        Locale.setDefault(Locale.ENGLISH)
        dir = createTempDirectory("requestify-twitch-card")
    }

    @AfterTest fun tearDown() {
        scope.cancel()
        dir.deleteTestDir()
        Locale.setDefault(originalLocale)
    }

    private fun parts(
        loggedIn: Boolean = false,
        account: TwitchAccount? = null,
        twitch: FakeTwitch = FakeTwitch(),
        botAccount: TwitchAccount? = null,
        botLoggedIn: Boolean = botAccount != null,
    ) = TwitchSetupParts(dir, scope, twitch, loggedIn, account, botAccount = botAccount, botLoggedIn = botLoggedIn)

    private val affiliate = TwitchAccount("42", "diments", "DIMENTS", "affiliate")

    private fun ComposeUiTest.show(p: TwitchSetupParts) =
        setContent { RequestifyTheme(BrandSeed, dark = true) { TwitchCard(p.vm, p.botVm) } }

    @Test
    fun loggedOutShowsLoginButton() = runDesktopComposeUiTest(width = 900, height = 900) {
        show(parts())
        onNode(hasText("Log in with Twitch") and hasClickAction()).assertIsDisplayed()
        onNodeWithText("Not connected").assertIsDisplayed()
        onNodeWithText("Log out").assertDoesNotExist()
    }

    @Test
    fun codeIsShownWithCopyAndOpen() = runDesktopComposeUiTest(width = 900, height = 900) {
        val p = parts(twitch = FakeTwitch().apply { pendingPolls = Int.MAX_VALUE })
        show(p)
        onNode(hasText("Log in with Twitch") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("ABCDEFGH").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("ABCDEFGH").assertIsDisplayed()
        onNodeWithText("Waiting until you confirm…").assertIsDisplayed()

        onNode(hasText("Copy") and hasClickAction()).performClick()
        assertEquals(listOf("ABCDEFGH"), p.copied)
        onNode(hasText("Open browser") and hasClickAction()).performClick()
        assertEquals(listOf("https://www.twitch.tv/activate?public=true&device-code=ABCDEFGH"), p.opened)

        onNode(hasText("Cancel") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("ABCDEFGH").fetchSemanticsNodes().isEmpty() }
        onNode(hasText("Log in with Twitch") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun aCopyThatFailsNeverSaysCopied() = runDesktopComposeUiTest(width = 900, height = 900) {
        val p = parts(twitch = FakeTwitch().apply { pendingPolls = Int.MAX_VALUE })
        p.clipboardWorks = false // another program holds the clipboard
        show(p)
        onNode(hasText("Log in with Twitch") and hasClickAction()).performClick()
        awaitText("ABCDEFGH")

        onNode(hasText("Copy") and hasClickAction()).performClick()
        waitForIdle()
        onNodeWithText("Copied").assertDoesNotExist()

        p.clipboardWorks = true
        onNode(hasText("Copy") and hasClickAction()).performClick()
        onNodeWithText("Copied").assertIsDisplayed()
        assertEquals(listOf("ABCDEFGH"), p.copied)
    }

    @Test
    fun anUnreachableTwitchSaysSo() = runDesktopComposeUiTest(width = 900, height = 900) {
        val p = parts(twitch = FakeTwitch().apply { deviceDown = true })
        show(p)
        onNode(hasText("Log in with Twitch") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Couldn’t reach Twitch", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNode(hasText("Log in with Twitch") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun loggedInShowsAccountAndAffiliateTag() = runDesktopComposeUiTest(width = 900, height = 900) {
        show(parts(loggedIn = true, account = affiliate))
        onNodeWithText("DIMENTS").assertIsDisplayed()
        onNodeWithText("Connected").assertIsDisplayed()
        onNodeWithText("Affiliate").assertIsDisplayed()
        onNode(hasText("Log out") and hasClickAction()).assertIsDisplayed()
        onNodeWithText("!sr in chat").assertIsDisplayed()
        onNodeWithText("Everyone").assertIsDisplayed()
        onNodeWithText("Cheer with a Spotify link or !sr").assertIsDisplayed()
        onNodeWithText("Log in with Twitch").assertDoesNotExist()
    }

    @Test
    fun aPartnerGetsItsOwnTag() = runDesktopComposeUiTest(width = 900, height = 900) {
        show(parts(loggedIn = true, account = affiliate.copy(broadcasterType = "partner")))
        onNodeWithText("Partner").assertIsDisplayed()
    }

    @Test
    fun bitsNeedAnAffiliateOrPartner() = runDesktopComposeUiTest(width = 900, height = 900) {
        show(parts(loggedIn = true, account = affiliate.copy(broadcasterType = "")))
        onNodeWithText("Bits are only available to Twitch Affiliates and Partners.").assertIsDisplayed()
        onNode(hasContentDescription("Increase Cheer with a Spotify link or !sr")).assertIsNotEnabled()
        onNodeWithText("Affiliate").assertDoesNotExist()
    }

    @Test
    fun anAffiliateCanStepTheBitsMinimum() = runDesktopComposeUiTest(width = 900, height = 900) {
        val p = parts(loggedIn = true, account = affiliate)
        show(p)
        onNodeWithText("100").assertIsDisplayed()
        onNode(hasContentDescription("Increase Cheer with a Spotify link or !sr")).assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(150, p.settings.settings.value.twitch.bitsMinimum)
        onNode(hasContentDescription("Decrease Cheer with a Spotify link or !sr")).performClick()
        waitForIdle()
        onNode(hasContentDescription("Decrease Cheer with a Spotify link or !sr")).performClick() // 100, 50, then 1
        waitForIdle()
        onNode(hasContentDescription("Decrease Cheer with a Spotify link or !sr")).performClick()
        waitForIdle()
        assertEquals(1, p.settings.settings.value.twitch.bitsMinimum)
    }

    @Test
    fun thePermissionIsPickedFromAMenu() = runDesktopComposeUiTest(width = 900, height = 900) {
        val p = parts(loggedIn = true, account = affiliate)
        show(p)
        onNodeWithText("Everyone").performClick()
        onNodeWithText("Moderators").performClick()
        waitForIdle()
        assertEquals(ChatPermission.Moderators, p.settings.settings.value.twitch.chatPermission)
    }

    /** A screen reader reads the content description and leaves the text inside out, so the value has to be in it. */
    @Test
    fun aScreenReaderHearsWhoMayRequestAndWhetherTheCommandsAreOpen() = runDesktopComposeUiTest(width = 900, height = 1400) {
        val p = parts(loggedIn = true, account = affiliate)
        show(p)
        onNode(hasContentDescription("Who may request: Everyone") and hasClickAction()).assertIsDisplayed()
        p.vm.onChatPermission(ChatPermission.Moderators)
        onNode(hasContentDescription("Who may request: Moderators") and hasClickAction()).assertIsDisplayed()

        onNode(hasContentDescription("Commands, collapsed: !sr", substring = true) and hasClickAction()).performClick()
        onNode(hasContentDescription("Commands, expanded: !sr", substring = true) and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun thePingWhenASongStartsIsOffUntilSwitchedOn() = runDesktopComposeUiTest(width = 900, height = 900) {
        val p = parts(loggedIn = true, account = affiliate)
        show(p)
        onNodeWithText("In chat, if they waited five minutes or longer").assertIsDisplayed()
        onNode(hasContentDescription("Tell viewers when their song starts")).assertIsOff().performClick()
        waitForIdle()
        onNode(hasContentDescription("Tell viewers when their song starts")).assertIsOn()
        assertEquals(true, p.settings.settings.value.twitch.songStartPing)
    }

    @Test
    fun votingAwayShowsTheVotesNeededOnceItIsOn() = runDesktopComposeUiTest(width = 900, height = 1000) {
        val p = parts(loggedIn = true, account = affiliate)
        show(p)
        onNodeWithText("Free requests only. Twitch can’t refund Channel Points once a song has started.").assertIsDisplayed()
        onNodeWithText("Votes needed").assertDoesNotExist()
        onNode(hasContentDescription("Vote songs away with !voteskip")).assertIsOff().performClick()
        waitForIdle()
        onNodeWithText("Votes needed").assertIsDisplayed()
        onNode(hasContentDescription("Increase Votes needed")).performClick()
        waitForIdle()
        assertEquals(true, p.settings.settings.value.twitch.voteSkipEnabled)
        assertEquals(6, p.settings.settings.value.twitch.voteSkipVotes)

        onNode(hasContentDescription("!sr in chat")).performClick() // no chat commands, so no votes
        waitForIdle()
        onNode(hasContentDescription("Vote songs away with !voteskip")).assertIsNotEnabled().assertIsOff()
        onNodeWithText("Votes needed").assertDoesNotExist()
    }

    @Test
    fun aLaterCommandWhoseNameIsTakenSaysSoInItsOwnField() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val p = parts(loggedIn = true, account = affiliate)
        show(p)
        onNodeWithText("Commands").performClick()
        onNodeWithText("Skip").performTextClearance()
        onNodeWithText("Skip").performTextInput("voteskip")
        waitForIdle()
        onNodeWithText("Another command has this name. Pick a different one here.").assertIsDisplayed()
        onNodeWithText("Another command already uses this name").assertDoesNotExist()
        assertEquals("voteskip", p.settings.settings.value.twitch.commands.skip)

        // Its switch says so too: with the names folded away it would seem to work.
        val taken = "!voteskip is another command already. Give voting its own name under Commands."
        onNodeWithText(taken).assertIsDisplayed()
        onNodeWithText("Vote to skip").performTextClearance()
        onNodeWithText("Vote to skip").performTextInput("weg")
        waitForIdle()
        onNodeWithText(taken).assertDoesNotExist()
        onNode(hasContentDescription("Vote songs away with !weg")).assertIsDisplayed()
    }

    @Test
    fun theCommandsExpandAndADuplicateShowsAnError() = runDesktopComposeUiTest(width = 900, height = 1400) {
        val p = parts(loggedIn = true, account = affiliate)
        show(p)
        onNodeWithText("Skip").assertDoesNotExist()
        onNodeWithText("Commands").performClick()
        onNodeWithText("Skip").assertIsDisplayed()
        onNodeWithText("Open or close requests").assertIsDisplayed()

        onNodeWithText("Skip").performTextClearance()
        onNodeWithText("Skip").performTextInput("queue")
        waitForIdle()
        onAllNodesWithText("Another command already uses this name").fetchSemanticsNodes().let { assertEquals(2, it.size) }
        assertEquals("skip", p.settings.settings.value.twitch.commands.skip)
    }

    @Test
    fun theCommandNamesWrapBetweenCommands() = runDesktopComposeUiTest(width = 900, height = 1400) {
        val p = parts(loggedIn = true, account = affiliate)
        var width by mutableStateOf(600.dp)
        setContent { RequestifyTheme(BrandSeed, dark = true) { Box(Modifier.width(width)) { TwitchCard(p.vm, p.botVm) } } }
        var wrapped = 0
        for (each in 300..600 step 20) {
            width = each.dp
            waitForIdle()
            val line = onNode(hasText("wrongsong", substring = true), useUnmergedTree = true).fetchSemanticsNode()
            val layout = buildList<TextLayoutResult> { line.config[SemanticsActions.GetTextLayoutResult].action?.invoke(this) }.single()
            val text = layout.layoutInput.text.text
            for (i in 1 until layout.lineCount) {
                wrapped++
                val start = layout.getLineStart(i)
                assertTrue(text.startsWith("!", start) || text.startsWith("·", start), "$each dp: a line starts with \"${text.substring(start)}\"")
            }
        }
        assertTrue(wrapped > 0, "the names never wrapped")
    }

    @Test
    fun aDeadLoginAsksToLogInAgainAsTheSameAccount() = runDesktopComposeUiTest(width = 900, height = 900) {
        val p = parts(loggedIn = true, account = affiliate)
        p.auth.markLoginNeeded("Twitch refused the login")
        show(p)
        onNodeWithText("Your Twitch login has expired. Log in again.").assertIsDisplayed()
        onNodeWithText("Login expired").assertIsDisplayed()
        onNode(hasText("Log in again as DIMENTS") and hasClickAction()).assertIsDisplayed()
        // The account stays reachable: its settings and Log out are still there.
        onNodeWithText("!sr in chat").assertIsDisplayed()
        onNode(hasText("Log out") and hasClickAction()).performClick()
        waitForIdle()
        onNode(hasText("Log in with Twitch") and hasClickAction()).assertIsDisplayed()
        assertEquals(null, p.settings.settings.value.twitch.account)
    }

    @Test
    fun aLoginAsSomebodyElseSaysWhoAndHowToSwitch() = runDesktopComposeUiTest(width = 900, height = 900) {
        setContent { RequestifyTheme(BrandSeed, dark = true) { LoginErrorText(TwitchLoginState.OtherAccount("amod", "DIMENTS")) } }
        onNodeWithText("That was a login for amod, not DIMENTS.", substring = true).assertIsDisplayed()
        onNodeWithText("log out here first", substring = true).assertIsDisplayed()
    }

    @Test
    fun anAccountWhoseLoginIsGoneIsNotConnected() = runDesktopComposeUiTest(width = 900, height = 900) {
        // The account is set up, but there is no working login (the saved one could not be read, or was rolled back).
        show(parts(loggedIn = false, account = affiliate))
        onNodeWithText("Login expired").assertIsDisplayed()
        onNodeWithText("Connected").assertDoesNotExist()
        onNode(hasText("Log in again as DIMENTS") and hasClickAction()).assertIsDisplayed()
    }

    private val own = ChannelPointsSettings(
        enabled = true,
        rewardId = "rw-1",
        managed = true,
        title = "Song request",
        cost = 500,
        prompt = "Type a song",
    )

    private fun pointsParts(points: ChannelPointsSettings, account: TwitchAccount = affiliate) =
        TwitchSetupParts(dir, scope, FakeTwitch(), loggedIn = true, account = account, points = points)

    private fun ComposeUiTest.awaitText(text: String, substring: Boolean = false) =
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun nonAffiliateRowDisabled() = runDesktopComposeUiTest(width = 900, height = 1200) {
        show(pointsParts(ChannelPointsSettings(), account = affiliate.copy(broadcasterType = "")))
        onNodeWithText("Channel Points are only available to Twitch Affiliates and Partners.").assertIsDisplayed()
        onNode(hasContentDescription("Channel Points reward")).assertIsNotEnabled()
    }

    @Test
    fun anAffiliateSwitchesOnAndCreatesTheRewardFromTheSheet() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(ChannelPointsSettings())
        show(p)
        onNodeWithText("Viewers spend Channel Points on a song request").assertIsDisplayed()
        onNode(hasContentDescription("Channel Points reward")).performClick()
        awaitText("Create new reward")
        onNode(hasText("Create") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 10_000) { p.settings.settings.value.twitch.channelPoints.rewardId != null }
        assertEquals(1, p.helix.creates.size)
        assertEquals(true, p.settings.settings.value.twitch.channelPoints.managed)
        awaitText("Open while requests are open")
        onAllNodesWithText("Create new reward").fetchSemanticsNodes().let { assertEquals(0, it.size, "the sheet is closed") }
        onNodeWithText("Song request").assertIsDisplayed()
    }

    @Test
    fun theSheetGroupsOwnAndForeignRewards() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(ChannelPointsSettings())
        p.helix.rewards += p.helix.reward("rw-1")
        p.helix.manageable += "rw-1"
        p.helix.rewards += p.helix.reward("rw-2", title = "Hydrate", cost = 100)
        show(p)
        onNode(hasContentDescription("Channel Points reward")).performClick()
        awaitText("Made elsewhere")
        onNodeWithText("Made by Requestify").assertIsDisplayed()
        onNodeWithText("Hydrate").assertIsDisplayed()
        onNodeWithText("Recommended").assertIsDisplayed()
        onNode(hasText("Use") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 10_000) { p.settings.settings.value.twitch.channelPoints.rewardId == "rw-1" }
        assertEquals(emptyList(), p.helix.creates, "no duplicate")
        assertEquals(true, p.settings.settings.value.twitch.channelPoints.managed)
    }

    @Test
    fun foreignLinkShowsWarningFirst() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(ChannelPointsSettings())
        p.helix.rewards += p.helix.reward("rw-2", title = "Hydrate", cost = 100)
        show(p)
        onNode(hasContentDescription("Channel Points reward")).performClick()
        awaitText("Made elsewhere")
        onNode(hasText("Link directly") and hasClickAction()).performClick()

        onNodeWithText("Link without management?").assertIsDisplayed()
        onNodeWithText("No refunds and no fulfilling", substring = true).assertIsDisplayed()
        onNodeWithText("Not paused when requests close", substring = true).assertIsDisplayed()
        onNodeWithText("No catch-up after a restart", substring = true).assertIsDisplayed()
        onNodeWithText("read-only here", substring = true).assertIsDisplayed()
        assertEquals(null, p.settings.settings.value.twitch.channelPoints.rewardId, "nothing is linked before the user agrees")

        onNode(hasText("Link anyway") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 10_000) { p.settings.settings.value.twitch.channelPoints.rewardId == "rw-2" }
        assertEquals(false, p.settings.settings.value.twitch.channelPoints.managed)
        awaitText("Linked without management: Requestify cannot refund points")
        onNode(hasText("Copy as Requestify reward") and hasClickAction()).assertIsDisplayed()
        assertEquals(emptyList(), p.helix.patches + p.helix.creates)
    }

    @Test
    fun aRewardWithoutTextCannotBeLinkedDirectly() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(ChannelPointsSettings())
        p.helix.rewards += p.helix.reward("rw-2", title = "Hydrate", cost = 100).copy(isUserInputRequired = false)
        show(p)
        onNode(hasContentDescription("Channel Points reward")).performClick()
        awaitText("Made elsewhere")
        onNodeWithText("Hydrate").assertIsDisplayed()
        onNode(hasText("Link directly") and hasClickAction()).assertDoesNotExist()
        onNodeWithText("Asks viewers for no text, so it can’t take a song. Copy it instead.").assertIsDisplayed()
        onNode(hasText("Copy as Requestify reward") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun aCopyAsksForTheNameAndReportsADuplicate() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(ChannelPointsSettings())
        p.helix.rewards += p.helix.reward("rw-2", title = "Hydrate", cost = 100)
        p.helix.createStatus = 400
        show(p)
        onNode(hasContentDescription("Channel Points reward")).performClick()
        awaitText("Made elsewhere")
        onNode(hasText("Copy as Requestify reward") and hasClickAction()).performClick()
        onNode(hasText("Copy") and hasClickAction()).performClick()
        awaitText("Another reward on your channel already has this name.")

        p.helix.createStatus = 200
        onNode(hasText("Name")).performTextClearance()
        onNode(hasText("Name")).performTextInput("Hydrate 2")
        onNode(hasText("Copy") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 10_000) { p.settings.settings.value.twitch.channelPoints.rewardId != null }
        assertEquals("Hydrate 2", p.settings.settings.value.twitch.channelPoints.title)
        assertEquals(100, p.settings.settings.value.twitch.channelPoints.cost)
    }

    @Test
    fun anOwnRewardShowsItsSettingsAndPausesWithTheRequests() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(own)
        p.helix.rewards += p.helix.reward("rw-1")
        p.helix.manageable += "rw-1"
        show(p)
        onNodeWithText("Song request").assertIsDisplayed()
        onNodeWithText("Type a song").assertIsDisplayed()
        onNodeWithText("500").assertIsDisplayed()
        onNodeWithText("Open while requests are open").assertIsDisplayed()
        onNodeWithText("Change this in the Twitch dashboard").assertDoesNotExist()

        p.requestsOpen.value = false
        onNodeWithText("Paused: no new requests right now").assertIsDisplayed()

        onNode(hasContentDescription("Increase Cost")).performClick()
        waitUntil(timeoutMillis = 10_000) { p.settings.settings.value.twitch.channelPoints.cost == 550 }
    }

    @Test
    fun quickClicksOnTheCostAllCount() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(own)
        p.helix.rewards += p.helix.reward("rw-1")
        p.helix.manageable += "rw-1"
        val answer = CompletableDeferred<Unit>()
        p.helix.updateHold = answer
        show(p)
        onNode(hasContentDescription("Increase Cost")).performClick()
        onNodeWithText("550").assertIsDisplayed()
        onNode(hasContentDescription("Increase Cost")).performClick()
        onNodeWithText("600").assertIsDisplayed()

        answer.complete(Unit)
        waitUntil(timeoutMillis = 10_000) { p.settings.settings.value.twitch.channelPoints.cost == 600 }
        onNodeWithText("600").assertIsDisplayed()
    }

    @Test
    fun aBlankRewardNameGoesBackToTheSavedOne() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(own)
        p.helix.rewards += p.helix.reward("rw-1")
        p.helix.manageable += "rw-1"
        show(p)
        val name = onNode(hasText("Name"))
        val prompt = onNode(hasText("Type a song"))

        name.performTextClearance()
        prompt.performClick()
        onNodeWithText("Song request").assertIsDisplayed()

        name.performTextReplacement("   ")
        name.performImeAction()
        onNodeWithText("Song request").assertIsDisplayed()
        assertEquals(emptyList(), p.helix.patches, "Twitch keeps its name, and the card shows it")

        // An empty text is allowed.
        prompt.performTextClearance()
        name.performClick()
        waitUntil(timeoutMillis = 10_000) { p.settings.settings.value.twitch.channelPoints.prompt == "" }
    }

    @Test
    fun aLinkedForeignRewardIsReadOnly() = runDesktopComposeUiTest(width = 900, height = 1200) {
        show(pointsParts(own.copy(managed = false)))
        onNodeWithText("Linked without management: Requestify cannot refund points").assertIsDisplayed()
        onNodeWithText("Change this in the Twitch dashboard").assertIsDisplayed()
        onNodeWithText("500 points").assertIsDisplayed()
        onAllNodesWithText("Increase Cost").fetchSemanticsNodes().let { assertEquals(0, it.size) }
    }

    @Test
    fun theCardSaysWhileTwitchDoesNotMatch() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(own)
        p.helix.rewards += p.helix.reward("rw-1")
        p.helix.manageable += "rw-1"
        p.helix.updateStatus = 500
        show(p)
        p.rewards.start()
        p.requestsOpen.value = false
        awaitText("Twitch still has the old setting. Requestify keeps trying.")
        p.helix.updateStatus = 200
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Twitch still has the old setting. Requestify keeps trying.").fetchSemanticsNodes().isEmpty()
        }
        p.rewards.stop()
    }

    @Test
    fun aRemovedRewardOffersCreateAgain() = runDesktopComposeUiTest(width = 900, height = 1200) {
        val p = pointsParts(own.copy(rewardRemoved = true))
        show(p)
        onNodeWithText("The reward was removed on Twitch").assertIsDisplayed()
        onNode(hasText("Create again") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 10_000) { p.settings.settings.value.twitch.channelPoints.rewardId == "new-1" }
        assertEquals(false, p.settings.settings.value.twitch.channelPoints.rewardRemoved)
        assertEquals("Song request", p.helix.creates.single().body!!.getValue("title").jsonPrimitive.content)
    }

    private val bot = TwitchAccount("7", "mybot", "MyBot")

    @Test
    fun theBotSectionOffersToConnect() = runDesktopComposeUiTest(width = 900, height = 1400) {
        show(parts(loggedIn = true, account = affiliate))
        onNodeWithText("Bot account (optional)").assertIsDisplayed()
        onNode(hasText("Connect bot") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun aConnectedBotShowsWhoRepliesAndTheModTip() = runDesktopComposeUiTest(width = 900, height = 1400) {
        val p = parts(loggedIn = true, account = affiliate, botAccount = bot)
        p.bot.reset() // moderator unknown...
        kotlinx.coroutines.runBlocking { p.bot.checkModerator() } // ...then Twitch says: not a moderator
        show(p)
        onNodeWithText("Replies come from @MyBot").assertIsDisplayed()
        onNode(hasText("Disconnect") and hasClickAction()).assertIsDisplayed()
        onNodeWithText("Make your bot a moderator", substring = true).assertIsDisplayed()
        onNodeWithText("/mod mybot").assertIsDisplayed()
        onAllNodes(hasText("Copy") and hasClickAction()).onFirst().performClick()
        assertEquals(listOf("/mod mybot"), p.copied)
        onNode(hasText("Check again") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun theBotsDeadLoginShowsTheBanner() = runDesktopComposeUiTest(width = 900, height = 1400) {
        show(parts(loggedIn = true, account = affiliate, botAccount = bot, botLoggedIn = false))
        onNodeWithText("The bot needs to log in again").assertIsDisplayed()
        onNode(hasText("Log in again") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun noBotSectionWhileLoggedOut() = runDesktopComposeUiTest(width = 900, height = 900) {
        show(parts())
        onNodeWithText("Bot account (optional)").assertDoesNotExist()
    }

    @Test
    fun theBotsDeadLoginSaysRepliesComeFromYou() = runDesktopComposeUiTest(width = 900, height = 1400) {
        show(parts(loggedIn = true, account = affiliate, botAccount = bot, botLoggedIn = false))
        onNodeWithText("Replies come from you for now; @MyBot can't send").assertIsDisplayed()
        onNodeWithText("Replies come from @MyBot").assertDoesNotExist()
    }

    @Test
    fun anUnknownModeratorStatusStillShowsTheTip() = runDesktopComposeUiTest(width = 900, height = 1400) {
        show(parts(loggedIn = true, account = affiliate, botAccount = bot)) // the moderator check has not answered
        onNodeWithText("Make your bot a moderator", substring = true).assertIsDisplayed()
        onNode(hasText("Check again") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun theBotSectionSaysWhenItIsYourOwnAccount() = runDesktopComposeUiTest(width = 900, height = 1400) {
        // The browser is logged in as the streamer (user 42): Twitch approves the bot's code as the streamer.
        show(parts(loggedIn = true, account = affiliate, twitch = FakeTwitch().apply { pendingPolls = 0 }))
        onNode(hasText("Connect bot") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 20_000) {
            onAllNodesWithText("That is your own account", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("That is your own account", substring = true).assertIsDisplayed()
    }
}
