package nl.diments.requestify

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import nl.diments.requestify.core.blacklist.Blacklist
import nl.diments.requestify.core.blacklist.BlacklistStore
import nl.diments.requestify.core.intake.IncomingRequest
import nl.diments.requestify.core.intake.PendingResolveStore
import nl.diments.requestify.core.intake.RejectedEntry
import nl.diments.requestify.core.intake.RejectedStore
import nl.diments.requestify.core.intake.RememberingCatalog
import nl.diments.requestify.core.intake.RequestIntake
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.isFreeViewerRequest
import nl.diments.requestify.core.donations.DonationCursorStore
import nl.diments.requestify.core.donations.DonationCursors
import nl.diments.requestify.core.donations.DonationHandler
import nl.diments.requestify.core.donations.DonationHealth
import nl.diments.requestify.core.donations.DonationSources
import nl.diments.requestify.core.donations.DonationStatus
import nl.diments.requestify.core.donations.donolink.DonoLinkApi
import nl.diments.requestify.core.donations.donolink.DonoLinkSource
import nl.diments.requestify.core.donations.streamelements.AstroClient
import nl.diments.requestify.core.donations.streamelements.AstroConnector
import nl.diments.requestify.core.donations.streamelements.KtorAstroConnector
import nl.diments.requestify.core.donations.streamelements.astroHttpClient
import nl.diments.requestify.core.donations.streamelements.SeResult
import nl.diments.requestify.core.donations.streamelements.StreamElementsApi
import nl.diments.requestify.core.donations.streamelements.StreamElementsSource
import nl.diments.requestify.core.donations.streamelements.channelIdFromJwt
import nl.diments.requestify.core.donations.streamelements.refreshCurrency
import nl.diments.requestify.core.log.BitsGapWatcher
import nl.diments.requestify.core.log.ConnectionReport
import nl.diments.requestify.core.log.ConnectionSnapshot
import nl.diments.requestify.core.log.donationConnections
import nl.diments.requestify.core.log.LogInputs
import nl.diments.requestify.core.log.LogService
import nl.diments.requestify.core.log.LogStore
import nl.diments.requestify.core.log.PreviousRun
import nl.diments.requestify.core.log.spotifyConnection
import nl.diments.requestify.core.log.updateRecord
import nl.diments.requestify.core.update.UpdateEvent
import nl.diments.requestify.desktop.Autostart
import nl.diments.requestify.desktop.NoAutostart
import nl.diments.requestify.core.log.Logbook
import nl.diments.requestify.core.overlay.OVERLAY_PORT
import nl.diments.requestify.core.overlay.Overlay
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.PlaybackController
import nl.diments.requestify.core.playback.SpotifyHealth
import nl.diments.requestify.core.health.ConnectionProblem
import nl.diments.requestify.core.health.TwitchHealth
import nl.diments.requestify.core.health.clockTicks
import nl.diments.requestify.core.health.connectionProblems
import nl.diments.requestify.core.health.problemsOverTime
import nl.diments.requestify.ui.log.LogViewModel
import nl.diments.requestify.ui.setup.DonationsSetupViewModel
import nl.diments.requestify.core.playback.RemoveReason
import nl.diments.requestify.core.queue.PersistedPlayback
import nl.diments.requestify.core.queue.QueueStore
import nl.diments.requestify.core.secrets.SecretKeys
import nl.diments.requestify.core.secrets.SecretStore
import nl.diments.requestify.core.settings.DonationSourceKind
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.spotify.KtorShortLinkResolver
import nl.diments.requestify.core.spotify.SpotifyApi
import nl.diments.requestify.core.spotify.SpotifyCallGate
import nl.diments.requestify.core.spotify.auth.LoopbackReceiver
import nl.diments.requestify.core.spotify.auth.SpotifyAuth
import nl.diments.requestify.core.spotify.auth.SpotifyAuthStatus
import nl.diments.requestify.ui.setup.DonationTest
import nl.diments.requestify.ui.setup.DonationsCardState
import nl.diments.requestify.ui.welcome.WelcomeWizardViewModel
import nl.diments.requestify.core.storage.AppJson
import nl.diments.requestify.core.storage.AppPaths
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.SaveContext
import nl.diments.requestify.core.storage.SaveHealth
import nl.diments.requestify.core.stream.GateStatus
import nl.diments.requestify.core.stream.RequestsGate
import nl.diments.requestify.core.stream.RequestsMode
import nl.diments.requestify.core.stream.StreamState
import nl.diments.requestify.core.twitch.StreamWatcher
import nl.diments.requestify.core.twitch.TwitchApi
import nl.diments.requestify.core.twitch.TwitchResult
import nl.diments.requestify.core.twitch.TwitchSession
import nl.diments.requestify.core.twitch.auth.TWITCH_BOT_SCOPES
import nl.diments.requestify.core.twitch.auth.TwitchAuth
import nl.diments.requestify.core.twitch.bot.TwitchBot
import nl.diments.requestify.core.twitch.bot.TwitchBotHealth
import nl.diments.requestify.core.twitch.bits.BitsSource
import nl.diments.requestify.core.twitch.chat.ChatReplies
import nl.diments.requestify.core.twitch.chat.ChatReplySender
import nl.diments.requestify.core.twitch.chat.SongStartPing
import nl.diments.requestify.core.twitch.chat.TwitchChat
import nl.diments.requestify.core.twitch.eventsub.EventSubClient
import nl.diments.requestify.core.twitch.eventsub.EventSubConnector
import nl.diments.requestify.core.twitch.eventsub.EventSubState
import nl.diments.requestify.core.twitch.eventsub.KtorEventSubConnector
import nl.diments.requestify.core.twitch.points.ChannelPointsSource
import nl.diments.requestify.core.twitch.points.OutboxEntry
import nl.diments.requestify.core.twitch.points.RedemptionOutbox
import nl.diments.requestify.core.twitch.points.RewardManager
import nl.diments.requestify.core.update.AppVersion
import nl.diments.requestify.core.update.GitHubReleases
import nl.diments.requestify.core.update.UpdateDownloader
import nl.diments.requestify.core.update.UpdateService
import nl.diments.requestify.core.update.UpdateStore
import nl.diments.requestify.core.update.updateHttpClient
import nl.diments.requestify.ui.blacklist.BlacklistViewModel
import nl.diments.requestify.ui.settings.AboutViewModel
import nl.diments.requestify.ui.settings.OverlaySetupViewModel
import nl.diments.requestify.ui.theme.albumSeedOf
import nl.diments.requestify.ui.theme.overlayPalette
import nl.diments.requestify.ui.theme.selectSeeds
import nl.diments.requestify.ui.home.HomeViewModel
import nl.diments.requestify.ui.setup.SpotifySetupViewModel
import nl.diments.requestify.ui.setup.TwitchBotSetupViewModel
import nl.diments.requestify.ui.setup.confirmed
import nl.diments.requestify.ui.setup.TwitchSetupViewModel

