package nl.diments.requestify.ui.setup

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectory
import kotlin.io.path.createFile
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import nl.diments.requestify.core.storage.inCallerSaveContext
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.playback.FakeSpotifyPlayer
import nl.diments.requestify.core.playback.PlaybackController
import nl.diments.requestify.core.playback.STEADY_POLLS
import nl.diments.requestify.core.playback.SpotifyHealth
import nl.diments.requestify.core.queue.PersistedPlayback
import nl.diments.requestify.core.queue.QueueStore
import nl.diments.requestify.core.secrets.InMemorySecretStore
import nl.diments.requestify.core.secrets.SecretKeys
import nl.diments.requestify.core.secrets.SecretStore
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.spotify.ArtistRef
import nl.diments.requestify.core.spotify.SpotifyCatalog
import nl.diments.requestify.core.spotify.SpotifyResult
import nl.diments.requestify.core.spotify.auth.LoopbackReceiver
import nl.diments.requestify.core.spotify.auth.SpotifyAuth
import nl.diments.requestify.core.spotify.auth.SpotifyAuthStatus
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.SaveContext

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class SpotifySetupViewModelTest {
    private lateinit var dir: Path

    @BeforeTest fun setUp() { dir = createTempDirectory("requestify-setup") }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private class FakeCatalog(@Volatile var premium: SpotifyResult<Boolean?>) : SpotifyCatalog {
        /** How often Premium was asked for. */
        @Volatile var asked = 0
        override suspend fun searchTracks(query: String, limit: Int) = SpotifyResult.Ok(emptyList<Track>())
        override suspend fun track(id: String) = SpotifyResult.Failed("unused")
        override suspend fun searchArtists(query: String, limit: Int) = SpotifyResult.Ok(emptyList<ArtistRef>())
        override suspend fun artist(id: String) = SpotifyResult.Failed("unused")
        override suspend fun isPremium(): SpotifyResult<Boolean?> {
            asked++
            return premium
        }
    }

    private fun settingsStore() =
        SettingsStore(JsonFileStore(dir.resolve("settings.json"), Settings.serializer()) { Settings() }, inCallerSaveContext())

    /**
     * A real [SpotifyAuth] over a mock token endpoint and a loopback receiver on a free port. [openBrowser] plays
     * the user's part: by default nobody logs in.
     */
    private fun auth(
        settings: SettingsStore,
        openBrowser: (url: String, receiver: LoopbackReceiver) -> Unit = { _, _ -> },
        receiverFactory: (() -> LoopbackReceiver)? = null,
        secrets: SecretStore = InMemorySecretStore(),
    ): SpotifyAuth {
        var receiver: LoopbackReceiver? = null
        return SpotifyAuth(
            http = HttpClient(
                MockEngine {
                    respond(
                        """{"access_token":"a1","token_type":"Bearer","expires_in":3600,"refresh_token":"r1"}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                },
            ),
            secrets = secrets,
            clientId = { settings.settings.value.spotifyClientId },
            clock = { 0L },
            openBrowser = { url -> openBrowser(url, receiver!!) },
            receiverFactory = { (receiverFactory ?: { LoopbackReceiver(0) })().also { receiver = it } },
        )
    }

    /** Answers the authorize page like a browser would after the user allowed access. */
    private fun allowInBrowser(url: String, receiver: LoopbackReceiver) {
        val state = Url(url).parameters["state"]!!
        Thread {
            java.net.http.HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI("http://127.0.0.1:${receiver.boundPort}/callback?code=c1&state=$state")).build(),
                HttpResponse.BodyHandlers.discarding(),
            )
        }.start()
    }

    private fun queueStore() =
        QueueStore(JsonFileStore(dir.resolve("queue.json"), PersistedPlayback.serializer()) { PersistedPlayback() })

    private fun controller(scope: CoroutineScope, player: FakeSpotifyPlayer = FakeSpotifyPlayer { 0L }) =
        PlaybackController(
            player = player,
            store = queueStore(),
            requestsOpen = MutableStateFlow(true),
            paidPriority = { true },
            scope = scope,
            clock = { 0L },
        )

    private fun viewModel(
        settings: SettingsStore,
        auth: SpotifyAuth,
        scope: CoroutineScope,
        premium: SpotifyResult<Boolean?> = SpotifyResult.Ok(true),
        controller: PlaybackController = controller(scope),
        catalog: FakeCatalog = FakeCatalog(premium),
    ): SpotifySetupViewModel = SpotifySetupViewModel(settings, auth, catalog, controller, scope)

    /** The first state that matches [predicate], waited for on real threads (a login cannot follow virtual time). */
    private suspend fun SpotifySetupViewModel.awaitState(predicate: (SpotifySetupState) -> Boolean): SpotifySetupState =
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { state.first(predicate) } }

    /**
     * Logs in for real (the browser step is answered from another thread) and returns the state once it shows the
     * login and Premium has been checked. Runs on real threads: the loopback callback cannot follow the test's virtual
     * time.
     */
    private suspend fun loginAndCheckPremium(premium: SpotifyResult<Boolean?>): SpotifySetupState {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val settings = settingsStore()
            val vm = viewModel(settings, auth(settings, openBrowser = ::allowInBrowser), scope, premium)
            vm.onClientIdChange(VALID_ID)
            vm.onLogin()
            return vm.awaitState { it.premium != null && it.auth == SpotifyAuthStatus.LoggedIn }
        } finally {
            scope.cancel()
        }
    }

    /** A valid Client ID is set; nobody answers in the browser, so a login runs until it times out. */
    private fun TestScope.nobodyLogsIn(onBrowser: (String) -> Unit = {}): SpotifySetupViewModel {
        val settings = settingsStore()
        val vm = viewModel(settings, auth(settings, openBrowser = { url, _ -> onBrowser(url) }), backgroundScope)
        vm.onClientIdChange(VALID_ID)
        return vm
    }

    @Test
    fun validClientId() {
        assertTrue(isValidSpotifyClientId(VALID_ID))
        assertTrue(isValidSpotifyClientId("0123456789ABCDEFabcdef0123456789"))
        assertFalse(isValidSpotifyClientId(VALID_ID.dropLast(1)))
        assertFalse(isValidSpotifyClientId(VALID_ID + "a"))
        assertFalse(isValidSpotifyClientId(VALID_ID.dropLast(1) + "g"))
        assertTrue(isValidSpotifyClientId("  $VALID_ID \t"))
    }

    @Test
    fun invalidClientIdIsNotSaved() = runTest {
        val settings = settingsStore()
        val vm = viewModel(settings, auth(settings), backgroundScope)
        vm.onClientIdChange("not-a-client-id")
        runCurrent()
        assertNull(settings.settings.value.spotifyClientId)
        assertEquals("not-a-client-id", vm.state.value.clientId)
        assertFalse(vm.state.value.clientIdValid)
    }

    @Test
    fun validClientIdIsSaved() = runTest {
        val settings = settingsStore()
        val vm = viewModel(settings, auth(settings), backgroundScope)
        vm.onClientIdChange("  $VALID_ID ")
        runCurrent()
        assertEquals(VALID_ID, settings.settings.value.spotifyClientId)
        assertEquals(VALID_ID, settingsStore().settings.value.spotifyClientId, "saved to disk")
        assertTrue(vm.state.value.clientIdValid)
    }

    /** Settings that cannot be read until [release] puts a file with a saved Client ID there. */
    private class HeldSettings(dir: Path, scope: TestScope) {
        private val file = dir.resolve("settings.json").createDirectory()
        private val store = JsonFileStore(file, Settings.serializer(), retryDelaysMs = emptyList()) { Settings() }
        val settings = SettingsStore(
            store,
            SaveContext(scope.backgroundScope, { scope.testScheduler.currentTime }, StandardTestDispatcher(scope.testScheduler)),
        )

        fun release() {
            file.deleteExisting()
            store.write(Settings(spotifyClientId = VALID_ID))
        }
    }

    @Test
    fun aClientIdThatCouldNotBeReadAtStartComesBack() = runTest {
        val held = HeldSettings(dir, this)
        val vm = viewModel(held.settings, auth(held.settings), backgroundScope)
        runCurrent()
        assertEquals("", vm.state.value.clientId)

        held.release()
        advanceTimeBy(6.seconds) // read again in the background
        runCurrent()
        assertEquals(VALID_ID, vm.state.value.clientId)
        assertTrue(vm.state.value.clientIdValid, "so the login button works")
    }

    @Test
    fun aClientIdTypedMeanwhileIsNotReplaced() = runTest {
        val held = HeldSettings(dir, this)
        val vm = viewModel(held.settings, auth(held.settings), backgroundScope)
        runCurrent()
        val typed = VALID_ID.reversed()
        vm.onClientIdChange(typed) // cannot be saved yet

        held.release()
        advanceTimeBy(6.seconds)
        runCurrent()
        assertEquals(typed, vm.state.value.clientId)
    }

    @Test
    fun freeAccountShowsNotPremium() = runTest {
        val state = loginAndCheckPremium(SpotifyResult.Ok(false))
        assertEquals(SpotifyAuthStatus.LoggedIn, state.auth)
        assertEquals(PremiumCheck.NotPremium, state.premium)
    }

    @Test
    fun missingProductIsUnknown() = runTest {
        assertEquals(PremiumCheck.Unknown, loginAndCheckPremium(SpotifyResult.Ok(null)).premium)
    }

    @Test
    fun premiumAccountShowsPremium() = runTest {
        assertEquals(PremiumCheck.Premium, loginAndCheckPremium(SpotifyResult.Ok(true)).premium)
    }

    @Test
    fun loginTimeoutShowsError() = runTest {
        val vm = nobodyLogsIn()
        vm.onLogin()
        runCurrent()
        assertTrue(vm.state.value.loggingIn)
        assertNull(vm.state.value.loginError)

        advanceTimeBy(5.minutes + 1.seconds)
        runCurrent()
        assertNotNull(vm.state.value.loginError)
        assertEquals(LoginError.TimedOut, vm.state.value.loginError)
        assertFalse(vm.state.value.loggingIn)
        assertEquals(SpotifyAuthStatus.LoggedOut, vm.state.value.auth)
    }

    @Test
    fun cancellingALoginEndsItAndFreesThePort() = runTest {
        var made: LoopbackReceiver? = null
        val settings = settingsStore()
        val vm = viewModel(settings, auth(settings, receiverFactory = { LoopbackReceiver(0).also { made = it } }), backgroundScope)
        vm.onClientIdChange(VALID_ID)
        vm.onLogin()
        runCurrent()
        assertTrue(vm.state.value.loggingIn)
        val port = checkNotNull(made).boundPort

        vm.onCancelLogin()
        runCurrent()
        assertFalse(vm.state.value.loggingIn)
        assertNull(vm.state.value.loginError, "cancelling is not an error")
        ServerSocket(port, 0, InetAddress.getByName("127.0.0.1")).close() // the redirect port is free again

        vm.onLogin()
        runCurrent()
        assertTrue(vm.state.value.loggingIn, "a new login can start right away")
    }

    @Test
    fun portInUseHasItsOwnError() = runTest {
        val settings = settingsStore()
        val vm = viewModel(settings, auth(settings, receiverFactory = { throw BindException("in use") }), backgroundScope)
        vm.onClientIdChange(VALID_ID)
        vm.onLogin()
        runCurrent()
        assertEquals(LoginError.PortInUse, vm.state.value.loginError)
        assertFalse(vm.state.value.loggingIn)
    }

    @Test
    fun loginWhoseReceiverCannotLoadEndsWithAnError() = runTest {
        val settings = settingsStore()
        val noHttpServer = auth(settings, receiverFactory = { throw NoClassDefFoundError("com/sun/net/httpserver/HttpServer") })
        val vm = viewModel(settings, noHttpServer, backgroundScope)
        vm.onClientIdChange(VALID_ID)
        vm.onLogin()
        runCurrent()
        assertEquals(LoginError.Failed, vm.state.value.loginError)
        assertFalse(vm.state.value.loggingIn, "the spinner ends")
    }

    @Test
    fun loginUrlIsShownWhileTheBrowserCouldNotOpen() = runTest {
        lateinit var vm: SpotifySetupViewModel
        vm = nobodyLogsIn(onBrowser = { url -> vm.showLoginUrl(url) })
        vm.onLogin()
        runCurrent()
        val shown = vm.state.value.pendingLoginUrl
        assertTrue(shown != null && shown.startsWith("https://accounts.spotify.com/authorize?"), "shown: $shown")

        advanceTimeBy(5.minutes + 1.seconds)
        runCurrent()
        assertNull(vm.state.value.pendingLoginUrl, "gone once the login ended")
    }

    @Test
    fun aClientIdThatCannotBeSavedYetIsAppliedAndLoginWorks() = runTest {
        // A file where the settings folder should be: every write fails, like a file held by another program.
        val blocker = dir.resolve("blocker").createFile()
        val settings = SettingsStore(JsonFileStore(blocker.resolve("settings.json"), Settings.serializer()) { Settings() }, inCallerSaveContext())
        val vm = viewModel(settings, auth(settings), backgroundScope)
        vm.onClientIdChange(VALID_ID)
        runCurrent()
        assertEquals(VALID_ID, settings.settings.value.spotifyClientId, "applied at once, saving retried")
        assertNull(vm.state.value.saveFailure)

        vm.onLogin()
        runCurrent()
        assertTrue(vm.state.value.loggingIn)
    }

    @Test
    fun logoutThatCannotBeSavedStaysLoggedIn() = runTest {
        val stored = InMemorySecretStore().apply { put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "r1") }
        val secrets = object : SecretStore by stored {
            override fun remove(key: String) {
                throw IOException("secrets file in use")
            }
        }
        val settings = settingsStore()
        val vm = viewModel(settings, auth(settings, secrets = secrets), backgroundScope)
        runCurrent()
        assertEquals(SpotifyAuthStatus.LoggedIn, vm.state.value.auth)

        vm.onLogout()
        runCurrent()
        assertEquals(SpotifyAuthStatus.LoggedIn, vm.state.value.auth)
        assertEquals(SaveFailure.Logout, vm.state.value.saveFailure)
        assertEquals("r1", stored.get(SecretKeys.SPOTIFY_REFRESH_TOKEN))
    }

    @Test
    fun extraPermissionNoteAndReloginClearsIt() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // A login from before the new permission: Spotify won't say which song played last.
            val player = FakeSpotifyPlayer { 0L }.apply { recentResult = SpotifyResult.MissingPermission }
            val controller = controller(scope, player)
            val settings = settingsStore().apply { tryUpdate { it.copy(spotifyClientId = VALID_ID) } }
            val secrets = InMemorySecretStore().apply { put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "old") }
            val auth = auth(settings, openBrowser = ::allowInBrowser, secrets = secrets)
            val vm = viewModel(settings, auth, scope, controller = controller)
            controller.start()
            val before = vm.awaitState { it.needsExtraPermission }
            controller.stop() // no more polls: from here only a login can change it
            assertEquals(SpotifyAuthStatus.LoggedIn, before.auth)

            vm.onLogin() // again, without logging out first
            val after = vm.awaitState { !it.loggingIn && !it.needsExtraPermission }
            assertEquals(SpotifyAuthStatus.LoggedIn, after.auth)
            assertNull(after.loginError)
            assertEquals("r1", secrets.get(SecretKeys.SPOTIFY_REFRESH_TOKEN), "the new login replaced the old one")
            assertFalse(controller.needsExtraPermission.value)
        } finally {
            scope.cancel()
        }
    }

    /** Logged in with a saved login, in virtual time. */
    private fun TestScope.loggedIn(catalog: FakeCatalog, controller: PlaybackController = controller(backgroundScope)): SpotifySetupViewModel {
        val settings = settingsStore().apply { tryUpdate { it.copy(spotifyClientId = VALID_ID) } }
        val secrets = InMemorySecretStore().apply { put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "r0") }
        return viewModel(settings, auth(settings, secrets = secrets), backgroundScope, controller = controller, catalog = catalog)
            .also { runCurrent() }
    }

    @Test
    fun aPremiumCheckThatFailedIsDoneAgain() = runTest {
        val catalog = FakeCatalog(SpotifyResult.Failed("offline")) // e.g. started with Windows, before the network is up
        val vm = loggedIn(catalog)
        assertEquals(PremiumCheck.Unknown, vm.state.value.premium)

        catalog.premium = SpotifyResult.Ok(true)
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(PremiumCheck.Premium, vm.state.value.premium)

        advanceTimeBy(24.hours)
        runCurrent()
        assertEquals(2, catalog.asked, "an answer is not asked for again")
    }

    @Test
    fun aPremiumCheckThatKeepsFailingAsksEverLess() = runTest {
        val catalog = FakeCatalog(SpotifyResult.Failed("HTTP 403"))
        loggedIn(catalog)
        advanceTimeBy(24.hours)
        runCurrent()
        assertTrue(catalog.asked in 10..35, "asked ${catalog.asked} times in a day")
    }

    /** Spotify may leave `product` out of `GET /me`: then only a command that works or is refused tells. */
    @Test
    fun aPlayerCommandTellsWhetherThereIsPremium() = runTest {
        val player = FakeSpotifyPlayer { testScheduler.currentTime }
        val playing = Track("a", "spotify:track:a", "A", listOf("X"), 200_000, false, null)
        val asked = playing.copy(id = "b", uri = "spotify:track:b", name = "B")
        val controller = PlaybackController(
            player, queueStore(), MutableStateFlow(true), { true }, backgroundScope, clock = { testScheduler.currentTime },
            config = STEADY_POLLS, ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        player.plays(playing, progressMs = 60_000)
        controller.start()
        val catalog = FakeCatalog(SpotifyResult.Ok(null))
        val vm = loggedIn(catalog, controller)
        assertEquals(PremiumCheck.Unknown, vm.state.value.premium)

        player.skipResult = SpotifyResult.PremiumRequired
        backgroundScope.launch { controller.skip() }
        runCurrent()
        assertEquals(PremiumCheck.NotPremium, vm.state.value.premium)
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(SpotifyHealth.Ok, vm.state.value.health, "the next poll works without Premium")
        assertEquals(PremiumCheck.NotPremium, vm.state.value.premium, "and does not make it Premium")

        // Upgraded: the next request goes to Spotify.
        controller.enqueue(Request("r1", asked, Requester("Viewer"), RequestSource.CHAT, null, createdAtEpochMs = 1L))
        player.plays(playing, progressMs = 190_000)
        advanceTimeBy(10.seconds)
        runCurrent()
        assertEquals(1, player.callsTo("addToQueue").size)
        assertEquals(PremiumCheck.Premium, vm.state.value.premium)
        assertEquals(1, catalog.asked, "an answer without product is not asked for again")
    }

    /** Premium ran out while Requestify was closed: the request Spotify took back then says nothing about now. */
    @Test
    fun aRequestHandedOverInAnEarlierRunIsNoSignOfPremium() = runTest {
        val player = FakeSpotifyPlayer { testScheduler.currentTime }
        val playing = Track("a", "spotify:track:a", "A", listOf("X"), 200_000, false, null)
        val sent = Request("r1", playing.copy(id = "b", uri = "spotify:track:b"), Requester("Viewer"), RequestSource.CHAT, null, createdAtEpochMs = 1L)
        queueStore().save(PersistedPlayback(handedOver = sent))
        val controller = PlaybackController(
            player, queueStore(), MutableStateFlow(true), { true }, backgroundScope, clock = { testScheduler.currentTime },
            config = STEADY_POLLS, ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        player.plays(playing, progressMs = 60_000)
        player.userQueueResult = SpotifyResult.Ok(listOf("b"))
        val vm = loggedIn(FakeCatalog(SpotifyResult.Ok(false)), controller)
        controller.start()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(sent, controller.handedOver.value, "still in Spotify's queue")
        assertEquals(PremiumCheck.NotPremium, vm.state.value.premium)
    }

    @Test
    fun loggingInAgainChecksPremiumAgain() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val settings = settingsStore().apply { tryUpdate { it.copy(spotifyClientId = VALID_ID) } }
            val secrets = InMemorySecretStore().apply { put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "old") }
            val catalog = FakeCatalog(SpotifyResult.Ok(false))
            val vm = viewModel(settings, auth(settings, openBrowser = ::allowInBrowser, secrets = secrets), scope, catalog = catalog)
            vm.awaitState { it.premium == PremiumCheck.NotPremium }

            catalog.premium = SpotifyResult.Ok(true) // upgraded meanwhile
            vm.onLogin()
            vm.awaitState { it.premium == PremiumCheck.Premium }
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val VALID_ID = "0123456789abcdef0123456789abcdef"
    }
}
