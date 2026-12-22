package nl.diments.requestify.core.donations.streamelements

import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import nl.diments.requestify.core.model.IgnoredReason
import nl.diments.requestify.core.donations.Donation
import nl.diments.requestify.core.donations.DonationCursor
import nl.diments.requestify.core.donations.DonationCursorStore
import nl.diments.requestify.core.donations.DonationHealth
import nl.diments.requestify.core.donations.DonationSource
import nl.diments.requestify.core.donations.DonationStatus
import nl.diments.requestify.core.log.LogRecord
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.settings.DonationSourceKind

/**
 * StreamElements tips as requests, live only: no confirmed way exists to fetch tips made while Requestify could not
 * hear them (docs/superpowers/specs/2026-11-18-streamelements-api-notes.md), so every such time is reported on [gaps]
 * for the Log instead: a lost connection, the time the PC slept, and the time the app was off (from when it was last
 * connected, kept in the cursor store every minute and at [stop], and reported once that can be read). A blip shorter
 * than a minute is no gap.
 *
 * A tip that was received is handed over, whatever happens to the connection: [stop] ends only the listening, and the
 * tips it already has are handled after it, one at a time ([awaitHandled]). One that waits for its turn is on disk from
 * its arrival ([arrive]); what the exit cannot wait for is kept ([keepUnhandled]).
 */
