package nl.diments.requestify.core.overlay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.NowPlayingKind
import nl.diments.requestify.core.queue.RequestQueue
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.ThemeMode
import nl.diments.requestify.core.storage.AppJson

sealed interface OverlayStatus {
    data object Off : OverlayStatus

    /** The page is there, on [port]. */
    data class Running(val port: Int) : OverlayStatus

    /** Another program has [port]; it is tried again by itself. */
    data class PortTaken(val port: Int) : OverlayStatus
}

/** A song that starts changes several flows one after the other: the page gets them as one change. */
private const val SETTLE_MS = 50L

/** How long between two tries for a port that is taken. */
private const val PORT_RETRY_MS = 10_000L

/**
 * The overlay for OBS: while it is switched on, [OverlayServer] serves its page and gets what it shows ([overlayState])
 * from the flows the app already has. It asks nothing of Spotify, so an open overlay does not make Requestify poll more.
 *
 * [palette] gives the colours for a song's album art (null: none) with the streamer's own choice of colour. It runs off
 * the UI thread, once per song, also while the window is hidden; until it is ready the page keeps the colours it has.
 */
class Overlay(
    private val settings: StateFlow<Settings>,
    private val nowPlaying: StateFlow<NowPlaying?>,
    private val handedOver: StateFlow<Request?>,
    private val queue: StateFlow<RequestQueue>,
    /** Whether the queue goes to Spotify right now. */
    private val queuePlays: StateFlow<Boolean>,
    private val palette: suspend (artUrl: String?, mode: ThemeMode) -> OverlayPalette,
    private val scope: CoroutineScope,
    private val port: Int = OVERLAY_PORT,
    private val words: suspend () -> OverlayWords = ::overlayWords,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _status = MutableStateFlow<OverlayStatus>(OverlayStatus.Off)
    val status: StateFlow<OverlayStatus> = _status.asStateFlow()

    private val state = MutableStateFlow("")
    private val preview = MutableStateFlow("")
    private val server = OverlayServer(state, preview, port)
    private val retry = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    /** Held by a run until its last step, so its end never stops the server of a later one. */
    private val running = Mutex()

    /** Follows the setting from now until [stop]; does nothing while it already does. */
    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            running.withLock {
                settings.map { it.overlay.enabled }.distinctUntilChanged().collectLatest { on -> if (on) serve() }
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        server.stop() // at once: the job may not get to run any more when the app exits
    }

    /** Tries a port that was taken again at once. */
    fun retry() {
        retry.trySend(Unit)
    }

    /** Serves the page until cancelled. */
    private suspend fun serve(): Unit = coroutineScope {
        val words = words()
        launch(computeDispatcher) { follow(words) }
        try {
            state.first { it.isNotEmpty() } // the first page that connects finds something to show
            while (!withContext(ioDispatcher) { server.start() }) {
                _status.value = OverlayStatus.PortTaken(port)
                withTimeoutOrNull(PORT_RETRY_MS) { retry.receive() }
            }
            _status.value = OverlayStatus.Running(server.boundPort ?: port)
            awaitCancellation()
        } finally {
            // All of it in here: a cancelled coroutine does not come back from withContext.
            withContext(NonCancellable + ioDispatcher) {
                server.stop()
                state.value = "" // the next time starts with what plays then
                _status.value = OverlayStatus.Off
            }
        }
    }

    /** Keeps [state] and [preview] up to date until cancelled. */
    private suspend fun follow(words: OverlayWords) {
        val content = combine(
            settings.map { it.overlay }.distinctUntilChanged(), nowPlaying, handedOver, queue, queuePlays,
        ) { overlay, now, sent, waiting, plays ->
            { colours: OverlayPalette -> overlayState(overlay, now, sent, waiting.items, plays, colours, words, clock()) }
        }
        combine(content, palettes()) { show, colours -> { show(colours) } }.collectLatest { show ->
            delay(SETTLE_MS)
            while (true) {
                val shown = show()
                preview.value = json(shown.orExample(words))
                state.value = json(shown)
                // Nothing new until then: it takes itself off the page.
                val overAt = shown.song?.overAtEpochMs ?: break
                delay((overAt - clock()).coerceAtLeast(1))
            }
        }
    }

    /** The colours of what plays: the app's own at first, then those of each song's art once they are ready. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun palettes(): Flow<OverlayPalette> = combine(
        nowPlaying.map { now -> now?.takeIf { it.kind == NowPlayingKind.Live }?.track?.albumArtUrl },
        settings.map { it.themeMode },
        ::Pair,
    )
        .distinctUntilChanged()
        .mapLatest { (artUrl, mode) -> paletteOf(artUrl, mode) }
        .onStart { emit(palette(null, settings.value.themeMode)) }

    /** Art that cannot be loaded or read gives the colours of a song without art. */
    private suspend fun paletteOf(artUrl: String?, mode: ThemeMode): OverlayPalette = try {
        palette(artUrl, mode)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        palette(null, mode)
    }

    private fun json(state: OverlayState): String = AppJson.instance.encodeToString(OverlayState.serializer(), state)
}
