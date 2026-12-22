package nl.diments.requestify

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.diments.requestify.core.blacklist.Blacklist
import nl.diments.requestify.core.blacklist.BlockedTrack
import nl.diments.requestify.core.donations.DonationCursor
import nl.diments.requestify.core.donations.DonationCursors
import nl.diments.requestify.core.donations.DonationStatus
import nl.diments.requestify.core.donations.streamelements.AstroConnector
import nl.diments.requestify.core.donations.streamelements.AstroSocket
import nl.diments.requestify.core.health.ConnectionProblem
import nl.diments.requestify.core.health.TwitchHealth
import nl.diments.requestify.core.intake.IncomingRequest
import nl.diments.requestify.core.intake.RejectedEntry
import nl.diments.requestify.core.log.LogConnectionState
import nl.diments.requestify.core.log.LogKind
import nl.diments.requestify.core.log.LogRecord
import nl.diments.requestify.core.log.LogService
import nl.diments.requestify.core.log.LogStep
import nl.diments.requestify.core.log.LogStore
import nl.diments.requestify.core.log.LogStreamChange
import nl.diments.requestify.core.model.ChannelPointsRef
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.overlay.OverlayStatus
import nl.diments.requestify.core.playback.SpotifyHealth
import nl.diments.requestify.core.queue.PersistedPlayback
import nl.diments.requestify.core.queue.RequestQueue
import nl.diments.requestify.core.secrets.DpapiSecretStore
import nl.diments.requestify.core.secrets.InMemorySecretStore
import nl.diments.requestify.core.secrets.SecretKeys
import nl.diments.requestify.core.secrets.SecretStore
import nl.diments.requestify.core.settings.ChannelPointsSettings
import nl.diments.requestify.core.settings.DarkMode
import nl.diments.requestify.core.settings.DonationSettings
import nl.diments.requestify.core.settings.DonationSourceKind
import nl.diments.requestify.core.settings.OverlaySettings
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.TwitchAccount
import nl.diments.requestify.core.settings.TwitchSettings
import nl.diments.requestify.core.settings.setForTest
import nl.diments.requestify.core.storage.AppPaths
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.SaveContext
import nl.diments.requestify.core.storage.deleteTestDir
import nl.diments.requestify.core.stream.StreamState
import nl.diments.requestify.core.twitch.RedemptionStatus
import nl.diments.requestify.core.twitch.chat.awaitUntil
import nl.diments.requestify.core.twitch.eventsub.EventSubConnector
import nl.diments.requestify.core.twitch.eventsub.EventSubSocket
import nl.diments.requestify.core.twitch.eventsub.EventSubState
import nl.diments.requestify.core.twitch.points.OutboxEntry
import nl.diments.requestify.ui.Destination
import nl.diments.requestify.ui.startDestination

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class AppGraphTest {
    private lateinit var dir: Path

    @BeforeTest fun setUp() { dir = createTempDirectory("requestify-graph") }
    @AfterTest fun tearDown() { dir.deleteTestDir() } // a graph for an existing user saves settings in the background at start

    @Test
    fun buildsWithTempDir() = runTest {
        val requests = mutableListOf<String>()
        val engine = MockEngine { request ->
            requests += request.url.toString()
            respondError(HttpStatusCode.ServiceUnavailable)
        }
        val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), engine, backgroundScope)
        advanceTimeBy(10.seconds)
        runCurrent()

        assertEquals(emptyList(), graph.home.state.value.queue)
        assertTrue(requests.isEmpty(), "building the graph must not poll Spotify: $requests")
        assertEquals(EventSubState.Stopped, graph.eventSub.state.value, "building the graph must not connect to Twitch")
    }

    @Test
    fun requestsAreOpenWithoutTwitch() = runTest {
        val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), unreachable(), backgroundScope)
        runCurrent()
        assertTrue(graph.gate.open.value)
        assertFalse(graph.gate.status.value.twitch)
    }

    @Test
    fun twitchLoggedOutKeepsRequestsOpenWithoutTwitch() = runTest {
        val requests = mutableListOf<String>()
        val engine = MockEngine { request ->
            requests += request.url.toString()
            respondError(HttpStatusCode.ServiceUnavailable)
        }
        val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), engine, backgroundScope)
        graph.start()
        runCurrent()
        assertTrue(graph.gate.open.value, "without a Twitch account the plain switch decides, default open")
        assertFalse(graph.gate.status.value.twitch)
        assertEquals(EventSubState.Stopped, graph.eventSub.state.value, "logged out: no EventSub connection")
        assertFalse(requests.any { "twitch" in it }, "logged out: nothing is asked of Twitch: $requests")
        assertEquals(TwitchHealth(), graph.twitchSession.health.value)
        graph.stop()
    }

    @Test
    fun aTwitchAccountKeepsRequestsOnTheStreamEvenWhenTheLoginIsDead() = runTest {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
            .write(Settings(twitch = TwitchSettings(account = TwitchAccount("42", "diments", "DIMENTS", "affiliate"))))
        // No saved login (it was lost), yet the account is still set up: requests must not fall back to the plain switch.
        val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), unreachable(), backgroundScope)
        runCurrent()
        assertTrue(graph.gate.status.value.twitch)
        assertFalse(graph.gate.open.value, "a Twitch streamer's requests follow the stream, which is not live")
    }

    /** The overlay's page is there only while it is switched on, and goes with the app. */
    @Test
    fun theOverlayFollowsItsSettingAndStopsWithTheApp() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), unreachable(), scope)
            val status = graph.overlaySetup.status
            graph.start()
            assertEquals(OverlayStatus.Off, status.value, "off until the streamer wants it")
            assertTrue(graph.overlaySetup.change { it.copy(enabled = true) })
            // Port taken, when a Requestify runs on this PC: it was tried all the same.
            await("the page is there") { status.value != OverlayStatus.Off }
            graph.stop()
            await("the page is gone") { status.value == OverlayStatus.Off }
        } finally {
            scope.cancel()
        }
    }

    /** The last round lets nothing new in, but the queue goes on: to Spotify, and as "next" on the overlay. */
    @Test
    fun theLastRoundPlaysTheQueueAndKeepsItOnTheOverlay() = runBlocking {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
            .write(Settings(spotifyClientId = "0123456789abcdef0123456789abcdef", overlay = OverlaySettings(enabled = true, showNext = true)))
        JsonFileStore(AppPaths(dir).streamFile, StreamState.serializer()) { StreamState() }
            .write(StreamState(openWithoutTwitch = false, lastRoundWithoutTwitch = true))
        fun request(id: String, track: String) = Request(
            id, Track(track, "spotify:track:$track", "Song $id", listOf("Artist"), 200_000, false, null), Requester("Viewer"), RequestSource.CHAT, null, 0,
        )
        JsonFileStore(AppPaths(dir).queueFile, PersistedPlayback.serializer()) { PersistedPlayback() }
            .write(PersistedPlayback(queue = RequestQueue(listOf(request("first", TRACK_A), request("second", TRACK_B)))))
        val services = Services().apply { playingAtMs = 197_000 }

        withGraph(services, loggedIn()) { graph ->
            assertFalse(graph.gate.open.value)
            await("the first request handed to Spotify") { services.handedOver.toList() == listOf("spotify:track:$TRACK_A") }
            await("the overlay's page") { graph.overlaySetup.status.value is OverlayStatus.Running }
            val port = (graph.overlaySetup.status.value as OverlayStatus.Running).port
            val shown = withContext(Dispatchers.IO) { overlayState(port) { "Song first" in it } }
            assertTrue("Song second" in shown, "the rest of the queue is next too: $shown")
        }
    }

    /** The first state the overlay's page on [port] gets for which [wanted] holds. */
    private fun overlayState(port: Int, wanted: (String) -> Boolean): String =
        Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().apply {
                write("GET /overlay/events HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
                flush()
            }
            val giveUpAt = System.nanoTime() + 10.seconds.inWholeNanoseconds // the server's keep-alives come for ever
            socket.getInputStream().bufferedReader().lineSequence().takeWhile { System.nanoTime() < giveUpAt }
                .firstOrNull { it.startsWith("data: {") && wanted(it) } ?: fail("the overlay never showed it")
        }

    @Test
    fun firstRunStartsOnConnections() = runTest {
        val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), unreachable(), backgroundScope)
        assertEquals(Destination.Connections, startDestination(graph.settings.settings.value, graph.auth.status.value))
    }

    @Test
    fun startsOnHomeOnceSpotifyIsSetUp() = runTest {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
            .write(Settings(spotifyClientId = "0123456789abcdef0123456789abcdef"))
        val secrets = InMemorySecretStore().apply { put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "r1") }
        val graph = AppGraph(AppPaths(dir), secrets, unreachable(), backgroundScope)
        assertEquals(Destination.Home, startDestination(graph.settings.settings.value, graph.auth.status.value))
    }

    @Test
    fun offlineTokenRefreshIsUnreachableNotLoginNeeded() = runBlocking {
        val health = firstHealth(loggedIn()) { throw IOException("offline") }
        assertEquals(SpotifyHealth.Unreachable("token unavailable: offline"), health, "and says why")
    }

    @Test
    fun deletedSpotifyAppNeedsLogin() = runBlocking {
        val health = firstHealth(loggedIn()) {
            respond("""{"error":"invalid_client"}""", HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        assertEquals(SpotifyHealth.LoginNeeded, health)
    }

    @Test
    fun freshInstallIsNotConnectedRatherThanLoginNeeded() = runBlocking {
        val health = firstHealth(InMemorySecretStore()) { error("no login, so no token request") }
        assertEquals(SpotifyHealth.LoggedOut, health)
    }

    private fun loggedIn() = InMemorySecretStore().apply { put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "r1") }

    /**
     * Starts a graph with a saved Client ID on real threads (Spotify's token endpoint answers with [tokenEndpoint],
     * the Web API is down) and returns Spotify's health after the first poll.
     */
    private suspend fun firstHealth(
        secrets: SecretStore,
        tokenEndpoint: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): SpotifyHealth {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
            .write(Settings(spotifyClientId = "0123456789abcdef0123456789abcdef"))
        val engine = MockEngine { request ->
            if (request.url.host == "accounts.spotify.com") tokenEndpoint(request) else respondError(HttpStatusCode.ServiceUnavailable)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), secrets, engine, scope)
            graph.start()
            return withTimeout(10.seconds) {
                graph.home.state.map { it.health }.first { it != SpotifyHealth.NothingPlaying }
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    /** The reward calls Twitch got, as "METHOD ?query body". */
    private fun twitchEngine(calls: MutableList<String>) = MockEngine { request ->
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        when {
            request.url.encodedPath == "/oauth2/token" ->
                respond("""{"access_token":"a1","expires_in":14000,"refresh_token":"r2","scope":[],"token_type":"bearer"}""", HttpStatusCode.OK, json)
            request.url.encodedPath.endsWith("/channel_points/custom_rewards") -> {
                calls += "${request.method.value} ${request.url.encodedQuery} ${(request.body as? TextContent)?.text.orEmpty()}"
                respond(
                    """{"data":[{"id":"rw-1","title":"Song request","cost":500,"prompt":"x","is_enabled":true,"is_paused":true}]}""",
                    HttpStatusCode.OK,
                    json,
                )
            }
            else -> respondError(HttpStatusCode.ServiceUnavailable)
        }
    }

    private suspend fun exitCalls(points: ChannelPointsSettings): List<String> {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }.write(
            Settings(twitch = TwitchSettings(account = TwitchAccount("42", "diments", "DIMENTS", "affiliate"), channelPoints = points)),
        )
        val calls = CopyOnWriteArrayList<String>()
        val secrets = InMemorySecretStore().apply { put(SecretKeys.TWITCH_REFRESH_TOKEN, "r1") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), secrets, twitchEngine(calls), scope)
            withTimeout(10.seconds) { graph.stopGracefully() }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
        return calls.toList()
    }

    @Test
    fun gracefulExitPausesOwnReward() = runBlocking {
        val calls = exitCalls(ChannelPointsSettings(enabled = true, rewardId = "rw-1", managed = true))
        val pause = calls.single()
        assertTrue(pause.startsWith("PATCH ") && "id=rw-1" in pause, pause)
        assertTrue(""""is_paused":true""" in pause, pause)
    }

    @Test
    fun logNowWritesTheRowWithoutTheLog() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), unreachable(), scope) // never started: no Logbook
            graph.logNow(nl.diments.requestify.core.update.UpdateEvent.InstallFailed(nl.diments.requestify.core.update.AppVersion(0, 2, 1), 1603))
            val rows = nl.diments.requestify.core.log.LogStore(AppPaths(dir).logDir, scope, clock = System::currentTimeMillis).readAll()
            val failed = rows.filterIsInstance<nl.diments.requestify.core.log.LogRecord.UpdateFailed>().single()
            assertEquals("0.2.1", failed.version)
            assertEquals(1603, failed.exitCode)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    /** Requestify was closed when the stream started: the saved stream state is old, Twitch knows better (focus 5). */
    @Test
    fun aStartDoesNotInstallWhileTwitchSaysLive() = runBlocking {
        val services = Services()
        val secrets = loggedInToBoth()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), secrets, services.engine, scope, services.connector)
            services.streamLive = true
            assertFalse(graph.mayInstallAtStartNow(), "live: the update waits")
            services.streamLive = false
            assertTrue(graph.mayInstallAtStartNow(), "offline: it may install")
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aStartWithoutTwitchMayInstallAndTwitchWithoutAnAnswerWaits() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            assertTrue(AppGraph(AppPaths(dir), InMemorySecretStore(), unreachable(), scope).mayInstallAtStartNow(), "no Twitch account: no stream to protect")
            val secrets = loggedInToBoth()
            assertFalse(AppGraph(AppPaths(dir), secrets, unreachable(), scope).mayInstallAtStartNow(timeoutMs = 2_000), "no answer: better wait")
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun theExitSavesATwitchLoginThatIsBeingRefreshed() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val twitch = MockEngine { request ->
            if (request.url.encodedPath != "/oauth2/token") return@MockEngine respondError(HttpStatusCode.ServiceUnavailable)
            asked.complete(Unit)
            answer.await()
            respond(
                """{"access_token":"a1","expires_in":14000,"refresh_token":"r2","scope":[],"token_type":"bearer"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val secrets = loggedInToBoth()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), secrets, twitch, scope)
            assertFalse(graph.mayInstallAtStartNow(timeoutMs = 1_000), "Twitch is slow: whoever asked gave up")
            assertTrue(asked.isCompleted)
            scope.launch { delay(200); answer.complete(Unit) }
            assertTrue(graph.flushAll(5_000))
            assertEquals("r2", secrets.get(SecretKeys.TWITCH_REFRESH_TOKEN), "the only token Twitch still takes")
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    /** The secrets.json of a user logged in to both; saving it fails while another program holds it ([saveWhileHeld]). */
    private inner class HeldSecrets(scope: CoroutineScope) {
        private val file = AppPaths(dir).secretsFile
        private val context = SaveContext(scope, System::currentTimeMillis)
        private val failures = AtomicInteger()
        @Volatile private var held = false

        val store = DpapiSecretStore(file, context, protect = ::protect, unprotect = { it }).apply {
            val logins = loggedInToBoth()
            for (key in listOf(SecretKeys.SPOTIFY_REFRESH_TOKEN, SecretKeys.TWITCH_REFRESH_TOKEN)) put(key, logins.get(key)!!)
        }

        private fun protect(plain: ByteArray): ByteArray {
            if (!held) return plain
            failures.incrementAndGet()
            throw IOException("held")
        }

        /** Changes the Spotify token to [token] while the file is held, and lets it go after [tries] tries to save it. */
        suspend fun saveWhileHeld(token: String, tries: Int) {
            store.awaitSaved()
            held = true
            store.put(SecretKeys.SPOTIFY_REFRESH_TOKEN, token)
            await("$tries failed saves") { failures.get() == tries }
            held = false
        }

        /** The Spotify token the next start finds. */
        fun saved(): String? = DpapiSecretStore(file, context, protect = { it }, unprotect = { it }).get(SecretKeys.SPOTIFY_REFRESH_TOKEN)
    }

    @Test
    fun theExitTriesASecretThatCouldNotBeSavedAgainAtOnce() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val secrets = HeldSecrets(scope)
            val graph = AppGraph(AppPaths(dir), secrets.store, unreachable(), scope)
            secrets.saveWhileHeld("s2", tries = 2) // by itself the next try is 2 s away
            assertTrue(graph.flushAll(1_500))
            assertEquals("s2", secrets.saved())
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun aTwitchThatDoesNotAnswerDoesNotHoldUpASecretAtTheExit() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val hang = MockEngine { asked.complete(Unit); delay(60_000); respondError(HttpStatusCode.ServiceUnavailable) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val secrets = HeldSecrets(scope)
            val graph = AppGraph(AppPaths(dir), secrets.store, hang, scope)
            graph.mayInstallAtStartNow(timeoutMs = 500)
            assertTrue(asked.isCompleted, "the Twitch login is being refreshed")
            secrets.saveWhileHeld("s2", tries = 1) // by itself the next try is 1 s away
            graph.flushAll(700)
            assertEquals("s2", secrets.saved())
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun gracefulExitLeavesOtherRewardsAlone() = runBlocking {
        assertEquals(emptyList(), exitCalls(ChannelPointsSettings(enabled = true, rewardId = "rw-1", managed = false)), "not ours")
    }

    @Test
    fun gracefulExitGivesUpAfterThreeSeconds() = runBlocking {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }.write(
            Settings(
                twitch = TwitchSettings(
                    account = TwitchAccount("42", "diments", "DIMENTS", "affiliate"),
                    channelPoints = ChannelPointsSettings(enabled = true, rewardId = "rw-1", managed = true),
                ),
            ),
        )
        val secrets = InMemorySecretStore().apply { put(SecretKeys.TWITCH_REFRESH_TOKEN, "r1") }
        val hang = MockEngine { delay(60_000); respondError(HttpStatusCode.ServiceUnavailable) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), secrets, hang, scope)
            val started = System.nanoTime()
            graph.stopGracefully()
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(tookMs in 2_500..6_000, "the exit waited $tookMs ms")
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun quitFlushesAChangeMadeJustBefore() = runBlocking {
        val blocker = dir.resolve("settings.json.tmp").also { it.toFile().mkdirs() } // the first save fails
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), unreachable(), scope)
            graph.settings.tryUpdate { it.copy(darkMode = DarkMode.Dark) }
            Thread { Thread.sleep(300); blocker.toFile().deleteRecursively() }.start() // the disk works again
            withTimeout(10.seconds) { graph.stopGracefully() }
            val saved = JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }.read()
            assertEquals(DarkMode.Dark, saved.darkMode, "the quit waited for the save that works")
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun quitGivesUpOnAFailingDiskWithinTheBudget() = runBlocking {
        dir.resolve("settings.json.tmp").toFile().mkdirs() // settings.json can never be saved
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), unreachable(), scope)
            graph.settings.tryUpdate { it.copy(darkMode = DarkMode.Dark) }
            val started = System.nanoTime()
            withTimeout(10.seconds) { graph.stopGracefully() }
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(tookMs in 2_500..6_000, "the quit waited $tookMs ms for the failing save, then gave up")
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    /** How the app ends: only a fatal error blocks the UI thread until the graph has stopped. */
    private enum class Exit { Quit, Update, FatalError }

    /** Runs [block] with a started graph whose app scope is one thread, like the app's UI thread, and stops it there as [exit] does. */
    private fun endOnTheUiThread(
        services: Services,
        secrets: SecretStore,
        exit: Exit,
        block: suspend CoroutineScope.(AppGraph) -> Unit,
    ) = runBlocking {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + ui)
        try {
            val graph = withContext(ui) {
                AppGraph(AppPaths(dir), secrets, services.engine, scope, services.connector, services.astro).also { it.start() }
            }
            block(graph)
            withContext(ui) {
                when (exit) {
                    Exit.Quit -> quitApp(hideTray = {}, hideWindow = {}, stopGracefully = graph::stopGracefully, markOrderlyEnd = {}, exit = {})
                    Exit.Update -> graph.stopGracefully()
                    Exit.FatalError -> stopForFatal(
                        markQuitting = {},
                        hideWindow = {},
                        hideTray = {},
                        stop = { runBlocking { withTimeoutOrNull(5.seconds) { graph.stopGracefully() } } },
                        endForAStart = {},
                    )
                }
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            ui.close()
        }
    }

    /** The tray's menu calls on the UI thread, which must not wait for Spotify (nor Spotify for it). */
    @Test
    fun skippingFromTheTrayNeedsNoUiThread() = runBlocking {
        val services = Services().apply { playingAtMs = 10_000 }
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }.write(Settings(spotifyClientId = "0123456789abcdef0123456789abcdef"))
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + ui)
        val release = CountDownLatch(1)
        try {
            val graph = withContext(ui) { AppGraph(AppPaths(dir), loggedIn(), services.engine, scope) }
            // The Premium check at start gets the first token on the UI thread, and nothing else gets one meanwhile.
            await("the Premium check") { "api.spotify.com/v1/me" in services.calls }
            scope.launch {
                graph.skip()
                graph.togglePause()
                release.await() // the UI thread is busy with something else
            }
            await("the skip") { "api.spotify.com/v1/me/player/next" in services.calls }
            await("play") { "api.spotify.com/v1/me/player/play" in services.calls }
        } finally {
            release.countDown()
            scope.coroutineContext.job.cancelAndJoin()
            ui.close()
        }
    }

    /** What the Log's files hold. */
    private suspend fun savedLog(): List<LogRecord> = coroutineScope {
        LogStore(AppPaths(dir).logDir, this, clock = System::currentTimeMillis).readAll()
    }

    /** Spotify logged in, StreamElements chosen with a token, tips of 1.00 EUR and more, no Twitch. */
    private fun streamElementsWithoutTwitch(): SecretStore {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }.write(
            Settings(
                spotifyClientId = "0123456789abcdef0123456789abcdef",
                donations = DonationSettings(
                    source = DonationSourceKind.StreamElements,
                    streamElementsMinimumCents = 100,
                    streamElementsCurrency = "EUR",
                ),
            ),
        )
        return InMemorySecretStore().apply {
            put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "s1")
            put(SecretKeys.STREAMELEMENTS_JWT, "h.${Base64.getUrlEncoder().encodeToString("""{"channel":"c1"}""".toByteArray())}.s")
        }
    }

    /** The streamer changed it at StreamElements while the app was off: a minimum in the old one would refuse every tip. */
    @Test
    fun theCurrencyOfStreamElementsIsReadAtEveryConnection() = runBlocking {
        val services = Services().apply { tipCurrency = "USD" }
        withGraph(services, streamElementsWithoutTwitch()) { graph ->
            await("the channel's currency") { graph.settings.settings.value.donations.streamElementsCurrency == "USD" }
        }
    }

    @Test
    fun tipsReceivedJustBeforeQuitAreQueuedAndLogged() = assertTheLastTipsAreQueuedAndLogged(Exit.Quit)

    @Test
    fun tipsReceivedJustBeforeAFatalErrorAreQueuedAndLogged() = assertTheLastTipsAreQueuedAndLogged(Exit.FatalError)

    private fun assertTheLastTipsAreQueuedAndLogged(exit: Exit) {
        val services = Services()
        val slowSpotify = CompletableDeferred<Unit>().also { services.trackHold = it }
        endOnTheUiThread(services, streamElementsWithoutTwitch(), exit) { graph ->
            await("StreamElements connected") { graph.donationSources.health.value.status == DonationStatus.Connected }
            services.astro.tip("t1", TRACK_A)
            services.astro.tip("t2", TRACK_B) // waits behind the first one
            await("the first tip's lookup") { services.trackLookups.get() == 1 }
            launch(Dispatchers.Default) {
                delay(QUIET_MS) // the exit waits for the tips by now
                slowSpotify.complete(Unit)
            }
        }
        val queue = JsonFileStore(AppPaths(dir).queueFile, PersistedPlayback.serializer()) { PersistedPlayback() }.read().queue
        assertEquals(listOf("se-t1", "se-t2"), queue.items.map { it.id })
        val queued = runBlocking { savedLog() }.filterIsInstance<LogRecord.RequestStep>().filter { it.step is LogStep.Queued }
        assertEquals(listOf("se-t1", "se-t2"), queued.map { it.rowId })
    }

    @Test
    fun tipsSpotifyDoesNotAnswerForBeforeQuitAreKept() {
        val services = Services()
        services.trackHold = CompletableDeferred() // for ever
        val started = AtomicLong()
        endOnTheUiThread(services, streamElementsWithoutTwitch(), Exit.Quit) { graph ->
            await("StreamElements connected") { graph.donationSources.health.value.status == DonationStatus.Connected }
            services.astro.tip("t1", TRACK_A)
            services.astro.tip("t2", TRACK_B)
            services.astro.tip("t3", TRACK_A, euros = "0.5") // below the minimum
            await("the first tip's lookup") { services.trackLookups.get() == 1 }
            await("the others on disk before their turn: the quit could be a crash") {
                pendingOnDisk() == listOf("se-t1", "se-t2") && rejectedOnDisk() == listOf("se-t3")
            }
            started.set(System.nanoTime())
        }
        val tookMs = (System.nanoTime() - started.get()) / 1_000_000
        assertTrue(tookMs in 2_500..6_000, "the quit waited $tookMs ms")
        assertEquals(listOf("se-t1", "se-t2"), pendingOnDisk(), "looked up at the next start")
        assertEquals(listOf("se-t3"), rejectedOnDisk())
        val steps = runBlocking { savedLog() }.filterIsInstance<LogRecord.RequestStep>()
        assertTrue(steps.any { it.rowId == "se-t3" && it.step is LogStep.Rejected }, "in the Log: $steps")
    }

    private fun pendingOnDisk(): List<String> =
        JsonFileStore(AppPaths(dir).pendingFile, ListSerializer(IncomingRequest.serializer())) { emptyList() }.read().map { it.id }

    private fun rejectedOnDisk(): List<String> =
        JsonFileStore(AppPaths(dir).rejectedFile, ListSerializer(RejectedEntry.serializer())) { emptyList() }.read().map { it.id }

    /** The Log would say the source was changed, or its connection restored, while the outage goes on. */
    @Test
    fun quittingDuringADonationOutageIsNoNews() = assertQuitIsNoNews(Exit.Quit)

    @Test
    fun updatingDuringADonationOutageIsNoNews() = assertQuitIsNoNews(Exit.Update)

    private fun assertQuitIsNoNews(exit: Exit) {
        val services = Services()
        services.donoLinkRefuses = true
        val secrets = donoLinkWithoutTwitch().apply { put(SecretKeys.TWITCH_REFRESH_TOKEN, "t1") }
        val settingsFile = JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
        settingsFile.write(
            settingsFile.read().copy(
                twitch = TwitchSettings(
                    account = TwitchAccount("42", "diments", "DIMENTS", "affiliate"),
                    channelPoints = ChannelPointsSettings(enabled = true, rewardId = "rw-1", managed = true),
                ),
            ),
        )
        endOnTheUiThread(services, secrets, exit) { graph ->
            await("the refused key in the Log") {
                graph.logbook.rows.value.any { r -> r.records.any { it is LogRecord.ConnectionChanged && it.service == LogService.DonoLink } }
            }
            services.rewardUpdatesTakeMs = QUIET_MS // the quit waits for the pause meanwhile
        }
        val donoLink = runBlocking { savedLog() }.filterIsInstance<LogRecord.ConnectionChanged>().filter { it.service == LogService.DonoLink }
        assertEquals(listOf(LogConnectionState.KeyRefused), donoLink.map { it.state })
    }

    private fun unreachable() = MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }

    @Test
    fun chatRequestEndToEnd() = runBlocking {
        val services = Services()
        withGraph(services, loggedInToBoth()) { graph ->
            awaitTwitch(graph, services, sockets = 1)
            await("requests open: Twitch says the stream is live") { graph.gate.open.value && graph.gate.status.value.live }

            services.lastSocket.push(chat("msg-1", "!sr https://open.spotify.com/track/$TRACK_A"))
            await("the request in the queue") { graph.home.state.value.queue.isNotEmpty() }
            await("the reply") { services.sends.isNotEmpty() }
            delay(QUIET_MS) // nothing else comes

            val request = graph.home.state.value.queue.single()
            assertEquals(TRACK_A, request.track.id)
            assertEquals(RequestSource.CHAT, request.source)
            assertEquals("Viewer_One", request.requester.displayName)
            assertEquals(listOf("msg-1"), services.sends.map { it.replyTo }, "one reply, threaded under the message")
        }
    }

    @Test
    fun aConnectedBotSendsTheReplies() = runBlocking {
        val services = Services()
        val secrets = loggedInToBoth().apply { put(SecretKeys.TWITCH_BOT_REFRESH_TOKEN, "b1") }
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }.write(
            Settings(
                spotifyClientId = "0123456789abcdef0123456789abcdef",
                twitch = TwitchSettings(
                    account = TwitchAccount("42", "diments", "DIMENTS", "affiliate"),
                    bot = TwitchAccount("700", "mybot", "MyBot"), // not the test viewer (7)
                ),
            ),
        )
        withGraph(services, secrets) { graph ->
            awaitTwitch(graph, services, sockets = 1)
            await("requests open") { graph.gate.open.value }
            services.lastSocket.push(chat("msg-1", "!sr https://open.spotify.com/track/$TRACK_A"))
            await("the reply") { services.sends.isNotEmpty() }
            assertEquals("700", services.sends.single().senderId, "the bot answers, in the streamer's channel")
            assertEquals("Bearer bot-tw", services.sends.single().authorization, "with the bot's own token")
        }
    }

    @Test
    fun aChatRequestEndsUpInTheLog() = runBlocking {
        val services = Services()
        withGraph(services, loggedInToBoth()) { graph ->
            awaitTwitch(graph, services, sockets = 1)
            await("requests open") { graph.gate.open.value }
            services.lastSocket.push(chat("msg-1", "!sr https://open.spotify.com/track/$TRACK_A"))

            await("the request in the Log") { graph.logbook.rows.value.any { it.latestStep is LogStep.Queued } }
            val row = graph.logbook.rows.value.single { it.kind == LogKind.Request }
            assertEquals(RequestSource.CHAT, row.received?.source)
            assertEquals("Viewer_One", row.received?.requester?.displayName)
            assertEquals(TRACK_A, row.track?.id)
            assertEquals(LogStep.Queued(1), row.latestStep)
            await("the stream's start in the Log") {
                graph.logbook.rows.value.any { r -> r.records.any { it is LogRecord.StreamChanged && it.change == LogStreamChange.Live } }
            }
        }
    }

    /** Spotify logged in, DonoLink chosen with a key, no Twitch; DonoLink read up to 19:00 last time. */
    private fun donoLinkWithoutTwitch(): SecretStore {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }.write(
            Settings(spotifyClientId = "0123456789abcdef0123456789abcdef", donations = DonationSettings(source = DonationSourceKind.DonoLink)),
        )
        JsonFileStore(AppPaths(dir).donationsFile, DonationCursors.serializer()) { DonationCursors() }
            .write(DonationCursors(donoLink = DonationCursor("2026-11-18T19:00:00.000Z")))
        return InMemorySecretStore().apply {
            put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "s1")
            put(SecretKeys.DONOLINK_KEY, "dl_live_key")
        }
    }

    private fun donoLinkDonation(id: String) =
        """{"data":[{"id":"$id","type":"donation","platform":"donolink","occurred_at":"2026-11-18T20:00:00.000Z",""" +
            """"recorded_at":"2026-11-18T20:00:01.000Z","actor":{"name":"Jan"},""" +
            """"message":"voor jou https://open.spotify.com/track/$TRACK_A","value":300,"unit":"cents","currency":"EUR"}],""" +
            """"pagination":{"has_more":false,"next_cursor":null}}"""

    @Test
    fun aDonoLinkDonationIsQueuedAndLogged() = runBlocking {
        val services = Services()
        services.donoLinkActivity = donoLinkDonation("don_aaaaaaaaaaaaaaa")
        withGraph(services, donoLinkWithoutTwitch()) { graph ->
            await("the donation in the queue") { graph.home.state.value.queue.isNotEmpty() }
            val request = graph.home.state.value.queue.single()
            assertEquals("dl-don_aaaaaaaaaaaaaaa", request.id)
            assertEquals(RequestSource.DONOLINK, request.source)
            assertEquals(Payment.Money(300, "EUR"), request.payment)
            await("the donation in the Log") { graph.logbook.rows.value.any { it.latestStep is LogStep.Queued } }
            delay(QUIET_MS)
            assertEquals(1, graph.home.state.value.queue.size, "polled again, queued once")
            assertTrue(services.sends.isEmpty(), "no chat reply without Twitch")
        }
    }

    @Test
    fun aKeyPastedAfterChoosingDonoLinkStartsPolling() = runBlocking {
        val services = Services()
        services.donoLinkActivity = donoLinkDonation("don_aaaaaaaaaaaaaaa")
        val secrets = donoLinkWithoutTwitch().apply { remove(SecretKeys.DONOLINK_KEY) } // chosen, but no key yet
        withGraph(services, secrets) { graph ->
            await("the source says a key is needed") { graph.donationSources.health.value.status == DonationStatus.NoKey }
            graph.donationsSetup.pasteKey("dl_live_key")

            await("the donation in the queue") { graph.home.state.value.queue.isNotEmpty() }
            assertEquals("dl-don_aaaaaaaaaaaaaaa", graph.home.state.value.queue.single().id)
        }
    }

    @Test
    fun donationsStartByThemselvesOnceTheSavedKeyCanBeRead() = runBlocking {
        val services = Services()
        services.donoLinkActivity = donoLinkDonation("don_aaaaaaaaaaaaaaa")
        val saved = donoLinkWithoutTwitch()
        // secrets.json held by another program at start: no key is found, and nothing says when it can be read.
        val unread = MutableStateFlow(true)
        val secrets = object : SecretStore by saved {
            override val loadFailed = unread
            override fun get(key: String) = if (unread.value) null else saved.get(key)
        }
        withGraph(services, secrets) { graph ->
            await("the source says a key is needed") { graph.donationSources.health.value.status == DonationStatus.NoKey }
            unread.value = false

            await("the donation in the queue") { graph.home.state.value.queue.isNotEmpty() }
            assertEquals("dl-don_aaaaaaaaaaaaaaa", graph.home.state.value.queue.single().id)
        }
    }

    @Test
    fun donationsRunWithoutTwitchAndStopWhenSwitchedOff() = runBlocking {
        val services = Services()
        withGraph(services, donoLinkWithoutTwitch()) { graph ->
            await("DonoLink polled") { services.calls.any { it == "donolink.nl/api/v1/activity" } }
            graph.settings.tryUpdate { it.copy(donations = it.donations.copy(source = DonationSourceKind.None)) }
            delay(QUIET_MS)
            val polls = services.calls.count { it == "donolink.nl/api/v1/activity" }
            delay(6_000) // longer than one poll interval
            assertEquals(polls, services.calls.count { it == "donolink.nl/api/v1/activity" }, "switched off: no more polling")
        }
    }

    @Test
    fun channelPointsLifecycleRunsWithoutTwitchSession() = runBlocking {
        queueRedemption()
        val services = Services()
        withGraph(services, InMemorySecretStore()) { graph -> // logged in to nothing
            await("the saved queue") { graph.home.state.value.queue.isNotEmpty() }
            graph.home.onRemove("red-1") // the streamer's X

            await("the refund saved") { redemptions().isNotEmpty() }
            assertEquals(listOf(OutboxEntry("rw-1", "red-1", RedemptionStatus.CANCELED)), redemptions())
            delay(QUIET_MS)
            assertFalse(services.calls.any { "twitch" in it }, "without a login it waits to be sent: ${services.calls}")
        }
    }

    @Test
    fun aStreamThatEndedWhileTheAppWasClosedRefundsItsRedemptionsAtStart() = runBlocking {
        queueRedemption()
        // A Twitch account (its login lost), and a stream that went offline long ago: its grace ran out meanwhile.
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
            .write(Settings(twitch = TwitchSettings(account = TwitchAccount("42", "diments", "DIMENTS", "affiliate"))))
        JsonFileStore(AppPaths(dir).streamFile, StreamState.serializer()) { StreamState() }
            .write(StreamState(live = false, offlineSinceMs = 1L))

        withGraph(Services(), InMemorySecretStore()) { graph ->
            await("the refund saved") { redemptions().isNotEmpty() }
            assertEquals(listOf(OutboxEntry("rw-1", "red-1", RedemptionStatus.CANCELED)), redemptions())
            assertEquals(emptyList(), graph.home.state.value.queue, "the stream's end cleared the free request")
        }
    }

    /** The request was with Spotify when the PC went off; now Spotify plays something else and no longer has it. */
    @Test
    fun aStreamThatEndedWhileTheAppWasClosedRefundsTheRedemptionSpotifyHadToo() = runBlocking {
        queueRedemption(withSpotify = true)
        val secrets = loggedInToBoth()
        JsonFileStore(AppPaths(dir).streamFile, StreamState.serializer()) { StreamState() }
            .write(StreamState(live = false, offlineSinceMs = 1L))
        val services = Services().apply {
            streamLive = false
            playingAtMs = 197_000
            spotifyQueueIsEmpty = true
        }

        withGraph(services, secrets) { graph ->
            await("the refund sent") { services.calls.any { it.endsWith("/helix/channel_points/custom_rewards/redemptions") } }
            await("nothing left on Home") { graph.home.state.value.let { it.handedOver == null && it.queue.isEmpty() } }
        }
        assertEquals(emptyList(), services.handedOver.toList(), "it never went to Spotify again")
    }

    @Test
    fun aRequestBlockedWhileSpotifyHadItGoesToRejectedWhenSpotifyLosesIt() = runBlocking {
        queueRedemption(withSpotify = true)
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
            .write(Settings(spotifyClientId = "0123456789abcdef0123456789abcdef"))
        val blocked = Track(TRACK_A, "spotify:track:$TRACK_A", "Alpha", listOf("Artist"), 200_000, false, null)
        JsonFileStore(AppPaths(dir).blacklistFile, Blacklist.serializer()) { Blacklist() }
            .write(Blacklist(tracks = listOf(BlockedTrack(blocked, atEpochMs = 0))))
        val services = Services().apply {
            playingAtMs = 197_000 // the next request would go to Spotify at once
            spotifyQueueIsEmpty = true
        }

        withGraph(services, loggedIn()) { graph ->
            await("the refund saved") { redemptions().isNotEmpty() }
            assertEquals(listOf(OutboxEntry("rw-1", "red-1", RedemptionStatus.CANCELED)), redemptions())
            assertEquals(listOf("red-1"), rejectedOnDisk())
            assertTrue(graph.gate.open.value)
        }
        assertEquals(emptyList(), services.handedOver.toList(), "it never went to Spotify again")
    }

    @Test
    fun aStreamSavedLiveKeepsRequestsClosedUntilTwitchConfirmsIt() = runTest {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
            .write(Settings(twitch = TwitchSettings(account = TwitchAccount("42", "diments", "DIMENTS", "affiliate"))))
        // The app closed while live, so stream.offline never came; the login is lost, so nothing confirms the stream.
        JsonFileStore(AppPaths(dir).streamFile, StreamState.serializer()) { StreamState() }
            .write(StreamState(live = true, lastSeenLiveMs = 1L))
        val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), unreachable(), backgroundScope)
        graph.start()
        runCurrent()
        assertFalse(graph.gate.open.value, "a stale live never counts as open")
        graph.stop()
    }

    @Test
    fun aStreamLiveWhenTheAppClosedLongAgoEndsAtStart() = runBlocking {
        queueRedemption()
        val secrets = loggedInToBoth()
        // Live when the app last ran, hours ago; Twitch now says offline.
        JsonFileStore(AppPaths(dir).streamFile, StreamState.serializer()) { StreamState() }
            .write(StreamState(live = true, lastSeenLiveMs = 1L))
        val services = Services().apply { streamLive = false }

        withGraph(services, secrets) { graph ->
            await("the stream's end refunded the free request") {
                services.calls.any { it.endsWith("/helix/channel_points/custom_rewards/redemptions") }
            }
            assertEquals(emptyList(), graph.home.state.value.queue)
            assertFalse(graph.gate.open.value)
            assertEquals(null, graph.gate.status.value.clearAtEpochMs, "no grace: the stream ended long ago")
        }
    }

    @Test
    fun stopRemembersWhenTheStreamWasLastSeenLive() = runBlocking {
        val services = Services()
        var stoppedAt = 0L
        withGraph(services, loggedInToBoth()) { graph ->
            awaitTwitch(graph, services, sockets = 1)
            await("requests open: Twitch says the stream is live") { graph.gate.open.value }
            delay(QUIET_MS)
            stoppedAt = System.currentTimeMillis() // withGraph stops the graph right after
        }
        val saved = JsonFileStore(AppPaths(dir).streamFile, StreamState.serializer()) { StreamState() }.read()
        assertTrue(saved.live)
        assertTrue((saved.lastSeenLiveMs ?: 0) >= stoppedAt, "saved ${saved.lastSeenLiveMs}, stopped at $stoppedAt")
    }

    @Test
    fun aQuitWhileTwitchIsGoneKeepsWhenTheStreamWasLastSeenLive() = runBlocking {
        val services = Services()
        var lostAt = 0L
        withGraph(services, loggedInToBoth()) { graph ->
            awaitTwitch(graph, services, sockets = 1)
            await("requests open: Twitch says the stream is live") { graph.gate.open.value }
            services.connector.refuses = true
            services.lastSocket.close()
            await("the connection lost") { graph.eventSub.state.value is EventSubState.Disconnected }
            lostAt = System.currentTimeMillis()
            delay(QUIET_MS) // Bits given now are missed
        }
        val saved = JsonFileStore(AppPaths(dir).streamFile, StreamState.serializer()) { StreamState() }.read()
        assertTrue(saved.live)
        assertTrue(saved.lastSeenLiveMs!! <= lostAt, "saved ${saved.lastSeenLiveMs}, lost at $lostAt")
    }

    /**
     * After a fatal error nobody hears Twitch while the reward is paused, so a cheer then has to fall in the gap the next
     * start reports.
     */
    @Test
    fun aSlowExitCountsTheStreamAsHeardUntilTheExitBegan() = runBlocking {
        val services = Services().apply { rewardsTakeMs = 0 }
        val secrets = loggedInToBoth()
        val settingsFile = JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
        val points = ChannelPointsSettings(enabled = true, rewardId = "rw-1", managed = true)
        settingsFile.write(settingsFile.read().let { it.copy(twitch = it.twitch.copy(channelPoints = points)) })
        withGraph(services, secrets) { graph ->
            awaitTwitch(graph, services, sockets = 1)
            await("requests open: Twitch says the stream is live") { graph.gate.open.value }
            services.rewardsTakeMs = 1_000
            val began = System.currentTimeMillis()
            graph.stopGracefully()
            assertTrue(System.currentTimeMillis() - began >= 1_000, "it waited for the reward to be paused")

            val saved = JsonFileStore(AppPaths(dir).streamFile, StreamState.serializer()) { StreamState() }.read()
            assertTrue((saved.lastSeenLiveMs ?: 0) - began in 0..500, "saved ${saved.lastSeenLiveMs}, the exit began at $began")
        }
    }

    /** Saves a queue holding one request of Requestify's own reward (redemption `red-1`), or [withSpotify] when it went there. */
    private fun queueRedemption(withSpotify: Boolean = false) {
        val request = Request(
            id = "red-1",
            track = Track(TRACK_A, "spotify:track:$TRACK_A", "Alpha", listOf("Artist"), 200_000, false, null, emptyList()),
            requester = Requester("Viewer_One", "viewer_one", "7"),
            source = RequestSource.CHANNEL_POINTS,
            payment = null,
            createdAtEpochMs = 0,
            sourceRef = ChannelPointsRef(rewardId = "rw-1", redemptionId = "red-1", managed = true).format(),
        )
        JsonFileStore(AppPaths(dir).queueFile, PersistedPlayback.serializer()) { PersistedPlayback() }
            .write(if (withSpotify) PersistedPlayback(handedOver = request) else PersistedPlayback(queue = RequestQueue(listOf(request))))
    }

    /** What redemptions.json holds. */
    private fun redemptions(): List<OutboxEntry> =
        JsonFileStore(AppPaths(dir).redemptionsFile, ListSerializer(OutboxEntry.serializer())) { emptyList() }.read()

    @Test
    fun sourcesStopWhenTheSessionEnds() = runBlocking {
        val services = Services()
        withGraph(services, loggedInToBoth()) { graph ->
            awaitTwitch(graph, services, sockets = 1)
            await("requests open") { graph.gate.open.value }
            val hold = CompletableDeferred<Unit>()
            services.trackHold = hold
            services.lastSocket.push(chat("msg-1", "!sr https://open.spotify.com/track/$TRACK_A")) // its lookup hangs
            services.lastSocket.push(chat("msg-2", "!sr https://open.spotify.com/track/$TRACK_B")) // waits behind it
            await("the first lookup under way") { services.trackLookups.get() == 1 }

            graph.twitchSetup.onLogout()
            await("the chat's work cut off with the session") { services.cancelledLookups.get() == 1 }
            hold.complete(Unit)
            delay(QUIET_MS)

            assertFalse(graph.twitchSession.connected.value)
            assertEquals(emptyList(), graph.home.state.value.queue, "after logout no chat message is handled")
            assertEquals(1, services.trackLookups.get(), "the message still waiting was dropped too")
            assertTrue(services.sends.isEmpty(), "${services.sends}")
        }
    }

    @Test
    fun aRestartDuringTheStreamQueuesTheWaitingRedemption() = runBlocking {
        val services = Services()
        val secrets = loggedInToBoth()
        val settings = JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }
        settings.write(
            settings.read().let {
                it.copy(twitch = it.twitch.copy(channelPoints = ChannelPointsSettings(enabled = true, rewardId = "rw1")))
            },
        )
        JsonFileStore(AppPaths(dir).streamFile, StreamState.serializer()) { StreamState() }.write(StreamState(live = true))
        services.redemptions = """{"data":[{"id":"red1","user_id":"7","user_login":"viewer_one","user_name":"Viewer_One",""" +
            """"user_input":"https://open.spotify.com/track/$TRACK_A","status":"UNFULFILLED","redeemed_at":"$TIMESTAMP",""" +
            """"reward":{"id":"rw1"}}],"pagination":{}}"""
        services.streamHold = CompletableDeferred() // Twitch is slow to say that the stream is live
        withGraph(services, secrets) { graph ->
            awaitTwitch(graph, services, sockets = 1)
            delay(QUIET_MS)
            assertTrue(services.refunds.isEmpty(), "closed only because Twitch did not answer yet")
            services.streamHold?.complete(Unit)
            await("the redemption in the queue") { graph.home.state.value.queue.singleOrNull()?.id == "red1" }
            assertTrue(services.refunds.isEmpty())
        }
    }

    @Test
    fun aSessionFlipRunsEachSourceOnce() = runBlocking {
        val services = Services()
        withGraph(services, loggedInToBoth()) { graph ->
            awaitTwitch(graph, services, sockets = 1)
            val account = graph.settings.settings.value.twitch.account
            graph.settings.setForTest { it.copy(twitch = it.twitch.copy(account = null)) }
            await("the session ended") { graph.eventSub.state.value == EventSubState.Stopped }
            graph.settings.setForTest { it.copy(twitch = it.twitch.copy(account = account)) }
            awaitTwitch(graph, services, sockets = 2)
            await("requests open") { graph.gate.open.value }

            services.lastSocket.push(chat("msg-1", "!sr https://open.spotify.com/track/$TRACK_A"))
            await("the reply") { services.sends.isNotEmpty() }
            delay(QUIET_MS) // a second chat reader would answer again
            assertEquals(listOf("msg-1"), services.sends.map { it.replyTo })
            assertEquals(listOf(TRACK_A), graph.home.state.value.queue.map { it.track.id })
        }
    }

    /** Saves a Spotify Client ID and a Twitch account, and returns both logins. */
    private fun loggedInToBoth(): SecretStore {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }.write(
            Settings(
                spotifyClientId = "0123456789abcdef0123456789abcdef",
                twitch = TwitchSettings(account = TwitchAccount("42", "diments", "DIMENTS", "affiliate")),
            ),
        )
        return InMemorySecretStore().apply {
            put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "s1")
            put(SecretKeys.TWITCH_REFRESH_TOKEN, "t1")
        }
    }

    /** Runs a started graph on real threads, then stops it and everything it left running. */
    private suspend fun withGraph(services: Services, secrets: SecretStore, block: suspend (AppGraph) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val graph = AppGraph(AppPaths(dir), secrets, services.engine, scope, services.connector, services.astro, overlayPort = 0)
            graph.start()
            try {
                block(graph)
            } finally {
                graph.stop()
                graph.flushAll(5_000) // as the exit does: what stopping saves is saved in the background
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    private suspend fun awaitTwitch(graph: AppGraph, services: Services, sockets: Int) = await("EventSub connected") {
        services.connector.sockets.size == sockets && graph.eventSub.state.value == EventSubState.Connected
    }

    private suspend fun await(what: String, condition: () -> Boolean) {
        withTimeoutOrNull(10.seconds) {
            while (!condition()) delay(10)
        } ?: fail("timed out waiting for $what")
    }

    private class FakeSocket : EventSubSocket {
        private val channel = Channel<String>(Channel.UNLIMITED)
        override val incoming: ReceiveChannel<String> get() = channel
        override suspend fun close() { channel.close() }
        fun push(text: String) = check(channel.trySend(text).isSuccess) { "the socket is closed" }
    }

    /** Every connection is welcomed at once, unless Twitch [refuses]. */
    private class FakeConnector : EventSubConnector {
        val sockets = CopyOnWriteArrayList<FakeSocket>()
        @Volatile var refuses = false

        override suspend fun connect(url: String): EventSubSocket =
            if (refuses) throw java.io.IOException("down") else FakeSocket().also {
                it.push(welcome("S${sockets.size + 1}"))
                sockets += it
            }
    }

    /** StreamElements' gateway: it takes the subscription at once. */
    private class FakeAstro : AstroConnector {
        private val incoming = Channel<String>(Channel.UNLIMITED)

        override suspend fun connect(url: String): AstroSocket = object : AstroSocket {
            override val incoming: ReceiveChannel<String> get() = this@FakeAstro.incoming
            override suspend fun send(text: String) { this@FakeAstro.incoming.trySend("""{"type":"response"}""") }
            override suspend fun close() {}
        }.also { incoming.trySend("""{"type":"welcome"}""") }

        fun tip(id: String, track: String, euros: String = "5") {
            incoming.trySend(
                """{"type":"message","topic":"channel.tips","data":{"_id":"$id","approved":"allowed","status":"success",""" +
                    """"donation":{"user":{"username":"Jan"},"message":"https://open.spotify.com/track/$track",""" +
                    """"amount":$euros,"currency":"EUR"}}}""",
            )
        }
    }

    /**
     * Spotify (a track lookup, nothing playing) and Twitch (logins, subscriptions, a live stream, chat sends) for a
     * whole graph, plus the fake EventSub. Records the calls and the chat messages sent.
     */
    private class Services {
        data class Sent(val message: String, val replyTo: String?, val senderId: String? = null, val authorization: String? = null)

        val connector = FakeConnector()
        val astro = FakeAstro()
        val sends = CopyOnWriteArrayList<Sent>()
        val calls = CopyOnWriteArrayList<String>()
        val trackLookups = AtomicInteger()

        /** Track lookups cut off while waiting for [trackHold]. */
        val cancelledLookups = AtomicInteger()

        /** While set, Spotify plays the streamer's own song of 200 s, and is this far in it; null: nothing plays. */
        @Volatile var playingAtMs: Long? = null

        /** Spotify answers what its queue holds: nothing. Otherwise it does not answer. */
        @Volatile var spotifyQueueIsEmpty = false

        /** The tracks that were sent to Spotify's queue. */
        val handedOver = CopyOnWriteArrayList<String>()

        /** While set, Spotify's track lookups wait for it. */
        @Volatile var trackHold: CompletableDeferred<Unit>? = null

        /** While set, Twitch takes this long for a call about the rewards, which then fails; null: there are none. */
        @Volatile var rewardsTakeMs: Long? = null

        /** While set, `GET /helix/streams` waits for it. */
        @Volatile var streamHold: CompletableDeferred<Unit>? = null

        /** What the list of unfulfilled redemptions answers (null: the reward is unknown). */
        @Volatile var redemptions: String? = null

        /** The bodies of the redemption updates that were sent. */
        val refunds = CopyOnWriteArrayList<String>()

        /** DonoLink refuses the key. */
        @Volatile var donoLinkRefuses = false

        /** How long Twitch takes to change the reward. */
        @Volatile var rewardUpdatesTakeMs = 0L

        /** The currency StreamElements says the channel takes tips in; null: it does not answer. */
        @Volatile var tipCurrency: String? = null

        /** What `GET /helix/streams` says. */
        @Volatile var streamLive = true
        private val sentIds = AtomicInteger()
        private val json = headersOf(HttpHeaders.ContentType, "application/json")

        val lastSocket: FakeSocket get() = connector.sockets.last()

        val engine = MockEngine { request ->
            val host = request.url.host
            val path = request.url.encodedPath
            calls += "$host$path"
            when {
                host == "accounts.spotify.com" ->
                    respond("""{"access_token":"sp","token_type":"Bearer","expires_in":3600}""", HttpStatusCode.OK, json)
                host == "api.spotify.com" && path.startsWith("/v1/tracks/") -> {
                    trackLookups.incrementAndGet()
                    try {
                        trackHold?.await()
                    } catch (e: CancellationException) {
                        cancelledLookups.incrementAndGet()
                        throw e
                    }
                    val id = path.substringAfterLast('/')
                    respond(
                        """{"id":"$id","uri":"spotify:track:$id","name":"Song $id","type":"track","duration_ms":200000,""" +
                            """"explicit":false,"artists":[{"id":"a1","name":"Artist"}],"is_playable":true}""",
                        HttpStatusCode.OK,
                        json,
                    )
                }
                host == "api.spotify.com" && path == "/v1/me/player/currently-playing" -> playingAtMs?.let { at ->
                    respond(
                        """{"progress_ms":$at,"is_playing":true,"item":{"id":"own","uri":"spotify:track:own","name":"Own song","type":"track",""" +
                            """"duration_ms":200000,"explicit":false,"artists":[{"id":"a1","name":"Artist"}],"is_playable":true}}""",
                        HttpStatusCode.OK,
                        json,
                    )
                } ?: respond("", HttpStatusCode.NoContent)
                host == "api.spotify.com" && path == "/v1/me/player/queue" && request.method == HttpMethod.Post -> {
                    handedOver += request.url.parameters["uri"].orEmpty()
                    respond("", HttpStatusCode.NoContent)
                }
                host == "api.spotify.com" && path == "/v1/me/player/queue" && spotifyQueueIsEmpty ->
                    respond("""{"currently_playing":null,"queue":[]}""", HttpStatusCode.OK, json)
                host == "api.spotify.com" -> respondError(HttpStatusCode.ServiceUnavailable)
                host == "api.streamelements.com" -> when {
                    tipCurrency == null -> respondError(HttpStatusCode.ServiceUnavailable)
                    path.endsWith("/channels/me") -> respond("""{"_id":"c1","username":"diments"}""", HttpStatusCode.OK, json)
                    else -> respond("""{"currency":"$tipCurrency"}""", HttpStatusCode.OK, json)
                }
                host == "id.twitch.tv" && path == "/oauth2/token" -> {
                    // The bot's login (refresh token b1) gets an access token of its own, so a test can tell who sent.
                    val form = (request.body as? io.ktor.http.content.OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
                    val access = if ("refresh_token=b1" in form) "bot-tw" else "tw"
                    respond(
                        """{"access_token":"$access","expires_in":14000,"refresh_token":"t2","scope":[],"token_type":"bearer"}""",
                        HttpStatusCode.OK,
                        json,
                    )
                }
                host == "id.twitch.tv" && path == "/oauth2/validate" -> respond(
                    """{"client_id":"cid","login":"diments","scopes":[],"user_id":"42","expires_in":5000}""",
                    HttpStatusCode.OK,
                    json,
                )
                host == "api.twitch.tv" && path == "/helix/users" -> respond(
                    """{"data":[{"id":"42","login":"diments","display_name":"DIMENTS","broadcaster_type":"affiliate"}]}""",
                    HttpStatusCode.OK,
                    json,
                )
                host == "api.twitch.tv" && path == "/helix/eventsub/subscriptions" -> respond(
                    """{"data":[{"id":"sub","status":"enabled"}],"total":1,"total_cost":0,"max_total_cost":10}""",
                    HttpStatusCode.Accepted,
                    json,
                )
                host == "api.twitch.tv" && path == "/helix/streams" -> {
                    streamHold?.await()
                    respond(if (streamLive) """{"data":[{"id":"s1","type":"live"}]}""" else """{"data":[]}""", HttpStatusCode.OK, json)
                }
                host == "api.twitch.tv" && path == "/helix/channel_points/custom_rewards/redemptions" && redemptions != null ->
                    if (request.method == HttpMethod.Get) {
                        respond(redemptions.orEmpty(), HttpStatusCode.OK, json)
                    } else {
                        refunds += (request.body as TextContent).text
                        respond("""{"data":[]}""", HttpStatusCode.OK, json)
                    }
                host == "api.twitch.tv" && path.startsWith("/helix/channel_points/") -> rewardsTakeMs?.let {
                    delay(it)
                    respondError(HttpStatusCode.ServiceUnavailable)
                } ?: respondError(HttpStatusCode.NotFound)
                host == "api.twitch.tv" && path == "/helix/chat/messages" -> {
                    val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    sends += Sent(
                        body.getValue("message").jsonPrimitive.content,
                        body["reply_parent_message_id"]?.jsonPrimitive?.content,
                        body["sender_id"]?.jsonPrimitive?.content,
                        request.headers[HttpHeaders.Authorization],
                    )
                    respond(
                        """{"data":[{"message_id":"own-${sentIds.incrementAndGet()}","is_sent":true}]}""",
                        HttpStatusCode.OK,
                        json,
                    )
                }
                host == "api.twitch.tv" && path == "/helix/channel_points/custom_rewards" && request.method == HttpMethod.Patch -> {
                    delay(rewardUpdatesTakeMs)
                    respondError(HttpStatusCode.ServiceUnavailable)
                }
                host == "donolink.nl" && donoLinkRefuses -> respondError(HttpStatusCode.Unauthorized)
                host == "donolink.nl" && path == "/api/v1/me" -> respond(
                    """{"data":{"id":"u1","username":"diments","display_name":"DIMENTS","scopes":["activity:read"],"key":{"prefix":"dl","expires_at":"2026-12-06 12:00:00.000Z"}}}""",
                    HttpStatusCode.OK,
                    json,
                )
                host == "donolink.nl" && path == "/api/v1/activity" -> respond(donoLinkActivity, HttpStatusCode.OK, json)
                else -> respondError(HttpStatusCode.NotFound)
            }
        }

        /** What DonoLink's activity feed answers. */
        @Volatile var donoLinkActivity = """{"data":[],"pagination":{"has_more":false,"next_cursor":null}}"""
    }

    private companion object {
        val TRACK_A = "A".repeat(22)
        val TRACK_B = "B".repeat(22)

        /** How long the tests wait to see that nothing more happens. */
        const val QUIET_MS = 300L
        const val TIMESTAMP = "2026-11-17T19:47:10.123456789Z"

        fun welcome(sessionId: String) =
            """{"metadata":{"message_id":"${UUID.randomUUID()}","message_type":"session_welcome","message_timestamp":"$TIMESTAMP"},""" +
                """"payload":{"session":{"id":"$sessionId","status":"connected","connected_at":"$TIMESTAMP",""" +
                """"keepalive_timeout_seconds":30,"reconnect_url":null}}}"""

        fun chat(messageId: String, text: String) =
            """{"metadata":{"message_id":"${UUID.randomUUID()}","message_type":"notification","message_timestamp":"$TIMESTAMP",""" +
                """"subscription_type":"channel.chat.message","subscription_version":"1"},""" +
                """"payload":{"subscription":{"id":"sub-chat","status":"enabled","type":"channel.chat.message","version":"1"},""" +
                """"event":{"broadcaster_user_id":"42","broadcaster_user_login":"diments","broadcaster_user_name":"DIMENTS",""" +
                """"chatter_user_id":"7","chatter_user_login":"viewer_one","chatter_user_name":"Viewer_One",""" +
                """"message_id":"$messageId","message":{"text":"$text","fragments":[]},"badges":[],""" +
                """"source_broadcaster_user_id":null}}}"""
    }

    @Test
    fun aLogoutShowsAtOnceAlsoWhileSpotifyAskedToWait() = runTest {
        JsonFileStore(AppPaths(dir).settingsFile, Settings.serializer()) { Settings() }.write(Settings(spotifyClientId = "0123456789abcdef0123456789abcdef"))
        val secrets = InMemorySecretStore().apply { put(SecretKeys.SPOTIFY_REFRESH_TOKEN, "r1") }
        var polls = 0
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath == "/api/token" -> respond(
                    """{"access_token":"a","token_type":"Bearer","expires_in":3600}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
                request.url.encodedPath.endsWith("/currently-playing") -> {
                    polls++
                    respond(
                        """{"error":{"status":429,"message":"Too many requests","reason":"QUOTA_EXCEEDED"}}""",
                        HttpStatusCode.TooManyRequests,
                        headersOf(HttpHeaders.RetryAfter, "61887"),
                    )
                }
                else -> respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        val graph = AppGraph(AppPaths(dir), secrets, engine, backgroundScope)
        graph.start()
        fun spotify() = graph.problems.value.filterIsInstance<ConnectionProblem.Spotify>().firstOrNull()?.health
        awaitUntil("limit shown") { (spotify() as? SpotifyHealth.RateLimited)?.quota == true }
        awaitUntil("limit in the Log") {
            graph.logbook.rows.value.any { row ->
                row.records.any { it is LogRecord.ConnectionChanged && it.detail?.startsWith("QUOTA_EXCEEDED, GET me/player/currently-playing") == true }
            }
        }
        assertEquals(1, polls)

        graph.auth.logout()
        awaitUntil("logout shown") { spotify() == SpotifyHealth.LoggedOut }
        assertEquals(1, polls, "nothing was sent for it")
        graph.stop()
    }
}