class StreamElementsSource(
    private val feed: AstroFeed,
    /** Has a tip kept before it returns, as a crash can come before its turn to be [handle]d; it must not wait. */
    private val arrive: (Donation) -> Unit,
    private val handle: suspend (Donation) -> Unit,
    /** Keeps the tips the app closes too soon for ([keepUnhandled]); it must not wait for Spotify. */
    private val keep: suspend (List<Donation>) -> Unit,
    private val cursors: DonationCursorStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** A tip StreamElements rejected (moderation) or failed: no request, but the Log hears of it. */
    private val ignore: suspend (Donation, IgnoredReason) -> Unit = { _, _ -> },
    /** Where tips are handled: not on the UI thread, which a fatal error blocks while it waits for them ([awaitHandled]). */
    private val handling: CoroutineDispatcher = Dispatchers.Default,
) : DonationSource {
    private val lock = Any()
    private var job: Job? = null

    /** Since when tips can have been missed; null while connected. Guarded by [lock]. */
    private var lostAt: Long? = null

    /** When this run first connected; null before that. Guarded by [lock]. */
    private var firstConnectedAt: Long? = null

    /** The last connected moment of an earlier run was looked at: only then may [remember] replace it. Guarded by [lock]. */
    private var savedRead = false

    /** When this run was last known to be running while connected (every minute); null before it connected. Guarded by [lock]. */
    private var lastBeat: Long? = null

    /** The tips that were received and not handled yet, in order: the first one is being handled. */
    private val unhandled = MutableStateFlow<List<JsonObject>>(emptyList())

    /** Hands [unhandled] over, from the first [start] on and across restarts, so never two at once. Guarded by [lock]. */
    private var worker: Job? = null

    private val _health = MutableStateFlow(DonationHealth(DonationSourceKind.StreamElements, canCatchUp = false))
    override val health: StateFlow<DonationHealth> = _health.asStateFlow()

    private val _gaps = MutableSharedFlow<LogRecord.GapNoticed>(extraBufferCapacity = Int.MAX_VALUE)
    val gaps: SharedFlow<LogRecord.GapNoticed> = _gaps.asSharedFlow()

    override fun start() {
        synchronized(lock) {
            if (job?.isActive == true) return
            lostAt = null
            firstConnectedAt = null
            savedRead = false
            lastBeat = null
            if (worker?.isActive != true) worker = scope.launch(handling) { handOver() }
            job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                // Unconfined: a tip is in [unhandled] before the feed goes on, so a stop() right after cannot drop it.
                launch(Dispatchers.Unconfined) { feed.tips.collect(::take) }
                launch(start = CoroutineStart.UNDISPATCHED) { readOffSince() }
                launch(start = CoroutineStart.UNDISPATCHED) { followState() }
            }
            feed.start()
        }
    }

    override fun stop() {
        synchronized(lock) {
            if (feed.state.value == AstroState.Connected) remember()
            job?.cancel()
            job = null
            feed.stop()
            _health.value = health.value.copy(status = DonationStatus.Off, retryingSinceMs = null)
        }
    }

    /** Returns once every tip received so far is handled. Bound it with a timeout: one that keeps failing never is. */
    suspend fun awaitHandled() {
        unhandled.first { it.isEmpty() }
    }

    /**
     * For the exit, after [stop], when [awaitHandled] takes too long: ends the handling, and [keep]s every tip that was
     * not handled, the one being handled included.
     */
    suspend fun keepUnhandled() {
        // Its last step can be a save that is not cut off; the exit does not wait for a disk that is stuck.
        withTimeoutOrNull(CUT_OFF_MS) { synchronized(lock) { worker }?.cancelAndJoin() }
        val left = unhandled.value.mapNotNull { tip ->
            try {
                donationOf(tip)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null // like in [handOver]: it is no request
            }
        }
        if (left.isNotEmpty()) keep(left)
    }

    /** Has [tip] kept, then puts it in line; it must not suspend. */
    private fun take(tip: JsonObject) {
        try {
            parseStreamElementsTip(tip, clock())?.let(arrive)
        } catch (_: Exception) {
            // Not kept, but it has its turn like any other, and the listening goes on.
        }
        unhandled.update { it + tip }
    }

    private suspend fun handOver() {
        while (true) {
            val tip = unhandled.first { it.isNotEmpty() }.first()
            try {
                onTip(tip)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                // It was no request, and the Log could not hear of it: the next ones go on.
            }
            unhandled.update { it.drop(1) }
        }
    }

    /** [data] as a donation; null when it is no request. The Log hears of one that was rejected or failed. */
    private suspend fun donationOf(data: JsonObject): Donation? {
        parseStreamElementsTip(data, clock())?.let { return it }
        skippedStreamElementsTip(data, clock())?.let { (skipped, reason) -> ignore(skipped, reason) }
        return null
    }

    /**
     * Hands a tip over; when that fails it is tried again (5 s, doubling to 60 s) for as long as the app runs: a
     * paid tip is never dropped, and StreamElements will not send it again. Later tips wait their turn.
     */
    private suspend fun onTip(data: JsonObject) {
        val donation = donationOf(data) ?: return
        var attempt = 0
        while (true) {
            try {
                handle(donation)
                return
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive() // a cancellation from inside the call is a failure like any other
                delay(RETRY_MS.getOrElse(attempt) { RETRY_MS.last() })
                attempt++
            }
        }
    }

    /**
     * Off since the last connected moment of an earlier run (none on the very first start): at once, or, when
     * donations.json could not be read at start, once it can be. Until then the tips come in as usual.
     */
    private suspend fun readOffSince() {
        cursors.loadFailed.first { !it }
        synchronized(lock) {
            val offSince = cursors.get(DonationSourceKind.StreamElements)?.since?.let { Instant.parse(it).toEpochMilli() }
            savedRead = true
            val connected = firstConnectedAt
            if (connected == null) lostAt = offSince ?: lostAt else reportGap(offSince, connected)
            if (feed.state.value == AstroState.Connected) remember()
        }
    }

    /** Reports the time from [from] (null: nothing was missed) to [to], unless it is only a blip. */
    private fun reportGap(from: Long?, to: Long) {
        if (from != null && to - from >= MIN_GAP_MS) _gaps.tryEmit(gap(from, to))
    }

    private suspend fun followState() {
        var heartbeat: Job? = null
        coroutineScope {
            feed.state.collect { state ->
                when (state) {
                    AstroState.Connected -> {
                        val now = clock()
                        synchronized(lock) {
                            reportGap(lostAt, now)
                            lostAt = null
                            lastBeat = now
                            if (firstConnectedAt == null) firstConnectedAt = now
                        }
                        set(DonationStatus.Connected, null)
                        heartbeat?.cancel()
                        heartbeat = launch {
                            while (true) {
                                beat()
                                delay(HEARTBEAT_MS)
                            }
                        }
                    }
                    is AstroState.Disconnected -> {
                        heartbeat?.cancel()
                        synchronized(lock) { if (lostAt == null) lostAt = sleptSince(state.sinceEpochMs) ?: state.sinceEpochMs }
                        set(DonationStatus.Retrying, state.sinceEpochMs)
                    }
                    AstroState.Refused -> {
                        heartbeat?.cancel()
                        set(DonationStatus.KeyRefused, null)
                    }
                    AstroState.Connecting -> set(DonationStatus.Connecting, null)
                    AstroState.NoToken -> {
                        heartbeat?.cancel()
                        set(DonationStatus.NoKey, null)
                    }
                    AstroState.Stopped -> heartbeat?.cancel()
                }
            }
        }
    }

    private fun set(status: DonationStatus, retryingSince: Long?) {
        _health.value = health.value.copy(status = status, retryingSinceMs = retryingSince)
    }

    /** Every minute while connected. After a sleep that is late, and what was sent meanwhile is gone. */
    private fun beat() {
        synchronized(lock) {
            val now = clock()
            reportGap(sleptSince(now), now)
            lastBeat = now
            remember()
        }
    }

    /** Since when the PC slept, when the last [beat] is too long before [now] for anything else; null when it did not. */
    private fun sleptSince(now: Long): Long? = lastBeat?.takeIf { now - it > SLEPT_MS }

    /** Keeps "connected until now", so the next start knows since when the app was off. */
    private fun remember() {
        synchronized(lock) {
            if (savedRead) cursors.save(DonationSourceKind.StreamElements, DonationCursor(Instant.ofEpochMilli(clock()).toString()))
        }
    }

    private fun gap(from: Long, to: Long) =
        LogRecord.GapNoticed("gap:${RequestSource.STREAMELEMENTS.name}:$to", to, RequestSource.STREAMELEMENTS, from, to)

    private companion object {
        const val HEARTBEAT_MS = 60_000L
        const val MIN_GAP_MS = 60_000L

        /** Two beats: a busy PC is late too, but not by that much. */
        const val SLEPT_MS = 120_000L

        /** How long [keepUnhandled] waits for the handling to end. */
        const val CUT_OFF_MS = 500L
        val RETRY_MS = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
    }
}
