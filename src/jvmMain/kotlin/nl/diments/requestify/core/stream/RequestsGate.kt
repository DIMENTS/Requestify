package nl.diments.requestify.core.stream

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import nl.diments.requestify.core.storage.BackgroundWriter
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.SaveContext
import nl.diments.requestify.core.storage.SaveProblem
import nl.diments.requestify.core.storage.StoreReadException

/** How requests stand. In the last round no new free ones come in, but the queue plays on. */
enum class RequestsMode { Open, LastRound, Closed }

/** What the gate remembers in stream.json, so a restart carries on where it left off. */
@Serializable
data class StreamState(
    val live: Boolean = false,
    /** Manual open (true) or closed (false); null = follow the stream. */
    val override: Boolean? = null,
    /** The override was set while offline: it survives the stream's end. */
    val overrideAfterStream: Boolean = false,
    /** When the stream went offline, while in the grace. */
    val offlineSinceMs: Long? = null,
    /** Requests were opened by hand while offline: the end-of-stream clear waits until they close again. */
    val clearPostponed: Boolean = false,
    /** The plain switch used without a Twitch login. */
    val openWithoutTwitch: Boolean = true,
    /**
     * When the app last saw the stream live: at every live answer from Twitch, and while Twitch's events arrive also
     * every minute and when the app stops. After the app was closed while live, the stream counts as offline since then at the latest.
     */
    val lastSeenLiveMs: Long? = null,
    /** When the stream the gate follows started (Helix's `started_at`, or when it went live): a restart can tell a new one. */
    val streamStartedAtEpochMs: Long? = null,
    /** The free requests must be cleared, and the queue is not saved without them yet: [RequestsGate.start] does it again. */
    val clearOwed: Boolean = false,
    /** Closed by hand ([override] false), but for the last round: the queue plays on. An older version reads it as closed. */
    val lastRound: Boolean = false,
    /** The same without a Twitch login, where [openWithoutTwitch] is false. */
    val lastRoundWithoutTwitch: Boolean = false,
)

/** The gate as the title bar shows it. */
data class GateStatus(
    /** New requests come in. */
    val open: Boolean,
    /** Logged in to Twitch: requests follow the stream. */
    val twitch: Boolean,
    val live: Boolean,
    /** With Twitch, a choice by hand decides, not the stream: the streamer's, or a moderator's in chat. */
    val manual: Boolean,
    /** When the free requests will be cleared, while in the grace after the stream went offline. */
    val clearAtEpochMs: Long?,
    /** The clear waits until the streamer closes requests (then [clearAtEpochMs] is null). */
    val clearPostponed: Boolean,
    /** The stream went offline and its grace runs (also while the clear is postponed): it may come back any moment. */
    val inGrace: Boolean = false,
    /** Not [open], but the queue plays on. */
    val lastRound: Boolean = false,
    /**
     * Closed only until the stream is back, or until Twitch confirms it after a restart: closing by hand still changes
     * something then, as requests would open or the last round would go on.
     */
    val closedForNow: Boolean = false,
    /**
     * The stream was live when the app last ran, and Twitch did not say in this run whether it still is (its login
     * expired, or it is down): it may well run. Not for longer than a stream usually lasts, as Twitch may never tell.
     */
    val unconfirmed: Boolean = false,
) {
    val mode: RequestsMode
        get() = when {
            open -> RequestsMode.Open
            lastRound -> RequestsMode.LastRound
            else -> RequestsMode.Closed
        }
}

/** A change of the gate, for the Log: reported once it applies (saved, or applied unsaved as a stream event). */
sealed interface GateEvent {
    val atEpochMs: Long

    /** The stream is live: from stream.online, or from a REST read ([byRead]) such as the first check after a start. */
    data class WentLive(override val atEpochMs: Long, val byRead: Boolean) : GateEvent

    data class WentOffline(override val atEpochMs: Long) : GateEvent

    /** By the streamer, or by the moderator [by], like the two below. */
    data class OpenedByHand(override val atEpochMs: Long, val by: String? = null) : GateEvent

    data class LastRoundByHand(override val atEpochMs: Long, val by: String? = null) : GateEvent

    data class ClosedByHand(override val atEpochMs: Long, val by: String? = null) : GateEvent

    /** The stream really ended and the end-of-stream clear of the free requests starts now. */
    data class StreamEnded(override val atEpochMs: Long) : GateEvent
}