/** The most the exit waits for Twitch to answer a login that is being refreshed; part of the time for the saves. */
private const val EXIT_REFRESH_TIMEOUT_MS = 1_500L

/** The most the exit waits for the Log to take in what was reported; it only has to write it down. */
private const val EXIT_LOG_TIMEOUT_MS = 1_000L

/** The most the exit waits for Twitch to pause the reward. */
internal const val EXIT_PAUSE_TIMEOUT_MS = 3_000L

/**
 * Builds the app's objects once, for the app's whole life, on [scope] (an app-lifetime scope on the UI thread).
 * Building starts nothing: [start] begins polling Spotify and following Twitch, [stop] ends it.
 *
 * The Twitch sources (chat, Bits, Channel Points redemptions, the stream's live status) with their reply sender and
 * redemption outbox run only while the Twitch session is connected (logged in with an account). Settling Channel
 * Points redemptions runs for the app's whole life.
 */
class AppGraph(
    paths: AppPaths,
    private val secrets: SecretStore,
    httpEngine: HttpClientEngine = CIO.create(),
    private val scope: CoroutineScope,
    /** Null: Ktor's WebSocket. Tests drive EventSub with a fake one. */
    eventSubConnector: EventSubConnector? = null,
    /** Null: Ktor's WebSocket. Tests drive StreamElements with a fake one. */
    astroConnector: AstroConnector? = null,
    /** The run before this one, when it did not end properly: one row in the Log. */
    previousRun: PreviousRun? = null,
    /** Starting with Windows: the installed app's Run key, or nothing (tests, `gradlew run`). */
    val autostart: Autostart = NoAutostart,
    /** The installed version ([AppVersion.current]); null (tests, `gradlew run`) keeps the updater off. */
    runningVersion: AppVersion? = null,
    /** The developer's own testing (`REQUESTIFY_UPDATE_PRERELEASES=1`): pre-releases count as updates too. */
    includePrereleases: Boolean = false,
    /** Whether the welcome wizard may show (the app: yes; tests of the rest of the app: no). */
    welcomeWizard: Boolean = false,
    /** Where the overlay's page is; tests take any free port (0). */
    overlayPort: Int = OVERLAY_PORT,
) {
    private val http = HttpClient(httpEngine) {
        install(ContentNegotiation) { json(AppJson.instance) }
        install(HttpTimeout) {
            requestTimeoutMillis = 15_000
            connectTimeoutMillis = 10_000
        }
        // EventSub. The request timeout does not apply to WebSocket sessions; Ktor answers Twitch's pings itself.
        install(WebSockets)
    }

    /** Where every file is saved: in the background, on the app scope. */
    private val saveContext = SaveContext(scope, System::currentTimeMillis)

    val settings = SettingsStore(JsonFileStore(paths.settingsFile, Settings.serializer()) { Settings() }, saveContext)

    /** Holds every Spotify call while Spotify asked to wait. */
    private val spotifyGate = SpotifyCallGate(System::currentTimeMillis)

    val auth = SpotifyAuth(
        http = http,
        secrets = secrets,
        clientId = { settings.settings.value.spotifyClientId },
        clock = System::currentTimeMillis,
        openBrowser = ::openLoginPage,
        receiverFactory = { LoopbackReceiver() },
        onLogin = spotifyGate::reset, // another developer account, perhaps: none of the waits are its own
    )

    private val spotify = SpotifyApi(http, token = { force -> auth.token(force) }, gate = spotifyGate)

    /**
     * Whether a Twitch account is set up: true even while its login is dead, so a Twitch streamer's requests never
     * fall back to the plain default-open switch.
     */
    private val twitchConnected: StateFlow<Boolean> = settings.settings
        .map { it.twitch.account != null }
        .stateIn(scope, SharingStarted.Eagerly, settings.settings.value.twitch.account != null)

    /** Whether requests are open; at the stream's real end it clears the free viewer requests. */
    val gate: RequestsGate = RequestsGate(
        file = JsonFileStore(paths.streamFile, StreamState.serializer()) { StreamState() },
        twitchConnected = twitchConnected,
        scope = scope,
        clock = System::currentTimeMillis,
        onStreamEnded = {
            controller.removeMatching(RemoveReason.StreamEnded) { it.filter(Request::isFreeViewerRequest) }
            controller.awaitSaved()
        },
        context = saveContext,
        sessionConnected = { eventSub.state.value == EventSubState.Connected },
    )

    /** The window is on screen (not hidden in the tray or minimized). */
    private val windowShown = MutableStateFlow(true)

    private val controller = PlaybackController(
        player = spotify,
        store = QueueStore(JsonFileStore(paths.queueFile, PersistedPlayback.serializer()) { PersistedPlayback() }),
        requestsOpen = gate.playing, // not only while new ones come in: the last round plays the queue out
        paidPriority = { settings.settings.value.paidPriority },
        scope = scope,
        clock = System::currentTimeMillis,
        ioDispatcher = Dispatchers.IO,
        engaged = combine(gate.status, windowShown, ::playbackMatters)
            .stateIn(scope, SharingStarted.Eagerly, playbackMatters(gate.status.value, windowShown.value)),
    )

    /** The window came on screen, or was hidden or minimized: Spotify is asked less while nobody looks. */
    fun onWindowShown(shown: Boolean) {
        windowShown.value = shown
    }

    /** What the tray shows of Spotify. */
    val nowPlaying: StateFlow<NowPlaying?> get() = controller.nowPlaying
    val spotifyHealth: StateFlow<SpotifyHealth> get() = controller.health

    /** Skip and pause from the tray, one after the other as they were clicked; never on the UI thread, which calls them. */
    private val trayCommands = CoroutineScope(scope.coroutineContext + Dispatchers.Default.limitedParallelism(1))

    fun skip() {
        trayCommands.launch { controller.skip() }
    }

    fun togglePause() {
        trayCommands.launch { controller.togglePause() }
    }

    /** The streamer turned to the window: what it shows of Spotify is brought up to date. */
    fun onWindowFocused() = controller.lookAgain()

    /** The overlay for OBS. It only follows what is known already: an open one does not make playback matter. */
    private val overlay = Overlay(
        settings = settings.settings,
        nowPlaying = controller.nowPlaying,
        handedOver = controller.handedOver,
        queue = controller.queue,
        queuePlays = gate.playing,
        palette = { artUrl, mode -> overlayPalette(selectSeeds(mode, artUrl?.let { albumSeedOf(it) }).nowPlaying) },
        scope = scope,
        port = overlayPort,
    )

    /** Settings → Overlay voor OBS. */
    val overlaySetup = OverlaySetupViewModel(settings, overlay.status, retry = overlay::retry, openUrl = { url -> browse(url) })

    private var loginFollower: Job? = null

    val blacklist = BlacklistStore(JsonFileStore(paths.blacklistFile, Blacklist.serializer()) { Blacklist() }, saveContext)
    val rejected = RejectedStore(JsonFileStore(paths.rejectedFile, ListSerializer(RejectedEntry.serializer())) { emptyList() }, saveContext)
    private val pending = PendingResolveStore(
        JsonFileStore(paths.pendingFile, ListSerializer(IncomingRequest.serializer())) { emptyList() },
        saveContext,
    )

    val intake = RequestIntake(
        controller = controller,
        catalog = RememberingCatalog(spotify, clock = System::currentTimeMillis),
        settings = settings,
        blacklist = blacklist,
        rejected = rejected,
        pending = pending,
        requestsOpen = gate.open,
        scope = scope,
        clock = System::currentTimeMillis,
        shortLinks = KtorShortLinkResolver(http),
    )

    val home =HomeViewModel(controller, spotify, settings, intake, rejected, scope, clock = System::currentTimeMillis)

    val spotifySetup = SpotifySetupViewModel(settings, auth, spotify, controller, scope)

    private val twitchAuth = TwitchAuth(http, secrets, clock = System::currentTimeMillis)

    private val twitchApi = TwitchApi(
        http = http,
        token = { force -> twitchAuth.token(force) },
        broadcasterId = { settings.settings.value.twitch.account?.userId },
    )

    /** Built, not started: the Twitch session starts it while logged in. */
    internal val eventSub: EventSubClient = EventSubClient(
        connector = eventSubConnector ?: KtorEventSubConnector(http),
        api = twitchApi,
        broadcasterId = { settings.settings.value.twitch.account?.userId },
        rewardId = { settings.settings.value.twitch.channelPoints.rewardId },
        onAuthorizationRevoked = { twitchSession.onAuthorizationRevoked() },
        scope = scope,
        clock = System::currentTimeMillis,
    )

    /** Keeps EventSub and the login in step, and reports Twitch's health to the connection chip. */
    val twitchSession: TwitchSession = TwitchSession(twitchAuth, twitchApi, eventSub, settings, scope, clock = System::currentTimeMillis)

    /** The optional bot account: its own login, and a Helix client on its token in the streamer's channel. */
    internal val twitchBot: TwitchBot = run {
        val botAuth = TwitchAuth(
            http,
            secrets,
            clock = System::currentTimeMillis,
            secretKey = SecretKeys.TWITCH_BOT_REFRESH_TOKEN,
            scopes = TWITCH_BOT_SCOPES,
        )
        val botApi = TwitchApi(
            http = http,
            token = { force -> botAuth.token(force) },
            broadcasterId = { settings.settings.value.twitch.account?.userId },
        )
        TwitchBot(botAuth, botApi, settings, scope)
    }

    // The Twitch sources. Built once; they run while the Twitch session is connected (see [startTwitchSources]).

    private val chatReplies = ChatReplies(lastRound = { gate.status.value.mode == RequestsMode.LastRound })

    /** Sends the replies of chat, Bits and Channel Points, one at a time: as the bot when one is connected. */
    private val chatSender = ChatReplySender(twitchApi, scope, bot = twitchBot)

    private val chat = TwitchChat(
        eventSub = eventSub,
        intake = intake,
        controller = controller,
        api = twitchApi,
        settings = settings,
        replies = chatReplies,
        sender = chatSender,
        broadcasterId = { settings.settings.value.twitch.account?.userId },
        scope = scope,
        clock = System::currentTimeMillis,
        gate = gate,
    )

    private val songStartPing = SongStartPing(
        controller = controller,
        settings = settings,
        replies = chatReplies,
        sender = chatSender,
        scope = scope,
        clock = System::currentTimeMillis,
    )

    private val bits = BitsSource(
        eventSub = eventSub,
        intake = intake,
        settings = settings,
        replies = chatReplies,
        sender = chatSender,
        scope = scope,
        clock = System::currentTimeMillis,
    )

    /** Tells Twitch what became of each redemption (fulfilled or refunded), also across restarts. */
    private val redemptionOutbox = RedemptionOutbox(
        file = JsonFileStore(paths.redemptionsFile, ListSerializer(OutboxEntry.serializer())) { emptyList() },
        api = twitchApi,
        scope = scope,
        context = saveContext,
        ownReward = { rewardId ->
            val twitch = settings.settings.value.twitch
            val owner = twitch.channelPoints.rewardOwners[rewardId]
            owner == null || twitch.account == null || twitch.account.userId == owner
        },
    )

    private val channelPoints = ChannelPointsSource(
        eventSub = eventSub,
        intake = intake,
        controller = controller,
        api = twitchApi,
        outbox = redemptionOutbox,
        settings = settings,
        replies = chatReplies,
        sender = chatSender,
        scope = scope,
        clock = System::currentTimeMillis,
        openKnown = gate.openKnown,
    )

    /** Opens and closes requests with the stream. */
    private val streamWatcher = StreamWatcher(eventSub, twitchApi, gate, scope, clock = System::currentTimeMillis)

    private val twitchLock = Any()

    /** Between [start] and [stop]: the sources follow the Twitch session. Guarded by [twitchLock]. */
    private var followingTwitch = false

    /** Guarded by [twitchLock]. */
    private var twitchFollower: Job? = null

    val blacklistScreen = BlacklistViewModel(
        store = blacklist,
        intake = intake,
        catalog = spotify,
        lookupViewer = twitchApi::userByLogin,
        twitchConnected = twitchSession.connected,
        scope = scope,
    )

    /** Requestify's Channel Points reward: created or linked from the Twitch card, paused with the requests. */
    private val rewardManager = RewardManager(
        api = twitchApi,
        settings = settings,
        eventSub = eventSub,
        requestsOpen = gate.open,
        language = { settings.settings.value.language },
        scope = scope,
    )

    val twitchSetup = TwitchSetupViewModel(
        auth = twitchAuth,
        api = twitchApi,
        rewards = rewardManager,
        settings = settings,
        scope = scope,
        openBrowser = { url -> browse(url) },
        copyToClipboard = ::copyToClipboard,
    )

    /** The bot section of the Twitch card (Connections and the welcome wizard). */
    val twitchBotSetup = TwitchBotSetupViewModel(
        bot = twitchBot,
        settings = settings,
        scope = scope,
        openBrowser = { url -> browse(url) },
        copyToClipboard = ::copyToClipboard,
    )

    private val logStore = LogStore(paths.logDir, scope, clock = System::currentTimeMillis)

    /** Notices the times Bits could have been missed: EventSub not connected during the stream, or the app off. */
    private val bitsGaps = BitsGapWatcher(
        eventSubState = eventSub.state,
        gateEvents = gate.events,
        loadedLastSeenLiveMs = gate.loadedLastSeenLiveMs,
        scope = scope,
        clock = System::currentTimeMillis,
    )

    private val donationCursors =
        DonationCursorStore(JsonFileStore(paths.donationsFile, DonationCursors.serializer()) { DonationCursors() }, saveContext)
    private val donoLinkApi = DonoLinkApi(http, key = { secrets.get(SecretKeys.DONOLINK_KEY) })
    private val streamElementsApi = StreamElementsApi(http, jwt = { secrets.get(SecretKeys.STREAMELEMENTS_JWT) })

    /** Donations with a Spotify link become paid requests; replies only while Twitch is connected. */
    private val donationHandler = DonationHandler(
        intake = intake,
        settings = settings,
        replies = chatReplies,
        sender = chatSender,
        twitchConnected = twitchSession.connected,
        scope = scope,
        clock = System::currentTimeMillis,
    )

    private val streamElementsSource = StreamElementsSource(
        feed = AstroClient(
            connector = astroConnector ?: KtorAstroConnector(astroHttpClient(httpEngine)), // its own client: it pings, EventSub must not
            jwt = { secrets.get(SecretKeys.STREAMELEMENTS_JWT) },
            room = {
                when (val channel = streamElementsApi.channel()) {
                    is SeResult.Ok -> channel.value.id.also { id ->
                        // The streamer can change it at StreamElements; the connection does not wait for the answer.
                        scope.launch { streamElementsApi.refreshCurrency(id, settings) }
                    }
                    else -> secrets.get(SecretKeys.STREAMELEMENTS_JWT)?.let(::channelIdFromJwt)
                }
            },
            scope = scope,
            clock = System::currentTimeMillis,
        ),
        arrive = donationHandler::arrive,
        handle = { donationHandler.decide(it) },
        keep = donationHandler::keepForLater,
        ignore = { donation, reason -> donationHandler.ignore(donation, reason) },
        cursors = donationCursors,
        scope = scope,
        clock = System::currentTimeMillis,
    )

    /** The one donation source the streamer chose, for the app's whole life (with or without Twitch). */
    val donationSources = DonationSources(
        settings = settings,
        donoLink = {
            DonoLinkSource(
                donoLinkApi, { donationHandler.handle(it) }, donationCursors, scope,
                clock = System::currentTimeMillis, allSaved = { intake.awaitAllSaved(RequestSource.DONOLINK) },
            )
        },
        streamElements = { streamElementsSource },
        scope = scope,
        keysUnread = secrets.loadFailed,
    )

    val donationsSetup = DonationsSetupViewModel(
        settings = settings,
        secrets = secrets,
        cursors = donationCursors,
        donoLink = donoLinkApi,
        streamElements = streamElementsApi,
        health = donationSources.health,
        scope = scope,
        clock = System::currentTimeMillis,
        openBrowser = { url -> browse(url) },
        restartSource = { donationSources.restartCurrent() },
    )

    /**
     * The welcome wizard over the Connections page's own logic. Someone who set Requestify up before the wizard
     * existed (a connection saved) never gets it unasked.
     */
    val welcome: WelcomeWizardViewModel = run {
        val spotifyConnected = auth.status.map { it == SpotifyAuthStatus.LoggedIn }
            .stateIn(scope, SharingStarted.Eagerly, auth.status.value == SpotifyAuthStatus.LoggedIn)
        fun donationsOk(s: DonationsCardState) =
            s.kind != DonationSourceKind.None && s.hasKey && s.test != DonationTest.Refused && s.health.status != DonationStatus.KeyRefused
        WelcomeWizardViewModel.markExistingUser(
            settings,
            anyConnectionSaved = spotifyConnected.value || twitchConnected.value || donationsOk(donationsSetup.state.value),
        )
        // The wizard celebrates donations once the key works, not as soon as it is saved.
        val donationsConnected = donationsSetup.state.map { it.confirmed() }
            .stateIn(scope, SharingStarted.Eagerly, donationsSetup.state.value.confirmed())
        WelcomeWizardViewModel(settings, spotifyConnected, twitchConnected, donationsConnected, scope, enabled = welcomeWizard)
    }

    /** Neither Spotify nor Twitch is set up yet: the chip and the tray say "Nog niets gekoppeld", not "Alles verbonden". */
    val nothingConnected: StateFlow<Boolean> = combine(auth.status, settings.settings) { spotify, s ->
        spotify != SpotifyAuthStatus.LoggedIn && s.twitch.account == null
    }.stateIn(scope, SharingStarted.Eagerly, auth.status.value != SpotifyAuthStatus.LoggedIn && settings.settings.value.twitch.account == null)

    /**
     * Everything that needs the streamer's attention right now, most important first: the title-bar chip, the tray
     * and the notifier. Looked at again as time passes (a DonoLink key counts down to its expiry by itself).
     */
    val problems: StateFlow<List<ConnectionProblem>> = problemsOverTime(
        spotify = controller.health,
        twitch = combine(twitchSession.health, twitchBot.health, ::withBot),
        donations = donationSources.health,
        ticks = clockTicks(System::currentTimeMillis, ZoneId.systemDefault()),
    ).stateIn(
        scope,
        SharingStarted.Eagerly,
        connectionProblems(controller.health.value, withBot(twitchSession.health.value, twitchBot.health.value), donationSources.health.value),
    )

    /** Every file that cannot be saved right now: the one banner, the Log, the tray and the notifier. */
    val saveHealth = SaveHealth(
        problems = listOf(
            settings.saveProblem, blacklist.saveProblem, rejected.saveProblem, pending.saveProblem, donationCursors.saveProblem,
            gate.saveProblem, redemptionOutbox.saveProblem, secrets.saveProblem,
        ),
        queueError = controller.persistError,
        scope = scope,
        clock = System::currentTimeMillis,
    )

    /** The updater's notes and downloads (`%LOCALAPPDATA%\Requestify-updates`). */
    val updateStore = UpdateStore(paths.updatesDir)

    /** Requestify's own updates from GitHub Releases: off unless this is an installed release build ([runningVersion]). */
    val updates: UpdateService = run {
        val updateHttp = updateHttpClient(httpEngine)
        val releases = GitHubReleases(updateHttp, includePrereleases = includePrereleases)
        val downloader = UpdateDownloader(updateHttp, updateStore)
        UpdateService(
            running = runningVersion,
            latestRelease = releases::latest,
            download = downloader::download,
            store = updateStore,
            gate = gate.status,
            scope = scope,
            clock = System::currentTimeMillis,
        )
    }

    /** Settings → Over Requestify. */
    val about = AboutViewModel(updates, version = runningVersion?.toString() ?: "dev", openUrl = { url -> browse(url) }, openWizard = welcome::reopen)

    /**
     * The Log: it listens to what the app already reports. Not on the UI thread: what becomes of the last tips is
     * reported while a fatal error blocks that.
     */
    val logbook = Logbook(
        store = logStore,
        scope = CoroutineScope(scope.coroutineContext + Dispatchers.Default.limitedParallelism(1)),
        clock = System::currentTimeMillis,
        inputs = LogInputs(
            intake = intake.records,
            requests = controller.events,
            refunds = redemptionOutbox.results,
            gate = gate.events,
            connections = merge(
                twitchSession.health.map { LogService.Twitch to it.toSnapshot() },
                donationConnections(donationSources.health, clockTicks(System::currentTimeMillis, ZoneId.systemDefault()), System::currentTimeMillis),
            ),
            gaps = merge(bitsGaps.gaps, streamElementsSource.gaps),
            saves = saveHealth.problems,
            previousRun = previousRun,
            updates = updates.events,
            reports = merge(
                combine(controller.health, spotifyGate.limit, ::spotifyConnection),
                combine(twitchBot.health, twitchBot.drops.dropping) { health, dropping -> botReport(health, dropping) },
                chatSender.streamerDrops.dropping.map { dropping ->
                    ConnectionReport(LogService.TwitchChat, if (dropping == null) ConnectionSnapshot.Up else ConnectionSnapshot.MessagesDropped, dropping)
                },
            ),
        ),
    )

    val logScreen = LogViewModel(logbook, scope)

    /**
     * Starts settling Channel Points redemptions, resumes the offline grace (or ends a stream whose grace ran out while
     * the app was off), starts polling Spotify, resumes the paid requests that waited for it, and connects to Twitch
     * with its sources while logged in.
     */
    fun start() {
        // For the app's whole life, before anything can change the queue: the controller's request events do not
        // replay. That includes the gate, whose start can end a stream that ended while the app was closed, and clear
        // its free requests on the UI thread while this runs on another. A redemption is fulfilled or refunded also
        // without a Twitch login: the outbox keeps it until it can be sent. The Log listens first of all.
        logbook.start()
        bitsGaps.start()
        channelPoints.startLifecycle()
        gate.start()
        controller.start()
        // A logout, or a login that stopped working: shown at once, not at the next poll.
        loginFollower = scope.launch {
            auth.status.drop(1).collect { status ->
                if (status != SpotifyAuthStatus.LoggedIn) spotifyGate.reset() // a wait must not hide that the login is gone
                controller.pollNow()
            }
        }
        intake.start()
        donationHandler.start()
        donationSources.start()
        // Before the session: when it is connected already, the sources listen before EventSub connects.
        followTwitchSession()
        twitchSession.start()
        twitchBot.start()
        overlay.start()
    }

    /**
     * Stops everything [start] started, in reverse but for the gate. A queue save still in flight when the app exits
     * right after can be cut off; the atomic write then keeps the previous file, so at most the last change is lost.
     * [heardUntilMs] is until when Twitch was listened to.
     */
    fun stop(heardUntilMs: Long = System.currentTimeMillis()) {
        // While Twitch is still connected: remembers that the stream was live until then, for the next start.
        gate.stop(heardUntilMs)
        overlay.stop()
        twitchBot.stop()
        twitchSession.stop()
        stopFollowingTwitchSession()
        donationSources.stop()
        donationHandler.stop()
        loginFollower?.cancel()
        controller.stop()
        channelPoints.stopLifecycle() // a change the controller still saves is settled too
        bitsGaps.stop()
        logbook.stop() // last: everything above is in the Log (its store writes what is left in stopGracefully)
    }

    /** Runs the Twitch sources while the Twitch session is connected, from now until [stop]. */
    private fun followTwitchSession() {
        synchronized(twitchLock) {
            if (followingTwitch) return
            followingTwitch = true
            // Undispatched: the current value is acted on before this returns.
            twitchFollower = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                twitchSession.connected.collect { connected -> onTwitchSession(connected) }
            }
        }
    }

    private fun onTwitchSession(connected: Boolean) {
        synchronized(twitchLock) {
            if (!followingTwitch) return // stopped meanwhile: nothing may start again
            if (connected) startTwitchSources() else stopTwitchSources()
        }
    }

    private fun stopFollowingTwitchSession() {
        synchronized(twitchLock) {
            followingTwitch = false
            twitchFollower?.cancel()
            twitchFollower = null
            stopTwitchSources()
        }
    }

    /**
     * The sender first (the sources reply through it), then the outbox, the sources, and the stream watcher last, so
     * the gate hears of the stream only with Twitch connected. Each start does nothing while it runs, so a repeated
     * value never starts a second instance. Caller holds [twitchLock].
     */
    private fun startTwitchSources() {
        chatSender.start()
        redemptionOutbox.start()
        chat.start()
        songStartPing.start()
        bits.start()
        channelPoints.startSession()
        rewardManager.start() // its pausing and its events need a login, so it follows the session
        streamWatcher.start()
    }

    /** The reverse of [startTwitchSources]; the Channel Points lifecycle keeps running. Caller holds [twitchLock]. */
    private fun stopTwitchSources() {
        streamWatcher.stop()
        rewardManager.stop()
        channelPoints.stopSession()
        bits.stop()
        songStartPing.stop()
        chat.stop()
        redemptionOutbox.stop()
        chatSender.stop()
    }

    /**
     * The exit: pauses Requestify's own Channel Points reward (when it is switched on, so viewers cannot redeem it
     * while nobody is listening) and meanwhile handles the StreamElements tips that were received (they are sent only
     * once), then [stop]s everything, the Log first, then waits for what the Log still holds and for every change still
     * being saved. The pause and the tips get [EXIT_PAUSE_TIMEOUT_MS] at most, and so do the Log and the saves together:
     * a file that keeps failing never holds the exit up longer. Tips that take longer are kept for the next start.
     *
     * A fatal error blocks the UI thread with this (Quit and an update do not), so nothing it waits for may need
     * [scope]: the tips and the Log run elsewhere.
     */
    suspend fun stopGracefully() {
        // After a fatal error nothing hears Twitch during the pause: a cheer from now on is in the gap of the next start.
        // (At Quit it still is heard: that gap then only begins a few seconds early.)
        val heardUntilMs = System.currentTimeMillis()
        donationSources.stop()
        coroutineScope {
            launch { withTimeoutOrNull(EXIT_PAUSE_TIMEOUT_MS) { withContext(Dispatchers.IO) { rewardManager.pauseForExit() } } }
            launch {
                withTimeoutOrNull(EXIT_PAUSE_TIMEOUT_MS) { streamElementsSource.awaitHandled() } ?: streamElementsSource.keepUnhandled()
            }
        }
        withTimeoutOrNull(EXIT_LOG_TIMEOUT_MS) { logbook.finish() }
        stop(heardUntilMs)
        coroutineScope {
            launch { withTimeoutOrNull(EXIT_PAUSE_TIMEOUT_MS) { logStore.stop() } }
            launch { flushAll(EXIT_PAUSE_TIMEOUT_MS) }
        }
    }

    /**
     * Whether a waiting update may install at this start as far as Twitch is concerned: the saved stream state can be
     * old (Requestify was closed when the stream started), so with a Twitch account Twitch is asked. Live, or no answer
     * within [timeoutMs], means no: the update waits for "Nu bijwerken" or a later start. Without an account, yes.
     */
    suspend fun mayInstallAtStartNow(timeoutMs: Long = 5_000): Boolean {
        if (settings.settings.value.twitch.account == null) return true
        val status = withTimeoutOrNull(timeoutMs) { twitchApi.liveStatus() } as? TwitchResult.Ok ?: return false
        return !status.value.live
    }

    /**
     * Writes [event]'s Log row straight to the Log's files, without the Logbook: a start that installs an update again
     * at once ends before its Log ever starts, and its failed install would otherwise never be in the Log (F-1). Waits
     * at most 2 s for the write.
     */
    suspend fun logNow(event: UpdateEvent) {
        logStore.start()
        logStore.append(updateRecord(event, System.currentTimeMillis()))
        withTimeoutOrNull(2_000) { logStore.stop() }
    }

    /** Waits, at most [timeoutMs], until every file is saved; true when all of them were. */
    suspend fun flushAll(timeoutMs: Long): Boolean = coroutineScope {
        listOf<suspend () -> Boolean>(
            { settings.flush(timeoutMs) },
            { blacklist.flush(timeoutMs) },
            { rejected.flush(timeoutMs) },
            { pending.flush(timeoutMs) },
            { donationCursors.flush(timeoutMs) },
            { gate.flush(timeoutMs) },
            { redemptionOutbox.flush(timeoutMs) },
            {
                withTimeoutOrNull(timeoutMs) {
                    launch { secrets.flush(timeoutMs) } // what waits for its next try goes now, however slow Twitch is
                    // A login being refreshed: Twitch no longer takes the saved token, only the one it answers with.
                    withTimeoutOrNull(EXIT_REFRESH_TIMEOUT_MS) { twitchAuth.awaitRefresh(); twitchBot.auth.awaitRefresh() }
                    secrets.flush(timeoutMs)
                } == true
            },
            { withTimeoutOrNull(timeoutMs) { controller.awaitSaved() } != null },
            { withTimeoutOrNull(timeoutMs) { intake.awaitRejectionsSavedLater() } != null },
            { withTimeoutOrNull(timeoutMs) { intake.awaitPendingSavedLater() } != null },
        ).map { flush -> async { flush() } }.awaitAll().all { it }
    }

    /** Opens the Spotify login page in the default browser, or shows its address when that is not possible. */
    private fun openLoginPage(url: String) {
        if (!browse(url)) spotifySetup.showLoginUrl(url)
    }

    /** Opens [url] in the default browser; false when that is not possible. */
    private fun browse(url: String): Boolean = try {
        val canBrowse = Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)
        if (canBrowse) Desktop.getDesktop().browse(URI(url))
        canBrowse
    } catch (_: Exception) {
        false
    }

    /** Puts [text] on the system clipboard; false (and nothing copied) when another program holds it. */
    private fun copyToClipboard(text: String): Boolean = try {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        true
    } catch (_: Exception) {
        false
    }
}

