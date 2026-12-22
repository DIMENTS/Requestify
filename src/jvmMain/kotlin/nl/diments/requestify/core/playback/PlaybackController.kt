package nl.diments.requestify.core.playback

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.model.isFreeViewerRequest
import nl.diments.requestify.core.queue.PersistedPlayback
import nl.diments.requestify.core.queue.PlayedEntry
import nl.diments.requestify.core.queue.QueuePlace
import nl.diments.requestify.core.queue.QueueStore
import nl.diments.requestify.core.queue.RequestQueue
import nl.diments.requestify.core.spotify.CurrentlyPlaying
import nl.diments.requestify.core.spotify.RecentTrack
import nl.diments.requestify.core.spotify.SpotifyPlayer
import nl.diments.requestify.core.spotify.SpotifyResult

/** How many of Spotify's own upcoming tracks [PlaybackController.upcoming] holds at most. */
const val UPCOMING_LIMIT = 15

/**
 * How long after its end a song still counts as the one playing while nothing new is heard from Spotify. Longer than the
 * longest usual wait for news ([PlaybackConfig.quietPlayingPollMs]), so a song is never over between two answers.
 */
const val SONG_GRACE_MS = 90_000L

enum class NowPlayingKind {
    /** What Spotify reports playing (or paused) right now. */
    Live,

    /** Spotify has nothing active: the last song played, shown paused. */
    LastPlayed,
}

/**
 * What Spotify plays right now, or with [kind] [NowPlayingKind.LastPlayed] the last song it played. [request] is
 * null for the streamer's own music. With [requesterKnown] false (Spotify's own recently played song) it is not
 * known whether the song was a request, so [request] is null and neither a requester nor own music is claimed.
 * [progressMs] is the position at [sampledAtEpochMs] (wall time); [positionAt] tells where it is later.
 */
data class NowPlaying(
    val track: Track,
    val progressMs: Long,
    val isPlaying: Boolean,
    val request: Request?,
    val sampledAtEpochMs: Long,
    val kind: NowPlayingKind = NowPlayingKind.Live,
    val requesterKnown: Boolean = true,
) {
    /**
     * The position at [nowEpochMs], within the track: it runs on from [progressMs] while playing and stays put
     * while paused.
     */
    fun positionAt(nowEpochMs: Long): Long {
        val sinceSampleMs = if (isPlaying) nowEpochMs - sampledAtEpochMs else 0
        return (progressMs + sinceSampleMs).coerceIn(0, track.durationMs.coerceAtLeast(0))
    }

    /** True when it must have ended by [nowEpochMs], unless somebody paused it or went back in it since. */
    fun isOver(nowEpochMs: Long): Boolean = isPlaying && positionAt(nowEpochMs) >= track.durationMs

    /**
     * True when it must have ended [SONG_GRACE_MS] or longer before [nowEpochMs], and nothing was heard from Spotify since:
     * something else plays by then.
     */
    fun isLongOver(nowEpochMs: Long): Boolean =
        isPlaying && nowEpochMs - sampledAtEpochMs - (track.durationMs - progressMs).coerceAtLeast(0) >= SONG_GRACE_MS
}

sealed interface SpotifyHealth {
    data object Ok : SpotifyHealth
    data object NothingPlaying : SpotifyHealth
    data object NoActiveDevice : SpotifyHealth

    /** The saved login stopped working: log in again. */
    data object LoginNeeded : SpotifyHealth

    /** Spotify was never connected (or was logged out). */
    data object LoggedOut : SpotifyHealth
    data object PremiumRequired : SpotifyHealth

    /** Spotify asked to wait. [quota]: for hours rather than seconds, perhaps; [detail] says why, for the Log. */
    data class RateLimited(val untilEpochMs: Long, val quota: Boolean = false, val detail: String? = null) : SpotifyHealth
    data class Unreachable(val message: String) : SpotifyHealth
}

/**
 * Owns the request queue and hands its head to Spotify shortly before the current track ends. With an
 * empty queue or closed requests (not in their last round) nothing is handed over, so Spotify keeps playing the streamer's own music.
 *
 * Two locks, always taken in this order. [spotifyMutex] lets one Spotify sequence (a tick, [skip] or the
 * command of [togglePause]) run at a time and is held across its network calls. [stateMutex] guards all state
 * and every save; it is held only for in-memory work and the save, never across a Spotify call, so queue edits
 * and play/pause show (and edits are saved) at once even while Spotify is slow. A Spotify answer is applied to
 * the state as it is by then.
 * A failed Spotify call never drops a request: it stays where it was and the next tick tries again.
 *
 * Nothing is handed over or saved before the saved state has been read. While it cannot be read ([loadError]),
 * edits wait in order and are applied on top of it once a later tick or edit reads it; [submit], [removeMatching] and
 * [clearFreeRequests] wait for it themselves, as they answer with what they did.
 *
 * Spotify limits the calls an app may make, so it is polled no more than needed ([PollPace]), and least while nobody
 * needs to know what plays: not [engaged], and no request queued, handed over or playing. A change, a button,
 * [engaged] and [lookAgain] wake the loop.
 *
 * Besides the polls, Spotify's queue ([upcoming]) and its recently played songs are read only when something
 * changed or a while has passed, never on every poll. None of these reads ever changes [health], but when Spotify
 * asks to wait after one, the next poll waits as it does after any other call (unless only that read's quota is used up).
 *
 * Spotify's Web API only reaches its active device, and Spotify lets a device go when it has not played for a
 * while (or was just opened). So while nothing is active, the first device Spotify lists is made active, without
 * playing: at once, also at startup, and again ever less often ([PlaybackConfig.deviceCheckMs]) until one is. Only when no
 * device takes commands does [health] say so ([SpotifyHealth.NoActiveDevice]).
 */