/**
 * Whether requests are open. With Twitch they follow the stream: open when live, closed at once when it goes
 * offline. The stream counts as ended only after [graceMs] offline; a return before that is a drop that changes
 * nothing, a manual close included. At the real end an override set while live ends and [onStreamEnded] clears the
 * free requests. Opening by hand while offline postpones that clear until the streamer closes requests again
 * (after the grace; inside it the grace's end clears); going live cancels it. Without Twitch it is a plain switch,
 * default open.
 *
 * The last round ([RequestsMode.LastRound]) is a close by hand after which the queue still plays ([playing]), and it
 * lasts as long as any choice by hand: until the stream really ends or goes live again, or somebody opens or closes.
 * During a drop nothing plays, and it goes on when the stream is back. Started while offline it stays, and like an open
 * by hand it postpones a clear that is still to come. It does not end by itself when the queue is empty: a paid request
 * that comes in later still plays.
 *
 * A stream that was live when the app closed is not trusted at the next start: requests stay closed until Twitch
 * says it is live again, and nothing plays (a choice by hand still decides). When Twitch reads it offline instead, it went offline
 * at the latest when the app last saw it live ([StreamState.lastSeenLiveMs]), so a restart long after the stream
 * ended ends it at once, and a quick restart carries on with the grace where it was. The same goes after a gap of
 * the grace or longer in which the running app did not follow the stream (the PC slept, or Twitch was logged out),
 * except that requests stay as they are. Twitch's events being down while the app is awake is no such gap: its next
 * answer counts from that moment on, so a drop meanwhile, or a stale "offline", changes nothing.
 *
 * Every change is saved before it applies. A stream event applies even when it cannot be saved, so a failed save
 * never leaves requests open while offline; the file catches up at the next change or [start]. A choice by hand is
 * not applied while the file cannot be read.
 *
 * Every state times everything that can happen to it is one table, in `RequestsGateTableTest`.
 */
