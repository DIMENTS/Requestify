package nl.diments.requestify.ui.setup

import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.SaveContext
import nl.diments.requestify.core.storage.deleteTestDir
import nl.diments.requestify.core.secrets.SecretKeys
import nl.diments.requestify.core.settings.ChannelPointsSettings
import nl.diments.requestify.core.settings.ChatCommandNames
import nl.diments.requestify.core.settings.ChatPermission
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.settings.TwitchAccount
import nl.diments.requestify.core.settings.TwitchSettings
import nl.diments.requestify.core.settings.setForTest
import nl.diments.requestify.core.twitch.FakeTwitch
import nl.diments.requestify.core.twitch.auth.TwitchAuthStatus
import nl.diments.requestify.core.twitch.points.FakeRewardsHelix

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class TwitchSetupViewModelTest {
    private lateinit var dir: Path

    @BeforeTest fun setUp() { dir = createTempDirectory("requestify-twitch-setup") }
    @AfterTest fun tearDown() { dir.deleteTestDir() }

    private val account = TwitchAccount("42", "diments", "DIMENTS", "affiliate")

    private fun TestScope.parts(
        loggedIn: Boolean = false,
        account: TwitchAccount? = null,
        botAccount: TwitchAccount? = null,
        configure: FakeTwitch.() -> Unit = {},
    ): TwitchSetupParts {
        val twitch = FakeTwitch(
            now = { currentTime },
            dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher,
        ).apply(configure)
        return TwitchSetupParts(dir, backgroundScope, twitch, loggedIn, account, clock = { currentTime }, botAccount = botAccount)
    }

    @Test
    fun loginShowsCodeThenSavesAccount() = runTest {
        val p = parts()
        assertEquals(TwitchLoginState.Idle, p.vm.login.value)

        p.vm.onLogin()
        runCurrent()
        val shown = assertIs<TwitchLoginState.ShowingCode>(p.vm.login.value)
        assertEquals("ABCDEFGH", shown.code.userCode)

        p.vm.onOpenBrowser()
        p.vm.onCopyCode()
        assertEquals(listOf(shown.code.verificationUri), p.opened)
        assertEquals(listOf("ABCDEFGH"), p.copied)

        advanceTimeBy(5.seconds) // the first poll: still pending
        runCurrent()
        assertIs<TwitchLoginState.ShowingCode>(p.vm.login.value)
        assertNull(p.settings.settings.value.twitch.account)

        advanceTimeBy(5.seconds) // the user confirmed
        runCurrent()
        assertEquals(TwitchLoginState.Idle, p.vm.login.value)
        assertEquals(TwitchAuthStatus.LoggedIn, p.auth.status.value)
        assertEquals(TwitchAccount("42", "diments", "DIMENTS", "affiliate"), p.settings.settings.value.twitch.account)
    }

    @Test
    fun expiredCodeShowsExpired() = runTest {
        val p = parts { pendingPolls = Int.MAX_VALUE }
        p.vm.onLogin()
        runCurrent()
        assertIs<TwitchLoginState.ShowingCode>(p.vm.login.value)

        advanceTimeBy(1_801.seconds)
        runCurrent()
        assertEquals(TwitchLoginState.Expired, p.vm.login.value)
        assertEquals(TwitchAuthStatus.LoggedOut, p.auth.status.value)
        assertNull(p.settings.settings.value.twitch.account)
    }

    @Test
    fun twitchBeingDownIsUnreachable() = runTest {
        val p = parts { deviceDown = true }
        p.vm.onLogin()
        runCurrent()
        assertEquals(TwitchLoginState.Unreachable, p.vm.login.value)
    }

    @Test
    fun cancellingALoginGoesBackToIdleAndAllowsANewOne() = runTest {
        val p = parts { pendingPolls = Int.MAX_VALUE }
        p.vm.onLogin()
        runCurrent()
        assertIs<TwitchLoginState.ShowingCode>(p.vm.login.value)

        p.vm.onCancelLogin()
        runCurrent()
        assertEquals(TwitchLoginState.Idle, p.vm.login.value)

        p.vm.onLogin()
        runCurrent()
        assertIs<TwitchLoginState.ShowingCode>(p.vm.login.value)
    }

    @Test
    fun loginKeepsTheAccountWhenTheProfileCannotBeRead() = runTest {
        // The id server's answer is enough to know who logged in; the profile only adds the display name and type.
        val p = parts { usersDown = true }
        p.vm.onLogin()
        runCurrent()
        advanceTimeBy(10.seconds)
        runCurrent()
        assertEquals(TwitchLoginState.Idle, p.vm.login.value)
        assertEquals(TwitchAccount("42", "diments", "diments", ""), p.settings.settings.value.twitch.account)
    }

    @Test
    fun logoutClearsAccount() = runTest {
        val p = parts(loggedIn = true, account = account)
        p.vm.onLogout()
        runCurrent()
        assertNull(p.settings.settings.value.twitch.account)
        assertEquals(TwitchAuthStatus.LoggedOut, p.auth.status.value)
        assertNull(p.secrets.get(SecretKeys.TWITCH_REFRESH_TOKEN))
    }

    @Test
    fun chatAndBitsSettingsAreSaved() = runTest {
        val p = parts(loggedIn = true, account = account)
        p.vm.onChatEnabled(false)
        p.vm.onChatPermission(ChatPermission.Moderators)
        p.vm.onBitsEnabled(false)
        p.vm.onBitsMinimum(250)
        val twitch = p.settings.settings.value.twitch
        assertEquals(false, twitch.chatEnabled)
        assertEquals(ChatPermission.Moderators, twitch.chatPermission)
        assertEquals(false, twitch.bitsEnabled)
        assertEquals(250, twitch.bitsMinimum)
        assertEquals(twitch, p.vm.settings.value.twitch)
    }

    @Test
    fun theBitsMinimumStaysBetween1And10000() = runTest {
        val p = parts(loggedIn = true, account = account)
        p.vm.onBitsMinimum(0)
        assertEquals(1, p.settings.settings.value.twitch.bitsMinimum)
        p.vm.onBitsMinimum(50_000)
        assertEquals(10_000, p.settings.settings.value.twitch.bitsMinimum)
    }

    @Test
    fun commandNamesAreNormalisedAndDuplicatesRefused() = runTest {
        val p = parts(loggedIn = true, account = account)

        p.vm.onCommandName { it.copy(song = "  !NowPlaying ") }
        assertEquals("nowplaying", p.settings.settings.value.twitch.commands.song)
        assertTrue(p.vm.commandErrors.value.isEmpty())

        p.vm.onCommandName { it.copy(skip = "queue") } // taken by !queue
        assertEquals("skip", p.settings.settings.value.twitch.commands.skip, "a duplicate is not saved")
        assertEquals(CommandError.Duplicate, p.vm.commandErrors.value[CommandField.Skip])
        assertEquals(CommandError.Duplicate, p.vm.commandErrors.value[CommandField.Queue])
        assertEquals("queue", p.vm.commands.value.skip, "the field still shows what was typed")

        p.vm.onCommandName { it.copy(skip = "!  ") } // nothing left once trimmed
        assertEquals("skip", p.settings.settings.value.twitch.commands.skip, "a blank name is not saved")
        assertEquals(mapOf(CommandField.Skip to CommandError.Blank), p.vm.commandErrors.value)

        p.vm.onCommandName { it.copy(skip = "next") } // fixed: saved, errors gone
        assertEquals("next", p.settings.settings.value.twitch.commands.skip)
        assertTrue(p.vm.commandErrors.value.isEmpty())
    }

    /** A streamer who had a "voteskip" already is not stopped by a command that came later with that name. */
    @Test
    fun theDefaultNameOfALaterCommandGivesWayToTheStreamersOwn() = runTest {
        val p = parts(loggedIn = true, account = account)
        p.vm.onCommandName { it.copy(skip = "voteskip") }
        assertEquals("voteskip", p.settings.settings.value.twitch.commands.skip, "saved")
        assertEquals(mapOf(CommandField.VoteSkip to CommandError.GivesWay), p.vm.commandErrors.value)

        p.vm.onCommandName { it.copy(song = "nu") }
        assertEquals("nu", p.settings.settings.value.twitch.commands.song, "the other names can still be changed")

        p.vm.onCommandName { it.copy(voteSkip = "nu") } // a name of its own that is taken
        assertEquals("voteskip", p.settings.settings.value.twitch.commands.voteSkip, "not saved")
        assertEquals(CommandError.Duplicate, p.vm.commandErrors.value[CommandField.VoteSkip])
        assertEquals(CommandError.Duplicate, p.vm.commandErrors.value[CommandField.Song])

        p.vm.onCommandName { it.copy(voteSkip = "weg") }
        assertEquals("weg", p.settings.settings.value.twitch.commands.voteSkip)
        assertTrue(p.vm.commandErrors.value.isEmpty())
    }

    /** Neither of the two is the older one, and chat would only know one of them: it is an error, not a name that gives way. */
    @Test
    fun aLaterCommandDoesNotTakeTheDefaultNameOfAnotherLaterOne() = runTest {
        val p = parts(loggedIn = true, account = account)
        p.vm.onCommandName { it.copy(voteSkip = "requests") }
        assertEquals(
            mapOf(CommandField.Requests to CommandError.Duplicate, CommandField.VoteSkip to CommandError.Duplicate),
            p.vm.commandErrors.value,
        )
        assertEquals("voteskip", p.settings.settings.value.twitch.commands.voteSkip, "not saved")
    }

    @Test
    fun aNameThatGivesWaySaysSoFromTheStart() = runTest {
        val p = parts(loggedIn = true, account = account)
        p.vm.onCommandName { it.copy(skip = "voteskip") }
        val next = TwitchSetupParts(dir, backgroundScope, settings = p.settings).vm
        assertEquals(mapOf(CommandField.VoteSkip to CommandError.GivesWay), next.commandErrors.value)
    }

    @Test
    fun theVotesNeededStayBetweenTwoAndFifty() = runTest {
        val p = parts(loggedIn = true, account = account)
        assertEquals(5, p.settings.settings.value.twitch.voteSkipVotes)
        p.vm.onVoteSkipVotes(1)
        assertEquals(2, p.settings.settings.value.twitch.voteSkipVotes)
        p.vm.onVoteSkipVotes(51)
        assertEquals(50, p.settings.settings.value.twitch.voteSkipVotes)
    }

    @Test
    fun commandNamesThatCouldNotBeReadAtStartAreNotReplacedByTheDefaults() = runTest {
        val file = dir.resolve("settings.json").createDirectory() // cannot be read, like a file another program holds
        val store = JsonFileStore(file, Settings.serializer(), retryDelaysMs = emptyList()) { Settings() }
        val io = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        val settings = SettingsStore(store, SaveContext(backgroundScope, { currentTime }, io))
        val vm = TwitchSetupParts(dir, backgroundScope, settings = settings).vm
        runCurrent()
        vm.onCommandName { it.copy(song = "skip") } // refused: used twice
        assertTrue(settings.loadFailed.value)

        file.deleteExisting()
        store.write(Settings(twitch = TwitchSettings(commands = ChatCommandNames(request = "plaatje", song = "nu", skip = "volgende"))))
        advanceTimeBy(6.seconds) // read again in the background
        runCurrent()
        assertEquals("plaatje", vm.commands.value.request, "the fields show the streamer's own names")
        assertTrue(vm.commandErrors.value.isEmpty())

        vm.onCommandName { it.copy(skip = "next") }
        assertEquals(ChatCommandNames(request = "plaatje", song = "nu", skip = "next"), settings.settings.value.twitch.commands)
    }

    @Test
    fun aCommandNameWithASpaceIsRefused() = runTest {
        val p = parts(loggedIn = true, account = account)
        p.vm.onCommandName { it.copy(request = "song request") } // could never match: a command is the first word
        assertEquals("sr", p.settings.settings.value.twitch.commands.request, "not saved")
        assertEquals(mapOf(CommandField.Request to CommandError.Whitespace), p.vm.commandErrors.value)
        assertEquals(mapOf(CommandField.Song to CommandError.Whitespace), commandNameErrors(ChatCommandNames(song = "now\tplaying")))
    }

    /** The name of a command that came with an update may be in use: the card says so before anything is typed. */
    @Test
    fun aNewCommandWhoseNameIsTakenShowsSoAtOnce() = runTest {
        val p = parts(loggedIn = true, account = account)
        p.vm.onCommandName { it.copy(requests = "requests", request = "aanvraag") }
        assertTrue(p.vm.commandErrors.value.isEmpty())
        p.settings.setForTest { it.copy(twitch = it.twitch.copy(commands = ChatCommandNames(request = "requests"))) } // as an older version saved it
        val vm = TwitchSetupParts(dir, backgroundScope, settings = p.settings).vm
        assertEquals(mapOf(CommandField.Requests to CommandError.GivesWay), vm.commandErrors.value)
        vm.onCommandName { it.copy(requests = "verzoeken") }
        assertEquals(ChatCommandNames(request = "requests", requests = "verzoeken"), p.settings.settings.value.twitch.commands)
        assertTrue(vm.commandErrors.value.isEmpty())
    }

    @Test
    fun aLoginSavesTheAccountBeforeItsProfileIsKnown() = runTest {
        // The Twitch session connects as soon as the login works: without the channel's id nothing would be heard.
        val gate = CompletableDeferred<Unit>()
        val p = parts { usersGate = gate }
        p.vm.onLogin()
        runCurrent()
        advanceTimeBy(10.seconds) // approved; the profile request is now waiting
        runCurrent()
        assertEquals(TwitchAuthStatus.LoggedIn, p.auth.status.value)
        assertEquals(TwitchAccount("42", "diments", "diments", ""), p.settings.settings.value.twitch.account)

        gate.complete(Unit)
        runCurrent()
        assertEquals(TwitchLoginState.Idle, p.vm.login.value)
        assertEquals(TwitchAccount("42", "diments", "DIMENTS", "affiliate"), p.settings.settings.value.twitch.account)
    }

    @Test
    fun loggingInAgainKeepsTheKnownProfileWhileItIsLookedUp() = runTest {
        val known = TwitchAccount("42", "diments", "DIMENTS", "partner")
        val p = parts(account = known) { usersDown = true }
        p.vm.onLogin()
        runCurrent()
        advanceTimeBy(10.seconds)
        runCurrent()
        assertEquals(TwitchLoginState.Idle, p.vm.login.value)
        assertEquals(known, p.settings.settings.value.twitch.account)
    }

    @Test
    fun cancellingWhileTheAccountIsLookedUpStillFinishesTheLogin() = runTest {
        val gate = CompletableDeferred<Unit>()
        val p = parts { usersGate = gate }
        p.vm.onLogin()
        runCurrent()
        advanceTimeBy(10.seconds) // approved; the profile request is now waiting
        runCurrent()

        p.vm.onCancelLogin()
        gate.complete(Unit)
        runCurrent()
        assertEquals(TwitchAuthStatus.LoggedIn, p.auth.status.value)
        assertEquals("DIMENTS", p.settings.settings.value.twitch.account?.displayName, "never logged in without an account")
    }

    @Test
    fun cancellingWhileTwitchIsAskedWhoLoggedInLeavesNoHalfLogin() = runTest {
        val gate = CompletableDeferred<Unit>()
        val p = parts { validateGate = gate }
        p.vm.onLogin()
        runCurrent()
        advanceTimeBy(10.seconds) // the tokens are saved; TwitchAuth is asking who logged in
        runCurrent()

        p.vm.onCancelLogin()
        runCurrent()
        assertEquals(TwitchAuthStatus.LoggedOut, p.auth.status.value)
        assertNull(p.secrets.get(SecretKeys.TWITCH_REFRESH_TOKEN))
        assertNull(p.settings.settings.value.twitch.account)
    }

    @Test
    fun aLogoutWhoseSettingsCannotBeSavedYetStillLogsOut() = runTest {
        val p = parts(loggedIn = true, account = account)
        // Writing the settings fails while a non-empty directory sits where the file goes.
        val file = dir.resolve("twitch-settings.json")
        file.deleteExisting()
        file.createDirectory()
        file.resolve("keep").writeText("x")

        p.vm.onLogout()
        runCurrent()
        assertEquals(false, p.vm.saveFailed.value)
        assertEquals(null, p.settings.settings.value.twitch.account, "applied at once, saving retried")
        assertEquals(null, p.secrets.get(SecretKeys.TWITCH_REFRESH_TOKEN))
    }

    @Test
    fun logoutPausesTheOwnRewardFirst() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val helix = FakeRewardsHelix().apply {
                rewards += reward("rw-1")
                manageable += "rw-1"
            }
            val points = ChannelPointsSettings(enabled = true, rewardId = "rw-1", managed = true, title = "Song request", cost = 500)
            val p = TwitchSetupParts(dir, scope, FakeTwitch(), loggedIn = true, account = account, points = points, helix = helix)
            p.vm.onLogout()
            withTimeout(10.seconds) { while (p.auth.status.value != TwitchAuthStatus.LoggedOut) delay(10) }
            val pause = helix.patches.single()
            assertEquals("rw-1", pause.query["id"])
            assertEquals(true, pause.body!!["is_paused"]?.jsonPrimitive?.boolean, "paused, so nobody redeems it unheard")
            assertNull(p.settings.settings.value.twitch.account)
        } finally {
            scope.cancel()
        }
    }

    private fun TestScope.costParts(): TwitchSetupParts {
        val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        val helix = FakeRewardsHelix(dispatcher).apply {
            rewards += reward("rw-1")
            manageable += "rw-1"
        }
        val points = ChannelPointsSettings(enabled = true, rewardId = "rw-1", managed = true, title = "Song request", cost = 500)
        val twitch = FakeTwitch(now = { currentTime }, dispatcher = dispatcher)
        return TwitchSetupParts(dir, backgroundScope, twitch, loggedIn = true, account = account, points = points, helix = helix)
    }

    private val TwitchSetupParts.savedCost get() = settings.settings.value.twitch.channelPoints.cost
    private val TwitchSetupParts.sentCosts get() = helix.patches.map { it.body!!["cost"]!!.jsonPrimitive.int }

    @Test
    fun quickCostStepsSendOnlyWhereTheyEnd() = runTest {
        val p = costParts()
        p.vm.onRewardCost(::stepUp)
        p.vm.onRewardCost(::stepUp)
        assertEquals(600, p.vm.pendingRewardCost.value, "shown at once")
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(listOf(600), p.sentCosts)
        assertEquals(600, p.savedCost)
        assertNull(p.vm.pendingRewardCost.value)
    }

    @Test
    fun aCostStepDuringAnEarlierAnswerCountsFromTheNewCost() = runTest {
        val p = costParts()
        val answer = CompletableDeferred<Unit>()
        p.helix.updateHold = answer
        p.vm.onRewardCost(::stepUp)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(listOf(550), p.sentCosts, "sent, and Twitch has not answered yet")

        p.vm.onRewardCost(::stepUp)
        answer.complete(Unit)
        runCurrent()
        assertEquals(600, p.vm.pendingRewardCost.value, "the answer to the earlier step does not take the newer one back")
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(listOf(550, 600), p.sentCosts)
        assertEquals(600, p.savedCost)
        assertNull(p.vm.pendingRewardCost.value)
    }

    @Test
    fun aRefusedEarlierStepSaysNothingAboutTheSameCostClickedAgain() = runTest {
        val p = costParts()
        val answer = CompletableDeferred<Unit>()
        p.helix.updateHold = answer
        p.helix.updateStatus = 403
        p.vm.onRewardCost(::stepUp)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(listOf(550), p.sentCosts, "sent, and Twitch has not answered yet")

        p.vm.onRewardCost(::stepUp)
        p.vm.onRewardCost(::stepDown)
        answer.complete(Unit)
        runCurrent()
        assertEquals(550, p.vm.pendingRewardCost.value, "still to be sent, so the next click counts from it")
        assertNull(p.vm.rewardProblem.value)

        p.helix.updateStatus = 200
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(550, p.savedCost)
        assertNull(p.vm.pendingRewardCost.value)
        assertNull(p.vm.rewardProblem.value)
    }

    @Test
    fun aCostTwitchRefusesGoesBackAndSaysSo() = runTest {
        val p = costParts()
        p.helix.updateStatus = 403
        p.vm.onRewardCost(::stepUp)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(p.vm.pendingRewardCost.value, "the card shows what Twitch has")
        assertEquals(500, p.savedCost)
        assertEquals(RewardProblem.NotAffiliate, p.vm.rewardProblem.value)
    }

    /** "Log in again as DIMENTS", approved by somebody else: another account of the streamer, or a viewer who saw the code. */
    @Test
    fun loggingInAgainRefusesAnotherAccount() = runTest {
        for (status in listOf("the login is dead", "the login is gone")) {
            val p = parts(loggedIn = status == "the login is dead", account = account) {
                userId = "99"
                login = "amod"
            }
            p.auth.markLoginNeeded("Twitch refused the login")
            p.vm.onLogin()
            runCurrent()
            advanceTimeBy(10.seconds)
            runCurrent()

            assertEquals(account, p.settings.settings.value.twitch.account, "$status: the streamer's account stays")
            assertEquals(TwitchLoginState.OtherAccount(login = "amod", expected = "DIMENTS"), p.vm.login.value, status)
            assertTrue(p.auth.status.value != TwitchAuthStatus.LoggedIn, status)
        }
    }

    @Test
    fun loggingInAgainAsTheSameAccountWorks() = runTest {
        val p = parts(loggedIn = true, account = account.copy(displayName = "Old name"))
        p.auth.markLoginNeeded("Twitch refused the login")
        p.vm.onLogin()
        runCurrent()
        advanceTimeBy(10.seconds)
        runCurrent()

        assertEquals(TwitchLoginState.Idle, p.vm.login.value)
        assertEquals(TwitchAuthStatus.LoggedIn, p.auth.status.value)
        assertEquals(account, p.settings.settings.value.twitch.account)
    }

    /** The reverse mistake: the browser is still logged in as the bot, and the streamer's own login is approved there. */
    @Test
    fun theStreamersLoginRefusesTheBotAccount() = runTest {
        val p = parts(botAccount = TwitchAccount("42", "diments", "DIMENTS")) // Twitch answers with user 42: the bot
        p.vm.onLogin()
        runCurrent()
        advanceTimeBy(10.seconds)
        runCurrent()
        assertEquals(TwitchLoginState.BotAccount, p.vm.login.value)
        assertNull(p.settings.settings.value.twitch.account, "the bot is not saved as the streamer")
        assertNull(p.secrets.get(nl.diments.requestify.core.secrets.SecretKeys.TWITCH_REFRESH_TOKEN))
        assertEquals("b0", p.secrets.get(nl.diments.requestify.core.secrets.SecretKeys.TWITCH_BOT_REFRESH_TOKEN), "the bot's own login stays")
    }
}