class PlaybackController(
    private val player: SpotifyPlayer,
    private val store: QueueStore,
    /** Whether the queue may go to Spotify: requests are open, or it is their last round. */
    private val requestsOpen: StateFlow<Boolean>,
    private val paidPriority: () -> Boolean,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val config: PlaybackConfig = PlaybackConfig(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Somebody needs to know what plays: the window is shown or the stream is live. */
    private val engaged: StateFlow<Boolean> = MutableStateFlow(true),
    /**
     * Whether the blacklist keeps this request out by now: one that comes back from Spotify does not go there again then
     * ([blockedReturns]). Asked under the queue's lock, so it answers at once.
     */
    private val isBlocked: (Request) -> Boolean = { false },
) {
    private val _queue = MutableStateFlow(RequestQueue())
    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
    private val _history = MutableStateFlow<List<PlayedEntry>>(emptyList())
    private val _health = MutableStateFlow<SpotifyHealth>(SpotifyHealth.NothingPlaying)
    private val _persistError = MutableStateFlow<String?>(null)
    private val _loadError = MutableStateFlow<String?>(null)
    private val _handedOver = MutableStateFlow<Request?>(null)
    private val _handedOverOutOfSight = MutableStateFlow(false)
    private val _stuck = MutableStateFlow<Request?>(null)
    private val _blockedReturns = MutableStateFlow<Set<String>>(emptySet())
    private val _upcoming = MutableStateFlow<List<Track>>(emptyList())

    /** The last played song and Spotify's recently played one. Guarded by [stateMutex]. */
    private val lastPlayedBook = LastPlayedBook(config, clock)

    /** When Spotify's queue is read, and what of it is shown. Guarded by [spotifyMutex]. */
    private val upcomingBook = UpcomingBook(config, clock)

    /** Whether Spotify still has [handedOver] behind the songs it lists. Guarded by [spotifyMutex]. */
    private val queueEnd = QueueEndBook(config, clock)

    /** When Spotify's devices are read while nothing is active, and which is made active. Guarded by [spotifyMutex]. */
    private val deviceBook = DeviceBook(config, clock)

    /** When Spotify is polled. Guarded by [spotifyMutex]. */
    private val pace = PollPace(config, clock)

    val queue: StateFlow<RequestQueue> = _queue.asStateFlow()

    /**
     * What Spotify plays now. While it has nothing active (and before its first answer), the newer of the saved
     * last played song and Spotify's own recently played one (the saved one when both are the same song), as
     * [NowPlayingKind.LastPlayed].
     */
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

    /** The request in Spotify's queue that has not started yet: it is in neither [queue] nor [nowPlaying]. */
    val handedOver: StateFlow<Request?> = _handedOver.asStateFlow()

    /**
     * Spotify does not list [handedOver]: it is behind more songs than Spotify lists, or Spotify dropped it. That can last,
     * and nothing else is handed over meanwhile, so only then [remove] takes it out.
     */
    val handedOverOutOfSight: StateFlow<Boolean> = _handedOverOutOfSight.asStateFlow()

    /**
     * [handedOver], once Spotify took it twice and still does not list it after ten songs: it will not play, or only after
     * more of the streamer's own songs. It stays while no other request waits for it, as it may still show up. Once one does
     * ([awaitInTheWay]), somebody who kept this one elsewhere can [giveUp] on it.
     */
    val stuck: StateFlow<Request?> = _stuck.asStateFlow()

    /**
     * The requests (ids) that were blocked while Spotify had them, and that came back to the queue as Spotify did not play
     * them. As long as they are blocked they do not go to Spotify again, and the ones behind them go first: somebody has to
     * take them out. An id stays here when its request leaves.
     */
    val blockedReturns: StateFlow<Set<String>> = _blockedReturns.asStateFlow()

    /**
     * What Spotify itself plays after [handedOver] (which is left out), each track once, at most [UPCOMING_LIMIT].
     * Empty while nothing is active. A failed read keeps the last list.
     */
    val upcoming: StateFlow<List<Track>> = _upcoming.asStateFlow()

    /**
     * The login lacks the permission to read Spotify's recently played songs: only the saved last played song is
     * shown until the streamer logs in again ([onLoginChanged]).
     */
    val needsExtraPermission: StateFlow<Boolean> = lastPlayedBook.needsExtraPermission

    /** Newest first, what [QueueStore.kept] keeps. */
    val history: StateFlow<List<PlayedEntry>> = _history.asStateFlow()
    val health: StateFlow<SpotifyHealth> = _health.asStateFlow()

    /**
     * Why the last save failed, or null when everything is saved. A failed save is retried by the next change or
     * tick.
     */
    val persistError: StateFlow<String?> = _persistError.asStateFlow()

    /**
     * Why the saved state could not be read, or null once it is loaded. Until then nothing is handed over or
     * saved; the next tick or edit tries again.
     */
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    private val _events = MutableSharedFlow<RequestEvent>(extraBufferCapacity = Channel.UNLIMITED)

    /**
     * Requests that started playing or were removed from the queue, in order, each once its change is saved: while
     * saving fails they wait for the save that succeeds, so nothing acts on a change a restart would undo. Without
     * replay: a collector sees what is emitted after it subscribed, and a slow one misses nothing.
     */
    val events: SharedFlow<RequestEvent> = _events.asSharedFlow()

    private val spotifyMutex = Mutex()
    private val stateMutex = Mutex()

    // Guarded by [stateMutex], like every write to the state flows above. Only holders of [spotifyMutex]
    // change [handedOver], [playing] and [lastItemId] (after the first load), so they stay put during a sequence;
    // but a [remove] can clear a [handedOver] that is out of sight at any moment.
    private var loaded = false
    private var playing: Request? = null
    private var lastSaved: PersistedPlayback? = null

    /** What the last settled poll found playing: a track, a local file or a podcast episode. [snapshot] reads it unlocked. */
    @Volatile private var lastItemId: String? = null

    /** The last poll got no answer, or could not be settled: what is shown is older. [snapshot] reads it unlocked. */
    @Volatile private var pollFailed = false

    /** When [handedOver] went to Spotify (wall time); set and cleared with it, and saved with it. */
    private var handedOverAt: Long? = null

    /**
     * [handedOver] was there when [clearFreeRequests] cleared: when Spotify does not play it after all, it leaves instead of
     * going back to the queue ([leaveCleared]). Cleared and saved with it. Guarded by [stateMutex].
     */
    private var handedOverCleared = false

    /** The pause or resume Spotify has not confirmed yet. Guarded by [stateMutex]; never saved. */
    private var playIntent: PlayIntent? = null

    /**
     * A command was refused for lack of an active device, and since then Spotify has neither played nor taken a
     * command. Guarded by [stateMutex]; never saved.
     */
    private var commandFoundNoDevice = false

    /**
     * Spotify's quota for adding to its queue is used up until then: [health] says so meanwhile, not only when a request
     * would go. Guarded by [stateMutex]; never saved.
     */
    private var handOverHeld: SpotifyHealth.RateLimited? = null

    /** The last skip Spotify took. Guarded by [spotifyMutex]. */
    private var skipped: Skipped? = null

    /** Spotify had something active at the last poll it answered. Guarded by [spotifyMutex]. */
    private var wasActive = false

    /** Edits made before the saved state could be read, in order. Guarded by [stateMutex]. */
    private val waitingEdits = mutableListOf<() -> Unit>()

    /** Events of changes not saved yet, in order; [persistAndEmit] sends them. Guarded by [stateMutex]. */
    private val unsentEvents = mutableListOf<RequestEvent>()

    /**
     * The head being handed over: from the state section that picks it until the one that applies Spotify's answer
     * ([handOver]). It is still queued, but for removals it counts as handed over already: [removeMatching] does not
     * offer it to its pick, and a [remove] of it is only remembered. When Spotify took it, it is handed over and the
     * removal is dropped (nothing can be pulled back from Spotify's queue), without [RequestEvent.Removed]; when
     * Spotify refused, it stays queued, or is removed now when a removal was remembered. So a request is never both
     * removed and started. Only holders of [spotifyMutex] set it. Guarded by [stateMutex].
     */
    private var handingOver: HandingOver? = null

    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Like [wake], but also ends a wait Spotify asked for. */
    private val urgentWake = Channel<Unit>(Channel.CONFLATED)

    /** Somebody needs to know again since the last tick. */
    private val lookAgainAsked = AtomicBoolean(false)

    @Volatile private var polledAtMs: Long? = null
    private var loop: Job? = null

    /** Starts polling Spotify; does nothing when the loop already runs. */
    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            launch { requestsOpen.drop(1).collect { open -> if (open) askToLookAgain() } }
            launch { engaged.drop(1).collect { if (it) askToLookAgain() } }
            while (true) awaitNext(tickSafely())
        }
    }

    /**
     * Waits for [next], or until woken. In stretches: a wait of hours must end when the wall clock says so (the PC
     * slept meanwhile), or when that clock was set back, and a failed save is tried again meanwhile.
     */
    @OptIn(ExperimentalCoroutinesApi::class) // onTimeout: a wake-up at the very moment a stretch ends is not lost
    private suspend fun awaitNext(next: NextTick) {
        var left = next.afterMs
        var deaf = next.deafMs
        while (left > 0) {
            val longest = if (_persistError.value != null) config.retryMs else WAIT_STRETCH_MS
            val stretch = minOf(left, longest, if (deaf > 0) deaf else left)
            val from = clock()
            val woken = select {
                urgentWake.onReceive { true }
                if (deaf <= 0) wake.onReceive { true }
                onTimeout(stretch) { false }
            }
            val now = clock()
            if (woken || now < from) return
            val passed = maxOf(stretch, now - from)
            left -= passed
            deaf -= passed
            if (left > 0 && _persistError.value != null) syncState()
        }
    }

    /** The streamer looks at Requestify (again): asks Spotify at once, unless it was asked a moment ago. */
    fun lookAgain() {
        val polledAt = polledAtMs
        if (polledAt == null || clock() - polledAt !in 0 until config.lookAgainGapMs) askToLookAgain()
    }

    private fun askToLookAgain() {
        lookAgainAsked.set(true)
        wake.trySend(Unit)
    }

    /** The login is another one, or gone: asks Spotify at once, also while it asked to wait. */
    fun pollNow() {
        lookAgainAsked.set(true)
        urgentWake.trySend(Unit)
    }

    /**
     * Stops polling. Every accepted change has been saved or is being saved; when the app exits right after, a
     * save still in flight can be cut off. The atomic write keeps the previous file then, so at most the last
     * change is lost.
     */
    fun stop() {
        loop?.cancel()
        loop = null
    }

    /**
     * Adds [request] unless a request with its id is already queued, handed over or playing, or it waits already
     * ([waits]). One that is queued keeps its place, and is past the rules from now on when [request] is.
     */
    fun enqueue(request: Request) {
        change {
            if (!isKnown(request.id) && !waits(request)) {
                _queue.value = _queue.value.add(request, paidPriority())
                askToLookAgain()
            } else if (request.rulesWaived) {
                _queue.value = _queue.value.waiveRules(request.origin)
            }
        }
    }

    /**
     * Returns once the state as of this call is saved in queue.json: while saving fails ([persistError]) it tries again
     * every [SAVE_RETRY_MS]. A source that marks something as handled (a donation cursor) waits for this first. Before
     * the saved state is loaded it returns at once: changes made meanwhile wait for the load and are saved with it, so
     * this call does not cover them.
     */
    suspend fun awaitSaved() {
        while (true) {
            val saved = stateMutex.withLock {
                if (!loaded) return@withLock true
                persistAndEmit()
                _persistError.value == null
            }
            if (saved) return
            delay(SAVE_RETRY_MS)
        }
    }

    /**
     * Adds [request] when [decide], given the state as it is now, returns no reason against it. Deciding and adding
     * are one step under [stateMutex], so two requests at once can never both pass a limit. A request whose id is
     * already queued, handed over or playing is not added again, nor decided on: it is accepted where it is. Waits
     * until the saved state is loaded.
     *
     * A caller cancelled while the request is being added and saved can get a [CancellationException] although the
     * request was added and saved: once [decide] accepted it, the addition stands.
     */
    suspend fun submit(request: Request, decide: (PlaybackSnapshot) -> RejectReason?): SubmitOutcome {
        awaitLoaded()
        return withState {
            if (!isKnown(request.id)) {
                decide(stateSnapshot())?.let { return@withState SubmitOutcome.Rejected(it) }
                _queue.value = _queue.value.add(request, paidPriority())
                askToLookAgain() // under the lock, like [syncLocked]
            }
            whereIs(request.id)
        }
    }

    /**
     * Takes the request with [id] out of the queue; one playing stays, and one handed over too unless Spotify does not
     * list it ([handedOverOutOfSight]): then the next request can go, though Spotify may still play this one some day.
     * [RequestEvent.Removed] tells [why]. While it is being handed over ([handingOver]) the removal waits for Spotify's
     * answer: when Spotify took it, it stays handed over and nothing is removed. [onRemoved] hears of it as soon as it is
     * out, before that is saved, with what [putBack] needs; it must return at once.
     */
    fun remove(id: String, why: RemoveReason = RemoveReason.Streamer, onRemoved: (RemovedRequest) -> Unit = {}) {
        change {
            val removal = Removal(why, onRemoved)
            val sending = handingOver
            val sent = _handedOver.value
            when {
                sending != null && sending.request.id == id -> {
                    if (sending.removal == null) sending.removal = removal // the first removal asked for counts
                }
                sent != null && sent.id == id && _handedOverOutOfSight.value -> {
                    clearHandedOver()
                    removed(sent, place = null, removal)
                }
                else -> removeQueued(id, removal)
            }
        }
    }

    /**
     * Puts [request] in the queue: in [place], or first without one. Does nothing when it waits already ([waits]). One that
     * plays right now can wait to play again.
     */
    fun putBack(request: Request, place: QueuePlace?) {
        change {
            if (!waits(request)) {
                val queue = _queue.value
                _queue.value = if (place == null) queue.addFirst(request) else queue.putBack(request, place, paidPriority())
                askToLookAgain()
            }
        }
    }

    /**
     * Waits until another request could go to Spotify if the [stuck] one with [id] made way: then true. False as soon as that
     * is not stuck any more.
     */
    suspend fun awaitInTheWay(id: String): Boolean = combine(stuck, queue, requestsOpen) { stuck, queue, open ->
        if (stuck?.id != id) false else true.takeIf { nextWaits(queue, open) }
    }.filterNotNull().first()

    private fun nextWaits(queue: RequestQueue = _queue.value, open: Boolean = requestsOpen.value): Boolean =
        open && firstThatMayGo(queue) != null

    /** The head, but for the [blockedReturns]. */
    private fun firstThatMayGo(queue: RequestQueue = _queue.value): Request? =
        queue.items.firstOrNull { it.id !in _blockedReturns.value || !isBlocked(it) }

    /**
     * Takes the [stuck] request with [id] out for [RemoveReason.NotPlayed], so the next one goes to Spotify. False when it
     * is not in the way of another one any more ([awaitInTheWay]), or when [agreed], asked last and under the queue's lock,
     * says no: then nothing changes.
     */
    suspend fun giveUp(id: String, agreed: () -> Boolean): Boolean {
        awaitLoaded()
        return withState {
            val request = _stuck.value?.takeIf { it.id == id && nextWaits() && agreed() } ?: return@withState false
            clearHandedOver()
            unsentEvents += RequestEvent.Removed(request, RemoveReason.NotPlayed)
            wake.trySend(Unit) // under the lock, like [syncLocked]
            true
        }
    }

    /**
     * The end-of-stream clear: the free viewer requests leave for [RemoveReason.StreamEnded]. The one Spotify has leaves at
     * once when Spotify does not list it ([handedOverOutOfSight]). Otherwise it may still play, so it stays, but it does not
     * come back to the queue for the next stream: it leaves as soon as Spotify turns out not to have it. Waits until the
     * saved state is loaded.
     */
    suspend fun clearFreeRequests() {
        awaitLoaded()
        withState {
            handingOver?.let { it.cleared = it.request.isFreeViewerRequest }
            val sent = _handedOver.value?.takeIf { it.isFreeViewerRequest }
            if (sent != null) {
                handedOverCleared = true
                if (_handedOverOutOfSight.value) leaveCleared(sent)
            }
            takeOut(RemoveReason.StreamEnded) { queued -> queued.filter(Request::isFreeViewerRequest) }
            wake.trySend(Unit) // under the lock, like [syncLocked]
        }
    }

    /** [sent], the handed-over request, does not play and the stream it was for is over. Caller holds [stateMutex]. */
    private fun leaveCleared(sent: Request) {
        clearHandedOver()
        unsentEvents += RequestEvent.Removed(sent, RemoveReason.StreamEnded)
    }

    /**
     * Takes the queued requests that [pick] chooses from the queue out of it in one step, and returns them in queue
     * order. Picks that are not queued (handed over, playing or unknown) are left alone, and the request being
     * handed over ([handingOver]) is not offered to [pick]: it counts as handed over. Each removed request gets a
     * [RequestEvent.Removed] for [why]. Waits until the saved state is loaded.
     */
    suspend fun removeMatching(why: RemoveReason, pick: (List<Request>) -> List<Request>): List<Request> {
        awaitLoaded()
        return withState {
            takeOut(why, pick).also { if (it.isNotEmpty()) wake.trySend(Unit) } // under the lock, like [syncLocked]
        }
    }

    /** What [removeMatching] does. Caller holds [stateMutex]. */
    private fun takeOut(why: RemoveReason, pick: (List<Request>) -> List<Request>): List<Request> {
        val offered = _queue.value.items.filter { it.id != handingOver?.request?.id }
        val picked = pick(offered).mapTo(HashSet()) { it.id }
        val removed = offered.filter { it.id in picked }
        if (removed.isNotEmpty()) {
            val removedIds = removed.mapTo(HashSet()) { it.id } // never the one being handed over
            _queue.value = RequestQueue(_queue.value.items.filterNot { it.id in removedIds })
            removed.forEach { unsentEvents += RequestEvent.Removed(it, why) }
        }
        return removed
    }

    /**
     * The state as shown, for `!song` and `!queue`, read without the lock. [PlaybackSnapshot.playing] is the request
     * of [nowPlaying], so it can lag a poll behind the request that plays, and while Spotify has nothing active it is
     * the request of the [NowPlayingKind.LastPlayed] card.
     */
    fun snapshot(): PlaybackSnapshot {
        val now = _nowPlaying.value
        return snapshotWith(playing = now?.request, now)
    }

    /**
     * The state as [submit]'s rules see it, once the saved state is loaded (it waits for that, and reads it when
     * nothing did yet): unlike [snapshot], [PlaybackSnapshot.playing] is the request playing now, also before the
     * first poll. For settling what happened to requests while nobody was listening.
     */
    suspend fun loadedSnapshot(): PlaybackSnapshot {
        awaitLoaded()
        return withState { stateSnapshot() }
    }

    fun move(id: String, toIndex: Int) {
        change { _queue.value = _queue.value.move(id, toIndex) }
    }

    /** Caller holds [stateMutex]. */
    private fun isKnown(id: String): Boolean =
        _queue.value.items.any { it.hasId(id) } || _handedOver.value?.hasId(id) == true || playing?.hasId(id) == true

    /**
     * [request] waits in the queue or with Spotify, also under the id it came in under or another one it was put back under
     * ([Request.origin]): however often it is asked for, it waits once. Caller holds [stateMutex].
     */
    private fun waits(request: Request): Boolean =
        (_queue.value.items + listOfNotNull(_handedOver.value)).any { it.origin == request.origin }

    /** Takes the queued request with [id] out for [removal]. Caller holds [stateMutex]. */
    private fun removeQueued(id: String, removal: Removal) {
        val request = _queue.value.items.firstOrNull { it.id == id } ?: return
        val place = _queue.value.placeOf(id)
        _queue.value = _queue.value.remove(id)
        removed(request, place, removal)
    }

    /** [request] is out, for [removal]. Caller holds [stateMutex]. */
    private fun removed(request: Request, place: QueuePlace?, removal: Removal) {
        unsentEvents += RequestEvent.Removed(request, removal.why)
        removal.onRemoved(RemovedRequest(request, place))
    }

    /** What [decide][submit] sees: the state with the request playing now. Caller holds [stateMutex]. */
    private fun stateSnapshot() = snapshotWith(playing, _nowPlaying.value)

    private fun snapshotWith(playing: Request?, now: NowPlaying?) = PlaybackSnapshot(
        queue = _queue.value.items,
        handedOver = _handedOver.value,
        playing = playing,
        history = _history.value,
        nowPlaying = now,
        queuePlays = requestsOpen.value && spotifyTakesRequests(),
        namelessPlays = now == null && lastItemId != null,
        handedOverOutOfSight = _handedOverOutOfSight.value,
        pollFailed = pollFailed,
    )

    /** Not while a quota is used up or the login does not work: that lasts, for hours perhaps. */
    private fun spotifyTakesRequests(): Boolean = when (val health = _health.value) {
        is SpotifyHealth.RateLimited -> !health.quota
        SpotifyHealth.LoginNeeded, SpotifyHealth.LoggedOut, SpotifyHealth.PremiumRequired -> false
        else -> true
    }

    /**
     * Where the known request with [id] is, and about how long until it plays ([PlaybackSnapshot.waitMs]). Caller
     * holds [stateMutex].
     */
    private fun whereIs(id: String): SubmitOutcome.Accepted {
        if (playing?.hasId(id) == true) return SubmitOutcome.Accepted(0, 0)
        val state = stateSnapshot()
        if (state.handedOver?.hasId(id) == true) return SubmitOutcome.Accepted(0, state.restOfTrackMs(clock()))
        val index = state.queue.indexOfFirst { it.hasId(id) }
        check(index >= 0) { "request $id is not known" }
        return SubmitOutcome.Accepted(index + 1, state.waitMs(index, clock()))
    }

    /**
     * Hands the next request over first (when it may go), so it starts right away, then skips. A handed-over request
     * that started since the last poll is the one that is skipped ([trackToSkip]). While the saved queue cannot be read
     * nothing is handed over, but the skip still happens. A refusal shows in [health].
     */
    suspend fun skip() {
        spotifyMutex.withLock { skipLocked(trackToSkip()) }
    }

    /**
     * [skip], but only while [trackId] is still the track playing: a block that took a moment never skips the song after
     * it. The last poll can be a while ago, so Spotify is asked (when it does not answer, that poll decides, until the song
     * must be over); right after a skip it can still report the song from before it, so that one is not skipped again. True
     * when Spotify skipped it.
     *
     * [byVotes] it takes more, as votes never cut off another song, which somebody may have paid for: without Spotify's
     * own answer nothing is skipped, nor when the song ends in a moment anyway. A paused song is left alone as well: a
     * skip would start the music again.
     */
    suspend fun skipIfPlaying(trackId: String, byVotes: Boolean = false): Boolean = spotifyMutex.withLock {
        if (liveTrackId() != trackId || skipped?.isFor(trackId) == true) return@withLock false
        if (byVotes && _nowPlaying.value?.isPlaying != true) return@withLock false
        val now = player.currentlyPlaying()
        if (now is SpotifyResult.Ok) {
            val plays = now.value?.takeIf { it.track?.id == trackId && (it.isPlaying || !byVotes) }
            if (plays == null) {
                wake.trySend(Unit) // what is shown is out of date
                return@withLock false
            }
            if (byVotes && (plays.durationMs ?: 0) - plays.progressMs < VOTED_SKIP_MIN_LEFT_MS) return@withLock false
        } else if (byVotes || _nowPlaying.value?.isOver(clock()) == true) {
            return@withLock false
        }
        skipLocked(trackId)
    }

    /**
     * A moderator's `!skip`: [skip] of what plays now, a song (which it names), a local file or a podcast. The last poll can
     * be a while ago, so Spotify is asked. When it does not answer it skips all the same, as the Next button does: the
     * moderator hears that something plays. Within [CHAT_SKIP_GAP_MS] of a skip from anyone it does nothing: the stream
     * runs behind, so nobody heard the next song yet, and it was for the one that is over (two moderators at once, or one
     * of them and the Next button).
     */
    suspend fun skipFromChat(): ChatSkip = spotifyMutex.withLock {
        if (skipped?.isWithin(CHAT_SKIP_GAP_MS) == true) return@withLock ChatSkip.AlreadySkipped
        val shown = liveItemId()
        val now = player.currentlyPlaying()
        val itemId = if (now is SpotifyResult.Ok) now.value?.itemId else shown
        val track = when {
            now is SpotifyResult.Ok -> now.value?.track
            _nowPlaying.value?.isLongOver(clock()) == true -> null // another one plays by now
            else -> liveTrack()
        }
        if (now is SpotifyResult.Ok && itemId == null) {
            if (shown != null) wake.trySend(Unit) // what is shown is out of date
            return@withLock ChatSkip.NothingPlays
        }
        if (syncState()) settleStarted(itemId)
        if (skipLocked(itemId)) ChatSkip.Skipped(track) else ChatSkip.Refused
    }

    /**
     * True within [CHAT_SKIP_GAP_MS] of a skip from anyone. The stream runs behind, so what chat says about "this song"
     * then was meant for the one that is over ([skipFromChat]). Waits for a skip that is under way.
     */
    suspend fun justSkipped(): Boolean = spotifyMutex.withLock { skipped?.isWithin(CHAT_SKIP_GAP_MS) == true }

    /**
     * What a skip ends now. While a request is handed over Spotify is asked: when it started since the last poll it is
     * settled as started, so it does not count as gone (and come back to the queue) once it is skipped, and the next
     * request can go. Right after a skip Spotify can still report the song from before it: then it is asked again,
     * [SKIP_ASKS_AGAIN] times at most. When it does not answer, or keeps reporting that song, the last poll decides.
     * Caller holds [spotifyMutex].
     */
    private suspend fun trackToSkip(): String? {
        if (!syncState() || _handedOver.value == null) return liveItemId()
        var now = player.currentlyPlaying()
        var again = SKIP_ASKS_AGAIN
        while (again-- > 0 && reportsSkipped(now)) {
            delay(config.settlePollMs)
            now = player.currentlyPlaying()
        }
        if (now !is SpotifyResult.Ok) return liveItemId()
        return now.value?.itemId.also { settleStarted(it) }
    }

    /** [itemId] plays: when it is the handed-over request, that started since the last poll. Caller holds [spotifyMutex]. */
    private suspend fun settleStarted(itemId: String?) = withState {
        val started = itemId != null && itemId != lastItemId && itemId == _handedOver.value?.track?.id
        if (started) settleTrackChange(itemId, spotifyQueue = null, playedSince = null)
    }

    /** Spotify is a moment behind: it still reports the song that was just skipped. Caller holds [spotifyMutex]. */
    private fun reportsSkipped(now: SpotifyResult<CurrentlyPlaying?>): Boolean {
        val itemId = (now as? SpotifyResult.Ok)?.value?.itemId ?: return false
        return skipped?.isFor(itemId) == true
    }

    /** Skips [trackId], the track that plays. True when Spotify took it. Caller holds [spotifyMutex]. */
    private suspend fun skipLocked(trackId: String?): Boolean {
        val head = if (syncState()) withState { pickForHandOver(trackId) } else null
        if (head != null) {
            val result = handOver(head)
            if (result !is SpotifyResult.Ok) withState { _health.value = healthOf(result) }
        }
        val result = player.skipNext()
        stateMutex.withLock { commandAnswered(result) }
        if (result is SpotifyResult.Ok) {
            pace.commandTaken(trackId)
            skipped = Skipped(trackId, clock())
        }
        upcomingBook.markStale()
        wake.trySend(Unit)
        return result is SpotifyResult.Ok
    }

    /**
     * Spotify's own previous: a first press restarts the song when it is a few seconds in, a second one goes back.
     * A request that was playing goes to history as on any track change; nothing is queued again, and the
     * handed-over request stays next in Spotify's queue. A refusal shows in [health].
     */
    suspend fun previous() {
        spotifyMutex.withLock {
            skipped = null // it may bring the skipped song back
            val result = player.skipPrevious()
            stateMutex.withLock { commandAnswered(result) }
            if (result is SpotifyResult.Ok) pace.commandTaken(liveTrackId())
            upcomingBook.markStale()
            wake.trySend(Unit)
        }
    }

    /** The track the last poll found playing (or paused); null while the last played song is shown. */
    private fun liveTrack(): Track? = _nowPlaying.value?.takeIf { it.kind == NowPlayingKind.Live }?.track

    private fun liveTrackId(): String? = liveTrack()?.id

    /** [liveTrackId], or the local file or podcast episode that plays. Caller holds [spotifyMutex]. */
    private fun liveItemId(): String? = liveTrackId() ?: lastItemId

    /** The Spotify login changed: the permission is checked again by asking for the recently played song. */
    fun onLoginChanged() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            stateMutex.withLock {
                lastPlayedBook.onLoginChanged()
                handOverHeld = null
            }
            pollNow()
        }
    }

    /**
     * Shows paused or playing at once, then tells Spotify. Each call flips what is shown, so quick clicks each
     * count, and their commands reach Spotify in click order. Polls keep showing it until Spotify reports it too
     * (it lags behind a command) or [PlaybackConfig.playIntentSettleMs] has passed. When Spotify refuses, the
     * state flips back and [health] says why. On the last played song it asks Spotify to resume.
     */
    suspend fun togglePause() {
        // Only [nowPlaying] and the intent change here, and neither is saved: no loaded state is needed, and the
        // change shows without waiting for a Spotify sequence in flight.
        val intent = stateMutex.withLock { showToggled() }
        spotifyMutex.withLock {
            // With nothing shown there is nothing to pause: ask Spotify to play.
            val result = if (intent != null && !intent.shown.isPlaying) player.pause() else player.resume()
            stateMutex.withLock {
                if (result !is SpotifyResult.Ok) refused(intent)
                commandAnswered(result)
            }
            // With nothing shown there is no intent to confirm, but something may play in a moment.
            if (intent == null && result is SpotifyResult.Ok) pace.commandTaken(null)
            wake.trySend(Unit)
        }
    }

    /**
     * Shows [nowPlaying] flipped between paused and playing, from where it is now, and keeps that as the intent
     * Spotify has to confirm. Null when nothing is shown. Caller holds [stateMutex].
     */
    private fun showToggled(): PlayIntent? {
        val current = _nowPlaying.value ?: return null
        val now = clock()
        val toggled = current.copy(progressMs = current.positionAt(now), isPlaying = !current.isPlaying, sampledAtEpochMs = now)
        _nowPlaying.value = toggled
        return PlayIntent(toggled, untilEpochMs = now + config.playIntentSettleMs).also { playIntent = it }
    }

    /**
     * Spotify did not take [intent]'s command: unless a later click or Spotify itself replaced the intent, it
     * ends and the state flips back. Caller holds [stateMutex].
     */
    private fun refused(intent: PlayIntent?) {
        if (intent != null && intent === playIntent) {
            playIntent = null
            val now = clock()
            _nowPlaying.value = _nowPlaying.value?.let {
                it.copy(progressMs = it.positionAt(now), isPlaying = !intent.shown.isPlaying, sampledAtEpochMs = now)
            }
        }
    }

    /**
     * Spotify answered a play, pause, skip or previous command; a refusal shows in [health]. With nothing active a
     * poll cannot tell that a device is missing, so after a refusal for that reason [health] keeps saying so until
     * something plays, a command is taken or a device is made active, which the next tick tries at once. Caller holds
     * [spotifyMutex] and [stateMutex].
     */
    private fun commandAnswered(result: SpotifyResult<Unit>) {
        when (result) {
            is SpotifyResult.Ok -> commandFoundNoDevice = false
            SpotifyResult.NoActiveDevice -> {
                commandFoundNoDevice = true
                deviceBook.markStale()
            }
            else -> Unit
        }
        if (result !is SpotifyResult.Ok) _health.value = healthOf(result)
    }

    /**
     * Applies [update], saves it and wakes the loop; before the saved state could be read, the edit waits for it
     * (see [syncLocked]). The coroutine starts undispatched, so edits take the lock in call order and show at once
     * when the lock is free. Once accepted, an edit is applied and saved even if [scope] is cancelled meanwhile.
     */
    private fun change(update: () -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                stateMutex.withLock {
                    waitingEdits += update
                    syncLocked()
                }
            }
        }
    }

    /** [syncLocked] under [stateMutex]. */
    private suspend fun syncState(): Boolean = stateMutex.withLock { syncLocked() }

    /** Reads the saved state if needed, trying again every [PlaybackConfig.retryMs] until it can be read. */
    private suspend fun awaitLoaded() {
        while (!syncState()) delay(config.retryMs)
    }

    /**
     * Reads the saved state the first time, applies the edits that waited for it and saves when the state changed
     * (so it also retries a failed save). False while the saved state cannot be read: nothing is applied or saved
     * then, so the saved file is never replaced by an empty queue. Caller holds [stateMutex].
     */
    private suspend fun syncLocked(): Boolean {
        if (!loaded && !load()) return false
        if (waitingEdits.isNotEmpty()) {
            val edits = waitingEdits.toList()
            waitingEdits.clear()
            edits.forEach { it() }
            wake.trySend(Unit) // under the lock, so a tick that reads the queue after this drains it
        }
        persistAndEmit()
        return true
    }

    /**
     * Runs [block] under [stateMutex] on the loaded state (only after [syncState] returned true), then saves the
     * state if it changed, so every exit also retries a failed save. [block] cannot suspend, so it can never call
     * Spotify while holding the lock.
     */
    private suspend fun <T> withState(block: () -> T): T = stateMutex.withLock {
        check(loaded) { "the saved state is not loaded" }
        try {
            block()
        } finally {
            persistAndEmit()
        }
    }

    private suspend fun tickSafely(): NextTick = spotifyMutex.withLock {
        // Without the saved state nothing can be handed over safely: the next poll tries to read it again.
        if (!syncState()) return@withLock NextTick(config.retryMs)
        if (lookAgainAsked.getAndSet(false)) {
            pace.lookAgain()
            deviceBook.markStale()
        }
        polledAtMs = clock()
        try {
            tick()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // stopped: end the loop. A stray one from a callee: carry on.
            withState { crashed(e) }
        } catch (e: Exception) {
            withState { crashed(e) }
        }
    }

    private fun crashed(e: Exception): NextTick {
        wake.tryReceive() // like [failed]
        pollFailed = true
        _health.value = SpotifyHealth.Unreachable(e.message ?: e::class.simpleName ?: "error")
        return nextTryAfterFailure()
    }

    /**
     * Nobody needs to know what plays: not [engaged], and no request is queued, handed over or playing. With nothing
     * [active] the last two can be left from long ago (the PC was shut down while a request played), so they do not
     * count. Caller holds [stateMutex].
     */
    private fun isQuiet(active: Boolean): Boolean =
        !engaged.value && _queue.value.items.isEmpty() && (!active || (_handedOver.value == null && playing == null))

    /**
     * Spotify calls run between the state sections; health is published once, at the end. The section that
     * picks the head drains [wake]: it sees every change made before it, and a later change wakes the loop again.
     */
    private suspend fun tick(): NextTick {
        val cp = when (val result = player.currentlyPlaying()) {
            is SpotifyResult.Ok -> result.value
            else -> return withState { failed(result) }
        }
        val itemId = cp?.itemId
        val sampledAt = clock()
        wasActive = cp != null
        val quiet = withState { isQuiet(active = cp != null) }
        val queueCheck = if (withState { needsSpotifyQueueCheck(itemId) }) player.userQueueTrackIds() else null
        val spotifyQueue = (queueCheck as? SpotifyResult.Ok)?.value
        // Its quota is used up, for hours perhaps: the song change cannot be settled yet, but the rest goes on.
        val checkHeld = queueCheck is SpotifyResult.RateLimited && queueCheck.quota
        if (queueCheck != null && spotifyQueue == null && !checkHeld) return withState { failed(queueCheck) }
        // The handed-over request left Spotify's queue: its recently played tells whether it played meanwhile.
        val playedSince = spotifyQueue
            ?.let { ids -> withState { playedCheckSince(ids) } }
            ?.let { since -> player.recentlyPlayedSince(since) }
        // Held for a moment only: settled on the next tick, with the answer.
        val unsettled = checkHeld || (playedSince is SpotifyResult.RateLimited && !playedSince.quota)
        val recentAskedUnder = if (cp == null) withState { lastPlayedBook.recentlyPlayedDue(quiet = !engaged.value) } else null
        val recent = recentAskedUnder?.let { player.recentlyPlayed() }
        if (cp != null) deviceBook.reset() // look again as soon as nothing is active
        val connect = if (cp == null && deviceBook.due(quiet = !engaged.value)) connectDevice() else null
        // As it is now, not when Spotify answered: the reads since can have taken a while.
        fun remainingMs(): Long? {
            val atSample = (cp?.durationMs ?: return null) - cp.progressMs
            return if (cp.isPlaying) atSample - (clock() - sampledAt).coerceAtLeast(0) else atSample
        }
        val head = withState {
            wake.tryReceive()
            if (recentAskedUnder != null && recent != null) lastPlayedBook.answeredRecentlyPlayed(recent, recentAskedUnder)
            if (itemId != lastItemId && !unsettled) {
                settleTrackChange(itemId, spotifyQueue, (playedSince as? SpotifyResult.Ok)?.value)
            }
            _nowPlaying.value = lastPlayedBook.show(cp, playing, _nowPlaying.value, ::withPlayIntent)
            pollFailed = false
            if (remainingMs().let { it != null && it <= config.handoverLeadMs }) pickForHandOver(itemId) else null
        }
        val handOverResult = head?.let { handOver(it) }
        if (cp == null) upcomingBook.reset() // read again as soon as something is active
        // After the hand-over, so Spotify's queue already has it.
        val upcoming = if (upcomingBook.due(cp != null && !quiet, itemId, handOverResult, cp?.isPlaying == true)) {
            upcomingBook.markRead(itemId)
            player.userQueue()
        } else {
            null
        }
        return withState {
            if (cp == null) {
                _upcoming.value = emptyList()
            } else {
                commandFoundNoDevice = false
                if (upcoming is SpotifyResult.Ok) showUpcoming(upcoming.value)
            }
            if (connect?.madeActive == true) commandFoundNoDevice = false
            if (handOverResult != null) handOverHeld = healthOf(handOverResult) as? SpotifyHealth.RateLimited
            val held = handOverHeld?.takeIf { it.quota && clock() < it.untilEpochMs }
            _health.value = when {
                handOverResult != null && handOverResult !is SpotifyResult.Ok -> healthOf(handOverResult)
                checkHeld -> healthOf(queueCheck)
                held != null -> held
                cp == null && (commandFoundNoDevice || deviceBook.noDevice) -> SpotifyHealth.NoActiveDevice
                cp == null -> SpotifyHealth.NothingPlaying
                else -> SpotifyHealth.Ok
            }
            val refused = handOverResult != null && handOverResult !is SpotifyResult.Ok
            val handOverWaits = handOverCandidate(itemId) != null
            // The reads took so long that its moment came after it was decided on.
            val handOverLate = head == null && handOverWaits && cp?.isPlaying == true &&
                remainingMs().let { it != null && it <= config.handoverLeadMs }
            val paceMs = pace.next(
                Polled(
                    active = cp != null,
                    trackId = itemId,
                    isPlaying = cp?.isPlaying == true,
                    remainingMs = remainingMs(),
                    handOverWaits = handOverWaits,
                    // A held call is answered at once, without a try: no reason to hurry.
                    handOverRefused = refused && handOverResult !is SpotifyResult.RateLimited,
                    // Spotify's confirmation of a pause or resume, or what the device has.
                    settling = playIntent != null || connect?.madeActive == true || handOverLate,
                    quiet = isQuiet(active = cp != null),
                ),
            )
            // Somebody needs to know since this tick began: what it asked for was for nobody.
            val pollMs = if (lookAgainAsked.get()) minOf(paceMs, config.settlePollMs) else paceMs
            // Spotify asked to wait, also when only an extra read was refused: no sooner than it said, nor than usual.
            // A quota used up is that call's alone: it is held by itself.
            val limited = listOf(handOverResult, upcoming, recent, playedSince, connect?.result)
                .firstNotNullOfOrNull { (it as? SpotifyResult.RateLimited)?.takeUnless(SpotifyResult.RateLimited::quota) }
            if (limited == null) return@withState NextTick(pollMs)
            val asked = retryAfterMs(limited)
            NextTick(maxOf(asked, pollMs), deafMs = asked)
        }
    }

    /** Spotify's queue holds [tracks]. Caller holds [spotifyMutex] and [stateMutex]. */
    private fun showUpcoming(tracks: List<Track>) {
        val sent = _handedOver.value
        _upcoming.value = upcomingBook.from(tracks, sent)
        if (sent != null) {
            if (queueEnd.listed(tracks.map { it.id }, sent.track.id)) upcomingBook.markStale()
            showWhetherInSight(sent)
        }
    }

    /**
     * What [queueEnd] knows of [sent], the request that is handed over. Out of sight after the clear, it leaves. Caller holds
     * [spotifyMutex] and [stateMutex].
     */
    private fun showWhetherInSight(sent: Request) {
        if (handedOverCleared && queueEnd.outOfSight) return leaveCleared(sent)
        _handedOverOutOfSight.value = queueEnd.outOfSight
        _stuck.value = sent.takeIf { queueEnd.stuck }
    }

    /**
     * Spotify has nothing active, so it would refuse every request and command: reads its devices and, unless one is
     * active already, makes the first that takes commands active, wherever Spotify runs on it. Nothing starts
     * playing there. A refusal changes nothing and is tried again at the next read. Caller holds [spotifyMutex].
     */
    private suspend fun connectDevice(): DeviceConnect {
        deviceBook.markRead()
        val devices = player.devices()
        val id = (devices as? SpotifyResult.Ok)?.value?.let(deviceBook::pick)
            ?: return DeviceConnect(devices, madeActive = false)
        val transferred = player.transferPlayback(id)
        return DeviceConnect(transferred, madeActive = transferred is SpotifyResult.Ok)
    }

    /**
     * What to show for a poll. Right after a pause or resume Spotify can still report the state from before it, so
     * while it reports the opposite of [playIntent] for the same track, and the intent has not expired, the intent
     * is shown: a pause stays frozen where it was, a resume runs on from when it was clicked. A resume of the last
     * played song is shown too while Spotify still reports nothing active. Otherwise the intent ends and Spotify
     * is trusted again. Caller holds [stateMutex].
     */
    private fun withPlayIntent(polled: NowPlaying?): NowPlaying? {
        val intent = playIntent ?: return polled
        val shown = intent.shown
        val settling = clock() < intent.untilEpochMs
        if (polled == null && shown.kind == NowPlayingKind.LastPlayed && settling) return shown
        if (polled == null || polled.track.id != shown.track.id || polled.isPlaying == shown.isPlaying || !settling) {
            playIntent = null
            return polled
        }
        return if (shown.isPlaying) {
            polled.copy(isPlaying = true, sampledAtEpochMs = shown.sampledAtEpochMs)
        } else {
            polled.copy(isPlaying = false, progressMs = shown.progressMs, sampledAtEpochMs = shown.sampledAtEpochMs)
        }
    }

    /**
     * Another track than the handed-over one plays (or none), first seen now, also on the first poll after startup:
     * only Spotify's queue can tell whether it still has the handed-over one.
     */
    private fun needsSpotifyQueueCheck(trackId: String?): Boolean {
        val sent = _handedOver.value ?: return false
        return trackId != lastItemId && sent.track.id != trackId
    }

    /**
     * When to ask Spotify's recently played from: when [handedOver] went to Spotify, now that [spotifyQueue] no
     * longer has it. Null while it is still there, or when that time is not known (saved before it was kept).
     */
    private fun playedCheckSince(spotifyQueue: List<String>): Long? {
        val sent = _handedOver.value ?: return null
        return handedOverAt?.takeIf { sent.track.id !in spotifyQueue }
    }

    /**
     * Spotify moved on to [trackId]: the playing request is done, and the handed-over one either plays now
     * ([RequestEvent.Started]) or Spotify no longer has it: [spotifyQueue] does not list it, nor can it come after what
     * is listed ([queueEnd]). Then, when it is in [playedSince] (Spotify's recently played since its hand-over), it
     * played while nobody watched, e.g. while the app was closed: it gets its [RequestEvent.Started] and goes to
     * history. Otherwise (also when that read failed, [playedSince] null) it goes back to the head: rather played twice
     * than, paid for, never. Only one that [clearFreeRequests] cleared leaves then, and one that was blocked meanwhile does
     * not go to Spotify again ([blockedReturns]). A failed queue check never gets here, so [lastItemId] stays put and the
     * next tick settles the change again.
     */
    private fun settleTrackChange(trackId: String?, spotifyQueue: List<String>?, playedSince: List<RecentTrack>?) {
        playing?.let {
            if (it.track.id != trackId) {
                addToHistory(it)
                playing = null
            }
        }
        val sent = _handedOver.value
        if (sent != null && sent.track.id == trackId) {
            playing = sent
            clearHandedOver()
            unsentEvents += RequestEvent.Started(sent)
        } else if (sent != null && spotifyQueue != null) {
            if (playedSince.orEmpty().any { it.track.id == sent.track.id }) {
                unsentEvents += RequestEvent.Started(sent)
                addToHistory(sent) // after the playing one, which ended before it started
                clearHandedOver()
            } else if (queueEnd.stillHas(sent.track.id, spotifyQueue, song = trackId) || (queueEnd.stuck && nextWaits())) {
                showWhetherInSight(sent) // one that is stuck does not go again first: the next one waited long enough
            } else if (handedOverCleared) {
                leaveCleared(sent)
            } else {
                if (isBlocked(sent)) _blockedReturns.value += sent.id
                _queue.value = _queue.value.addFirst(sent)
                clearHandedOver()
            }
        }
        if (lastItemId == null && playing == null) resumeInterrupted(trackId)
        lastItemId = trackId
    }

    /**
     * After a long pause Spotify reports nothing active, so the request that was playing went to history. When its song
     * goes on, it is that request playing again and not the streamer's own music: it leaves [history] until it ends.
     * Caller holds [stateMutex].
     */
    private fun resumeInterrupted(trackId: String?) {
        val request = lastPlayedBook.interrupted(trackId) ?: return
        if (_history.value.firstOrNull()?.request?.id != request.id) return
        playing = request
        _history.value = _history.value.drop(1)
    }

    /** [request] played; it is the newest in [history]. Caller holds [stateMutex]. */
    private fun addToHistory(request: Request) {
        _history.value = QueueStore.kept(listOf(PlayedEntry(request, clock())) + _history.value)
    }

    /** Caller holds [stateMutex]. */
    private fun clearHandedOver() {
        _handedOver.value = null
        _handedOverOutOfSight.value = false
        _stuck.value = null
        handedOverAt = null
        handedOverCleared = false
    }

    /**
     * The head ([firstThatMayGo]) may go to Spotify when the queue plays ([requestsOpen]), nothing is waiting there yet, and
     * it is not the track playing now: Spotify would report that repeat under the same id, so its start could never be seen.
     */
    private fun handOverCandidate(currentTrackId: String?): Request? =
        firstThatMayGo()?.takeIf { requestsOpen.value && _handedOver.value == null && it.track.id != currentTrackId }

    /** [handOverCandidate], which is [handingOver] from now on. Caller holds [spotifyMutex] and [stateMutex]. */
    private fun pickForHandOver(currentTrackId: String?): Request? =
        handOverCandidate(currentTrackId)?.also { handingOver = HandingOver(it) }

    /**
     * Sends [head], just picked by [pickForHandOver], to Spotify's queue, and applies the answer at once in a state
     * section of its own ([handOverAnswered]): when Spotify has it, that is saved at once, so it does not wait for
     * (nor is lost with) a later call. The answer is applied even when the call throws or the sequence is cancelled
     * (as refused then), so [handingOver] always ends. Caller holds [spotifyMutex].
     */
    private suspend fun handOver(head: Request): SpotifyResult<Unit> {
        var result: SpotifyResult<Unit>? = null
        try {
            result = player.addToQueue(head.track.uri)
            return result
        } finally {
            withContext(NonCancellable) { withState { handOverAnswered(added = result is SpotifyResult.Ok) } }
        }
    }

    /**
     * Ends [handingOver]: when [added], the request is handed over and a removal asked for meanwhile is dropped (but a
     * clear still counts, see [handedOverCleared]); otherwise it stays queued, unless a removal or the clear came
     * meanwhile: then it is removed now. Caller holds [stateMutex].
     */
    private fun handOverAnswered(added: Boolean) {
        val sending = handingOver ?: return
        handingOver = null
        if (added) {
            markHandedOver(sending.request)
            handedOverCleared = sending.cleared
        } else {
            val removal = sending.removal ?: if (sending.cleared) Removal(RemoveReason.StreamEnded) {} else null
            removal?.let { removeQueued(sending.request.id, it) }
        }
    }

    /**
     * Spotify has [request] now, even if it was moved meanwhile (a removal waits for the answer, see
     * [handingOver]): take it out of the current queue. Caller holds [stateMutex].
     */
    private fun markHandedOver(request: Request) {
        _handedOver.value = request
        handedOverAt = clock()
        queueEnd.handedOver(request.id)
        _blockedReturns.value -= request.id // no longer blocked: it can come back once more
        _queue.value = _queue.value.remove(request.id)
        unsentEvents += RequestEvent.HandedOver(request)
    }

    /**
     * Ends a tick that could not go on. It drains [wake] too: a change made meanwhile is already saved and is
     * picked up by the next poll, without hitting a failing Spotify again at once.
     */
    private fun failed(result: SpotifyResult<*>): NextTick {
        wake.tryReceive()
        pollFailed = true
        _health.value = healthOf(result)
        return if (result is SpotifyResult.RateLimited) {
            NextTick(retryAfterMs(result), deafMs = retryAfterMs(result))
        } else {
            nextTryAfterFailure()
        }
    }

    /** Caller holds [spotifyMutex] and [stateMutex]. */
    private fun nextTryAfterFailure(): NextTick {
        val waitMs = pace.failed(isQuiet(active = wasActive))
        // Somebody needs to know since this tick began.
        return NextTick(if (lookAgainAsked.get()) minOf(waitMs, config.failedPollMs) else waitMs)
    }

    private fun healthOf(result: SpotifyResult<*>): SpotifyHealth = when (result) {
        is SpotifyResult.Ok -> SpotifyHealth.Ok
        SpotifyResult.NoActiveDevice -> SpotifyHealth.NoActiveDevice
        SpotifyResult.PremiumRequired -> SpotifyHealth.PremiumRequired
        SpotifyResult.LoginNeeded -> SpotifyHealth.LoginNeeded
        SpotifyResult.LoggedOut -> SpotifyHealth.LoggedOut
        is SpotifyResult.RateLimited -> SpotifyHealth.RateLimited(clock() + retryAfterMs(result), result.quota, result.detail)
        is SpotifyResult.Failed -> SpotifyHealth.Unreachable(result.message)
        SpotifyResult.NotFound -> SpotifyHealth.Unreachable("not found")
        SpotifyResult.MissingPermission -> SpotifyHealth.Unreachable("missing permission")
    }

    /** Never shorter than [PlaybackConfig.settlePollMs], so a `Retry-After: 0` cannot make the loop spin. */
    private fun retryAfterMs(result: SpotifyResult.RateLimited): Long = maxOf(result.retryAfterMs, config.settlePollMs)

    /**
     * Reads the saved state before the first change or tick, so nothing written earlier is overwritten. False
     * (with [loadError] set) when it cannot be read for now. Caller holds [stateMutex].
     */
    private suspend fun load(): Boolean {
        val saved = try {
            withContext(ioDispatcher) { store.load() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _loadError.value = e.toString()
            return false
        }
        _queue.value = saved.queue
        _handedOver.value = saved.handedOver
        handedOverAt = saved.handedOverAtEpochMs
        handedOverCleared = saved.handedOverCleared
        playing = saved.playing
        _history.value = saved.history
        lastPlayedBook.restore(saved)
        if (_nowPlaying.value == null) _nowPlaying.value = lastPlayedBook.lastPlayedCard(null) // at once, before Spotify answers
        lastSaved = saved
        loaded = true
        _loadError.value = null
        return true
    }

    /**
     * [persistIfChanged], then, once everything is saved, emits the [unsentEvents] in order. While saving fails they
     * wait for the save that succeeds. Caller holds [stateMutex].
     */
    private suspend fun persistAndEmit() {
        if (!persistIfChanged() || unsentEvents.isEmpty()) return
        val events = unsentEvents.toList()
        unsentEvents.clear()
        events.forEach { _events.tryEmit(it) } // never fails: the buffer is unlimited
    }

    /**
     * Saves when the state differs from the last successful save; a failure shows in [persistError]. True when
     * everything is saved.
     */
    private suspend fun persistIfChanged(): Boolean {
        val snapshot = PersistedPlayback(
            _queue.value,
            _handedOver.value,
            playing,
            _history.value,
            lastPlayedBook.lastPlayed,
            handedOverAtEpochMs = handedOverAt,
            handedOverCleared = handedOverCleared,
        )
        if (snapshot == lastSaved) {
            _persistError.value = null // e.g. an unsaved edit was undone: nothing is left unsaved
            return true
        }
        return try {
            withContext(ioDispatcher + NonCancellable) { store.save(snapshot) }
            lastSaved = snapshot
            _persistError.value = null
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _persistError.value = e.toString()
            false
        }
    }

    /** When the loop polls again. Wake-ups cut it short, but only urgent ones within the [deafMs] Spotify asked for. */
    private class NextTick(val afterMs: Long, val deafMs: Long = 0)

    /** How [connectDevice] went: Spotify's last answer, and whether a device is active now. */
    private class DeviceConnect(val result: SpotifyResult<*>, val madeActive: Boolean)

    /** A skip of [trackId], taken [atMs]. */
    private inner class Skipped(val trackId: String?, val atMs: Long) {
        /** Spotify may still report [track] although it was skipped. */
        fun isFor(track: String): Boolean = track == trackId && isWithin(config.playIntentSettleMs)

        fun isWithin(ms: Long): Boolean = clock() - atMs in 0 until ms
    }

    /** A pause or resume Spotify has not confirmed yet: [shown] is what it showed, until [untilEpochMs]. */
    private class PlayIntent(val shown: NowPlaying, val untilEpochMs: Long)

    /**
     * [request] is being sent to Spotify's queue; [removal] is the first removal asked for meanwhile. [cleared]: the
     * end-of-stream clear came meanwhile, and it is a free viewer request.
     */
    private class HandingOver(val request: Request) {
        var removal: Removal? = null
        var cleared = false
    }

    /** A removal that was asked for: [why], and who hears of it once the request is out. */
    private class Removal(val why: RemoveReason, val onRemoved: (RemovedRequest) -> Unit)
}

/** How often [PlaybackController.awaitSaved] tries queue.json again while it cannot be saved. */
private const val SAVE_RETRY_MS = 1_000L

/** How often a skip asks Spotify again while it still reports the song skipped before it. */
private const val SKIP_ASKS_AGAIN = 2

/** With less than this left of a song it is not voted away: the skip could come once the next one plays. */
private const val VOTED_SKIP_MIN_LEFT_MS = 5_000L

/** How long after a skip a `!skip` is still for the song that skip ended. */
internal const val CHAT_SKIP_GAP_MS = 5_000L

/** The longest the loop waits without looking at the clock. */
private const val WAIT_STRETCH_MS = 60_000L