/** The streamer's Twitch health with the bot's problems added, for the chip, the tray and the notifier. */
private fun withBot(twitch: TwitchHealth, bot: TwitchBotHealth): TwitchHealth =
    twitch.copy(botLoginNeeded = bot.loginNeeded, botBlockedReason = bot.blockedReason)

/** The bot as the Log sees it: its login, then what Twitch held back, under its own service. */
private fun botReport(health: TwitchBotHealth, dropping: String?): ConnectionReport = when {
    health.loginNeeded -> ConnectionReport(LogService.TwitchBot, ConnectionSnapshot.LoginExpired)
    dropping != null -> ConnectionReport(LogService.TwitchBot, ConnectionSnapshot.MessagesDropped, dropping)
    else -> ConnectionReport(LogService.TwitchBot, ConnectionSnapshot.Up)
}

/**
 * Whether what Spotify plays matters to somebody right now: the window is shown, or a stream whose requests play is on
 * (with Twitch, live or opened or in a last round by hand; without it nobody can tell, but a request itself wakes
 * playback).
 */
internal fun playbackMatters(status: GateStatus, windowShown: Boolean): Boolean =
    windowShown || status.live || (status.twitch && status.mode != RequestsMode.Closed)

private fun TwitchHealth.toSnapshot(): ConnectionSnapshot = when {
    loginNeeded -> ConnectionSnapshot.LoginExpired
    disconnected -> ConnectionSnapshot.Down
    else -> ConnectionSnapshot.Up
}