class RequestsGate(
    private val file: JsonFileStore<StreamState>,
    private val twitchConnected: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Clears the free requests; returns once the queue is saved without them. */
    private val onStreamEnded: suspend () -> Unit,
    context: SaveContext,
    /** Whether Twitch's events arrive now: only then does the heartbeat know the stream is still live. */
    private val sessionConnected: () -> Boolean = { twitchConnected.value },
    private val graceMs: Long = 600_000,
    private val heartbeatMs: Long = 60_000,
) {
    private val lock = Any()
    private val loaded: StreamState? = try {
        file.read()
    } catch (_: StoreReadException) {
        null
    }

    /** Saves stream.json in the background. */
    private val writer = BackgroundWriter(file.fileName, file::write, context)

    /** Set while stream.json cannot be saved. */
    val saveProblem: StateFlow<SaveProblem?> get() = writer.problem

    /** Returns once every change made before this call is on disk. */
    suspend fun awaitSaved() = writer.awaitSaved()

    /** [awaitSaved] with a deadline: true when everything was saved in time. */
    suspend fun flush(timeoutMs: Long): Boolean = writer.flush(timeoutMs)

    /** The state that applies; guarded by [lock], like the fields below. */
    private val state = MutableStateFlow(loaded ?: StreamState())

    /** The file could not be read at start: nothing is written over it until a read succeeds. */
    private var loadFailed = loaded == null

    /** stream.json could not be read at start (a missing one reads fine): the updater then assumes a stream. */
    val loadedUnreadable: Boolean = loaded == null

    /** stream.json as read at start (null: unreadable), for the updater's "is a stream running?" at start. */
    val loadedState: StreamState? = loaded

    /** [state] holds a stream event the file does not have yet. */
    private var unsaved = false

    /**
     * Twitch told the live status in this run. Until then a saved "live" is a leftover of the last run: requests stay
     * closed unless chosen by hand ([chosenUnconfirmed]).
     */
    private var heard = false

    /**
     * Chosen by hand while a saved "live" was not confirmed yet: that choice decides. When Twitch then says offline, an
     * open or a last round was started after that stream, as the title bar showed it.
     */
    private var chosenUnconfirmed = false

    /**
     * When this run last followed the live stream: at every live answer from Twitch and at every heartbeat, also while
     * Twitch's events are down. The heartbeat does not bridge a gap of the grace or longer. It is not saved;
     * [StreamState.lastSeenLiveMs] is what Twitch really told.
     */
    private var followedAtMs: Long? = null

    /** Between [start] and [stop]: the heartbeat may run. */
    private var running = false

    /** The grace [timer] waits out (its offline moment). */
    private var timerFor: Long? = null
    private var timer: Job? = null

    /** Follows the stream every [heartbeatMs] while it is live ([followLive]). */
    private var heartbeat: Job? = null

    /** Looks at the clock while [GateStatus.unconfirmed] holds, to end it in time. */
    private var unconfirmedTimer: Job? = null

    private val _open = MutableStateFlow(state.value.mode(twitchConnected.value) == RequestsMode.Open)
    private val _playing = MutableStateFlow(state.value.mode(twitchConnected.value) != RequestsMode.Closed)
    private val _status = MutableStateFlow(state.value.status(twitchConnected.value))
    private val _inGrace = MutableStateFlow(state.value.offlineSinceMs != null)
    private val _openKnown = MutableStateFlow(state.value.modeWithTwitch() == RequestsMode.Open)

    /** Whether new free requests come in. */
    val open: StateFlow<Boolean> = _open.asStateFlow()

    /** Whether the queue goes to Spotify: requests are open, or it is the last round. */
    val playing: StateFlow<Boolean> = _playing.asStateFlow()
    val status: StateFlow<GateStatus> = _status.asStateFlow()

    /**
     * With Twitch: whether [open] is a decision. False from a start until Twitch told the live status in this run, unless
     * the streamer opened or set requests by hand: they are then closed only because nobody knows better yet.
     */
    val openKnown: StateFlow<Boolean> = _openKnown.asStateFlow()

    /** The stream went offline and the grace runs: a live answer now is a drop. */
    val inGrace: StateFlow<Boolean> = _inGrace.asStateFlow()

    private val _events = MutableSharedFlow<GateEvent>(extraBufferCapacity = Int.MAX_VALUE)

    /** Every change, for the Log. It never drops or waits, and does not replay. */
    val events: SharedFlow<GateEvent> = _events.asSharedFlow()

    /**
     * When the last run saw the stream live, if stream.json said live at this start (the app closed during a stream);
     * null otherwise. For the Log's "possible missed Bits" while the app was off.
     */
    val loadedLastSeenLiveMs: Long? = loaded?.takeIf { it.live }?.lastSeenLiveMs

    init {
        scope.launch {
            twitchConnected.collect {
                synchronized(lock) {
                    publish()
                    syncHeartbeat()
                }
            }
        }
    }

    /**
     * Resumes a grace that was running when the app closed; one that ran out meanwhile ends the stream at once.
     * Saves a stream event that could not be saved before, and repeats a clear the app ended in the middle of.
     */
    fun start() {
        synchronized(lock) { running = true }
        var owed = false
        change(event = true) { s -> s.also { owed = it.clearOwed } }
        if (owed) clearFreeRequests()
    }

    /**
     * The app stops: remembers that the stream was live until [heardUntilMs], if it can know that, and stops the
     * heartbeat.
     */
    fun stop(heardUntilMs: Long = clock()) {
        followLive(heardUntilMs)
        synchronized(lock) {
            running = false
            syncHeartbeat()
        }
    }

    /**
     * The stream's live status: stream.online/offline ([read] false) and the REST check ([read] true). A repeated
     * value changes nothing but when the stream was last seen live.
     */
    fun onLive(live: Boolean, read: Boolean = false, startedAtMs: Long? = null) {
        var clear = false
        var endedFirst = false
        val happened = mutableListOf<GateEvent>()
        change(event = true) { s ->
            val now = clock()
            // A saved "live" not confirmed in this run, or one not followed for long: Twitch's read can only say it is
            // offline now, not since when.
            val unconfirmed = s.live && !heard
            val leftover = unconfirmed || s.unfollowedForLong(now)
            heard = true
            if (live) followedAtMs = now
            happened.clear() // [change] runs this once; cleared anyway so a list is never reported twice
            val savedStart = s.streamStartedAtEpochMs
            // The saved stream is not the one live now (it started later): that one ended while nobody looked.
            val newStream = leftover && live && startedAtMs != null && savedStart != null && startedAtMs > savedStart + SAME_STREAM_MS
            // The grace ran out while its timer slept with the PC.
            val overdue = live && s.offlineSinceMs != null && now - s.offlineSinceMs >= graceMs
            when {
                newStream || overdue -> {
                    val (afterEnd, clearOld) = ended(s.copy(live = false))
                    clear = clearOld
                    endedFirst = true
                    happened += GateEvent.WentLive(now, read)
                    afterEnd.copy(
                        live = true, override = null, overrideAfterStream = false, clearPostponed = false, lastSeenLiveMs = now,
                        streamStartedAtEpochMs = startedAtMs ?: now, clearOwed = false, lastRound = false,
                    )
                }
                // Helix's started_at for the stream heard in this run is the truth (after a drop it is the reconnect).
                live && s.live -> s.copy(lastSeenLiveMs = now, streamStartedAtEpochMs = (if (!leftover) startedAtMs else null) ?: savedStart ?: startedAtMs ?: now)
                    .also { if (unconfirmed) happened += GateEvent.WentLive(now, read) }
                // A drop: as if nothing happened. What was chosen during it now belongs to the stream it returns to.
                live && s.offlineSinceMs != null -> s.copy(
                    live = true, offlineSinceMs = null, overrideAfterStream = false, clearPostponed = false, lastSeenLiveMs = now,
                    streamStartedAtEpochMs = startedAtMs ?: now, // Twitch counts the reconnect as the stream's start
                ).also { happened += GateEvent.WentLive(now, read) }
                live -> s.copy(
                    live = true, override = null, overrideAfterStream = false, clearPostponed = false, lastSeenLiveMs = now,
                    streamStartedAtEpochMs = startedAtMs ?: now, clearOwed = false, // never clears this stream's requests
                    lastRound = false,
                ).also { happened += GateEvent.WentLive(now, read) }
                !s.live -> s
                else -> {
                    happened += GateEvent.WentOffline(now)
                    val since = if (leftover && read) minOf(now, s.lastSeenLiveMs ?: now) else now
                    val playsOn = unconfirmed && chosenUnconfirmed && s.modeWithTwitch() != RequestsMode.Closed
                    val offline = s.copy(live = false, offlineSinceMs = since, overrideAfterStream = playsOn, clearPostponed = playsOn)
                    // Offline since longer than the grace: the stream ended while nobody looked.
                    if (since + graceMs > now) offline else ended(offline).also { clear = it.second }.first
                }
            }
        }
        if (endedFirst) streamEnded(clear) // the old stream ends before the new one goes live
        happened.forEach { _events.tryEmit(it) }
        if (!endedFirst) streamEnded(clear)
    }

    /** Reports the end of the stream and clears the free requests, when [clear]. Called outside [lock]. */
    private fun streamEnded(clear: Boolean) {
        if (!clear) return
        _events.tryEmit(GateEvent.StreamEnded(clock()))
        clearFreeRequests()
    }

    /** Runs [onStreamEnded]; until it returns, [StreamState.clearOwed] makes the next [start] do it again. */
    private fun clearFreeRequests() {
        scope.launch {
            onStreamEnded()
            change(event = true) { it.copy(clearOwed = false) }
        }
    }

    /** The title-bar button: closes requests that are open, and opens them otherwise. */
    fun toggle() {
        choose(by = null) { now -> if (now == RequestsMode.Open) RequestsMode.Closed else RequestsMode.Open }
    }

    /**
     * Sets requests by hand; [by] is the moderator who did, for the Log. What they already are changes nothing. False
     * when it is not applied (stream.json cannot be read yet).
     */
    fun setMode(mode: RequestsMode, by: String? = null): Boolean = choose(by) { mode }

    /** Applies what [pick] makes of how requests stand now, as a choice by hand. */
    private fun choose(by: String?, pick: (RequestsMode) -> RequestsMode): Boolean {
        var clear = false
        var chosen: RequestsMode? = null
        synchronized(lock) {
            val applied = change(event = false) { s ->
                val twitch = twitchConnected.value
                val now = s.mode(twitch)
                val mode = pick(now)
                if (mode == now && !(twitch && s.closedForNow())) return@change s
                chosen = mode
                if (!twitch) {
                    return@change s.copy(openWithoutTwitch = mode == RequestsMode.Open, lastRoundWithoutTwitch = mode == RequestsMode.LastRound)
                }
                val byHand = s.copy(override = mode == RequestsMode.Open, lastRound = mode == RequestsMode.LastRound)
                if (s.live) return@change byHand.copy(overrideAfterStream = false)
                val closes = mode == RequestsMode.Closed
                // Inside the grace a close leaves the clear to the grace's end, so a drop still changes nothing.
                clear = closes && s.clearPostponed && s.offlineSinceMs == null
                // A last round lets no free requests in: only a clear that was still to come waits for its end.
                val stillToCome = s.clearPostponed || s.clearOwed || s.offlineSinceMs != null
                byHand.copy(
                    overrideAfterStream = true,
                    clearPostponed = mode == RequestsMode.Open || mode == RequestsMode.LastRound && stillToCome,
                    clearOwed = clear || closes && s.clearOwed,
                )
            }
            if (chosen == null) return true
            if (!applied) return false
            if (twitchConnected.value && !heard) chosenUnconfirmed = true
            publish()
        }
        val now = clock()
        _events.tryEmit(
            when (chosen) {
                RequestsMode.Open -> GateEvent.OpenedByHand(now, by)
                RequestsMode.LastRound -> GateEvent.LastRoundByHand(now, by)
                else -> GateEvent.ClosedByHand(now, by)
            },
        )
        streamEnded(clear)
        return true
    }

    /** The grace that started at [since] ran out: the stream really ended. */
    private fun endGrace(since: Long) {
        var clear = false
        change(event = true) { s ->
            if (s.offlineSinceMs != since) return@change s // the stream came back first
            ended(s).also { clear = it.second }.first
        }
        streamEnded(clear)
    }

    /**
     * [s] with its grace over: a choice made while live ends; the free requests are cleared (second: true) unless the
     * queue plays by a choice made since, which postpones the clear.
     */
    private fun ended(s: StreamState): Pair<StreamState, Boolean> {
        val ended = s.copy(
            offlineSinceMs = null,
            override = if (s.overrideAfterStream) s.override else null,
            lastRound = s.overrideAfterStream && s.lastRound,
        )
        val clear = ended.modeWithTwitch() == RequestsMode.Closed
        return ended.copy(clearPostponed = !clear, clearOwed = clear) to clear
    }

    /**
     * Applies [f] and hands the result to the background save. While the file could not be read yet, a stream [event]
     * still applies in memory ([unsaved]) and anything else is not applied (false); nothing is written over that file.
     */
    private fun change(event: Boolean, f: (StreamState) -> StreamState): Boolean = synchronized(lock) {
        val readable = !loadFailed || reload()
        val current = state.value
        val next = f(current)
        if (next != current || unsaved) {
            if (!readable && !event) return false
            state.value = next
            if (readable) writer.save(next)
            unsaved = !readable
        }
        publish()
        syncTimer()
        syncHeartbeat()
        syncUnconfirmedTimer()
        true
    }

    /** Reads the file again after it could not be read at start; true when it now can. Caller holds [lock]. */
    private fun reload(): Boolean {
        val saved = try {
            file.read()
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
        loadFailed = false
        // Stream events applied meanwhile are newer than the file; the switch without Twitch only the file knows.
        state.value = if (unsaved) {
            state.value.copy(openWithoutTwitch = saved.openWithoutTwitch, lastRoundWithoutTwitch = saved.lastRoundWithoutTwitch)
        } else {
            saved
        }
        return true
    }


    /**
     * Runs a timer for the grace in the state, if any. It looks at the clock, as a timer can sleep with the PC. Caller
     * holds [lock].
     */
    private fun syncTimer() {
        val since = state.value.offlineSinceMs
        if (since == timerFor) return
        timer?.cancel() // harmless at the grace's end, from the timer itself: it does not suspend again
        timerFor = since
        timer = since?.let {
            scope.launch {
                while (true) {
                    val left = since + graceMs - clock()
                    if (left <= 0) break
                    delay(minOf(left, TIMER_STRETCH_MS))
                }
                endGrace(since)
            }
        }
    }

    /**
     * Runs the heartbeat while the app runs with Twitch and the stream is live as Twitch confirmed. It never cancels
     * itself: while it runs, its own saves leave it running. Caller holds [lock].
     */
    private fun syncHeartbeat() {
        val wanted = running && twitchConnected.value && state.value.live && heard
        if (wanted == (heartbeat?.isActive == true)) return
        heartbeat?.cancel()
        heartbeat = if (!wanted) {
            null
        } else {
            scope.launch {
                while (true) {
                    delay(heartbeatMs)
                    followLive()
                }
            }
        }
    }

    /**
     * Publishes the status again every minute while a saved "live" is not confirmed: when Twitch never tells, only time
     * ends that. Caller holds [lock].
     */
    private fun syncUnconfirmedTimer() {
        if (!_status.value.unconfirmed || unconfirmedTimer?.isActive == true) return
        unconfirmedTimer = scope.launch {
            while (_status.value.unconfirmed) {
                delay(TIMER_STRETCH_MS)
                synchronized(lock) { publish() }
            }
        }
    }

    /**
     * The app is awake while the stream is live. That it was seen live is saved only while Twitch would have said
     * otherwise ([sessionConnected]). After a gap ([unfollowedForLong]) nothing changes: the connection can still look
     * fine right after a sleep, and only Twitch's next answer tells. [heardUntilMs] is until when Twitch was heard.
     */
    private fun followLive(heardUntilMs: Long = clock()) {
        change(event = true) { s ->
            val now = clock()
            if (!s.live || !heard || s.unfollowedForLong(now)) return@change s
            followedAtMs = now
            if (sessionConnected()) s.copy(lastSeenLiveMs = heardUntilMs) else s
        }
    }

    /** Live, but not followed for the grace or longer: whether it still is, or ended, only Twitch can tell. */
    private fun StreamState.unfollowedForLong(now: Long): Boolean {
        val last = followedAtMs ?: lastSeenLiveMs ?: return false
        return live && now - last >= graceMs
    }

    /** Caller holds [lock]. */
    private fun publish() {
        val s = state.value
        val twitch = twitchConnected.value
        val mode = s.mode(twitch)
        _open.value = mode == RequestsMode.Open
        _playing.value = mode != RequestsMode.Closed
        _status.value = s.status(twitch)
        _inGrace.value = s.offlineSinceMs != null
        _openKnown.value = heard || chosenUnconfirmed || s.modeWithTwitch() == RequestsMode.Open
    }

    /** A saved "live" that Twitch has not confirmed in this run (and no choice by hand decided meanwhile). Caller holds [lock]. */
    private fun StreamState.liveUnconfirmed(): Boolean = live && !heard && !chosenUnconfirmed

    private fun StreamState.mode(twitch: Boolean): RequestsMode = when {
        twitch -> modeWithTwitch()
        openWithoutTwitch -> RequestsMode.Open
        lastRoundWithoutTwitch -> RequestsMode.LastRound
        else -> RequestsMode.Closed
    }

    private fun StreamState.modeWithTwitch(): RequestsMode = when {
        // Since the stream went offline only what was chosen after that counts.
        offlineSinceMs != null && !overrideAfterStream -> RequestsMode.Closed
        liveUnconfirmed() -> RequestsMode.Closed
        override ?: live -> RequestsMode.Open
        override == false && lastRound -> RequestsMode.LastRound
        else -> RequestsMode.Closed
    }

    /**
     * Closed only until the stream is back, or until Twitch confirms it after a restart: a close by hand then still says
     * something, as requests would open or the last round would go on.
     */
    private fun StreamState.closedForNow(): Boolean =
        modeWithTwitch() == RequestsMode.Closed && (live || offlineSinceMs != null) && (override != false || lastRound)

    private fun StreamState.status(twitch: Boolean) = GateStatus(
        open = mode(twitch) == RequestsMode.Open,
        twitch = twitch,
        live = live && heard, // a saved "live" shows as live only once Twitch confirms it
        manual = twitch && override != null && (offlineSinceMs == null || overrideAfterStream) && !liveUnconfirmed(),
        clearAtEpochMs = if (clearPostponed) null else offlineSinceMs?.plus(graceMs),
        clearPostponed = clearPostponed,
        inGrace = offlineSinceMs != null,
        lastRound = mode(twitch) == RequestsMode.LastRound,
        closedForNow = twitch && closedForNow(),
        unconfirmed = live && !heard && clock() - (lastSeenLiveMs ?: 0) < UNCONFIRMED_MS,
    )
}

/** Helix's `started_at` and the moment the app saw `stream.online` differ by seconds: within this, the same stream. */
private const val SAME_STREAM_MS = 120_000L

/** A saved "live" that Twitch never confirms counts as a stream that may run until this long after it was last seen. */
private const val UNCONFIRMED_MS = 12 * 3_600_000L

/** The longest a timer waits without looking at the clock. */
private const val TIMER_STRETCH_MS = 60_000L
