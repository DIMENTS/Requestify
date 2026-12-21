package nl.diments.requestify.core.twitch.points

import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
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
import nl.diments.requestify.core.twitch.RedemptionStatus
import nl.diments.requestify.core.twitch.TwitchApi
import nl.diments.requestify.core.twitch.TwitchResult

/**
 * A Channel Points redemption status that Twitch still has to be told. [tries] counts the failed tries so far (it
 * sets the wait before the next one). Saved in redemptions.json: new fields need defaults.
 */
@Serializable
data class OutboxEntry(
    val rewardId: String,
    val redemptionId: String,
    val status: RedemptionStatus,
    val tries: Int = 0,
)

/** What became of one try to tell Twitch a redemption's status, for the Log. */
sealed interface OutboxResult {
    val redemptionId: String
    val status: RedemptionStatus

    /** Twitch has it (or had it settled already: a try whose answer was lost, or a fulfil that no longer matters). */
    data class Sent(override val redemptionId: String, override val status: RedemptionStatus) : OutboxResult

    /**
     * Not a refund by Requestify: at the first try Twitch had no such redemption waiting any more. It was settled in the
     * dashboard, one way or the other, or its reward was deleted. Dropped.
     */
    data class SettledElsewhere(override val redemptionId: String, override val status: RedemptionStatus) : OutboxResult

    /** This try failed; it is tried again ([tries] failed so far). */
    data class Retrying(override val redemptionId: String, override val status: RedemptionStatus, val tries: Int) : OutboxResult

    /** Twitch will never take it (not this app's reward): dropped. */
    data class GaveUp(override val redemptionId: String, override val status: RedemptionStatus) : OutboxResult
}

/**
 * Tells Twitch what became of Channel Points redemptions (fulfilled, or canceled: refunded), also across restarts, so a
 * viewer never loses points for a request that never played. Only for Requestify's own reward: Twitch refuses the
 * others.
 *
 * - **Saved in the background:** an entry is handed to redemptions.json's background save when it is added. A save
 *   that fails keeps the entry in memory (it is still sent), is retried and shows in [saveProblem]. An unreadable file
 *   at start is never written over: its entries are merged in once it can be read (on [start], on the next change, or
 *   on a retry every [backoffMs]).
 * - **In order:** the oldest entry is sent first, the next one when it is done:
 *   - `Ok` or `NotFound` (already settled, e.g. in the dashboard, or the reward is gone) drops it; so does `Forbidden`
 *     (not a reward of this app).
 *   - `LoggedOut` stops sending until the next [start], keeping every entry. `LoginNeeded` (a 401 that a refresh did
 *     not cure) is retried like a failure: a login that is really dead ends the session, which stops this anyway.
 *   - `RateLimited` waits as long as Twitch asks, then everything goes on; it is not counted as a try.
 *   - `BadRequest` is about that entry alone: it counts a try and moves behind the others, which go on at once; it is
 *     tried again after its own backoff.
 *   - Anything else (Twitch or the network failing) counts a try and waits [backoffMs] by the entry's
 *     [OutboxEntry.tries] (then the last value again) before the same entry is tried again.
 * - **To the right channel:** Twitch looks for a redemption on the channel that is logged in, so an entry for a reward
 *   of another channel ([ownReward]) waits until that one is logged in again; the others go on.
 * - **One per redemption:** a second entry for a redemption replaces the first one while that is not being sent; the
 *   same status again changes nothing.
 * - **A refund is final:** FULFILLED never replaces or follows a CANCELED of the same redemption that is still waiting
 *   here or on its way: the viewer was told the points came back. (Once a refund is in, Twitch itself refuses any
 *   later status, and [ChannelPointsSource] does not ask for one.)
 */
class RedemptionOutbox(
    private val file: JsonFileStore<List<OutboxEntry>>,
    private val api: TwitchApi,
    private val scope: CoroutineScope,
    context: SaveContext,
    private val backoffMs: List<Long> = listOf(5_000, 15_000, 60_000, 300_000), // then every 5 min
    /** False for a reward (by its id) known to be of another channel than the one logged in now. */
    private val ownReward: (rewardId: String) -> Boolean = { true },
) {
    private val lock = Any()

    /** Saves redemptions.json in the background. */
    private val writer = BackgroundWriter(file.fileName, file::write, context)

    /** Set while redemptions.json cannot be saved. */
    val saveProblem: StateFlow<SaveProblem?> get() = writer.problem

    /** Returns once every change made before this call is on disk. */
    suspend fun awaitSaved() = writer.awaitSaved()

    /** [awaitSaved] with a deadline: true when everything was saved in time. */
    suspend fun flush(timeoutMs: Long): Boolean = writer.flush(timeoutMs)

    /** Null while the saved file could not be read. */
    private val initial: List<OutboxEntry>? = try {
        file.read()
    } catch (_: IOException) {
        null
    }

    // Guarded by [lock]. [list] is what [entries] shows. Entries are told apart by identity, so a newer entry for a
    // redemption never stands in for the one being sent or held.
    private var list: List<OutboxEntry> = initial.orEmpty()
    private var loaded = initial != null
    private var unsaved = false

    /** The entry being sent now: it is never replaced while it is. */
    private var inFlight: OutboxEntry? = null

    /** Entries Twitch refused as a bad request, waiting out their own backoff; skipped until then. */
    private val held: MutableSet<OutboxEntry> = Collections.newSetFromMap(IdentityHashMap())
    private var sender: Job? = null
    private var saver: Job? = null

    /** Redemptions whose entry was sent (or dropped as settled already, or not ours) in this run. */
    private val sent = RecentIds(SENT_IDS)

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val _entries = MutableStateFlow(list)

    /** What is still to be sent, oldest first. */
    val entries: StateFlow<List<OutboxEntry>> = _entries.asStateFlow()

    private val _results = MutableSharedFlow<OutboxResult>(extraBufferCapacity = Int.MAX_VALUE)

    /** The answer to every try, for the Log. It never drops or waits, and does not replay. */
    val results: SharedFlow<OutboxResult> = _results.asSharedFlow()

    /** Adds the status change, saved before it is sent. */
    fun enqueue(rewardId: String, redemptionId: String, status: RedemptionStatus) {
        val entry = OutboxEntry(rewardId, redemptionId, status)
        synchronized(lock) {
            change { current ->
                val waiting = current.indexOfFirst { it.redemptionId == redemptionId && it !== inFlight }
                val sending = inFlight?.takeIf { it.redemptionId == redemptionId }
                val refunding = current.any { it.redemptionId == redemptionId && it.status == RedemptionStatus.CANCELED }
                when {
                    status == RedemptionStatus.FULFILLED && refunding -> current // a refund is final
                    waiting >= 0 && current[waiting].status == status -> current
                    waiting >= 0 -> current.toMutableList().also { it[waiting] = entry }
                    sending?.status == status -> current // on its way already; a failure keeps it
                    else -> current + entry
                }
            }
        }
        wake.trySend(Unit)
    }

    /**
     * True when an entry for [redemptionId] was sent in this run, or dropped because Twitch had it settled already or
     * it is not this app's: whatever Twitch still lists for it is from before.
     */
    fun wasSent(redemptionId: String): Boolean = redemptionId in sent

    /** Starts sending (again), at once; does nothing while it is already sending. */
    fun start() {
        synchronized(lock) {
            if (!sync()) saveLater()
            if (sender?.isActive == true) return
            sender = scope.launch { sendAll() }
        }
    }

    /** Stops sending; every entry stays, saved. A call cut off here is sent again on the next [start]. */
    fun stop() {
        synchronized(lock) {
            sender?.cancel()
            sender = null
        }
    }

    private suspend fun sendAll() {
        while (true) {
            val head = synchronized(lock) { list.firstOrNull { it !in held && ownReward(it.rewardId) }.also { inFlight = it } }
            if (head == null) {
                wake.receive()
                continue
            }
            val result = try {
                api.setRedemptionStatus(head.rewardId, head.redemptionId, head.status)
            } catch (e: CancellationException) {
                synchronized(lock) { if (inFlight === head) inFlight = null }
                throw e
            } catch (e: Exception) {
                TwitchResult.Failed(e::class.simpleName ?: "error") // never let one call end the sender
            }
            val report = reportOf(head, result) // before [answered] counts this one as sent
            val waitMs = synchronized(lock) {
                if (inFlight === head) inFlight = null
                answered(head, result)
            }
            report?.let { _results.tryEmit(it) }
            if (waitMs == null) return // until the next start
            if (waitMs > 0) delay(waitMs)
        }
    }

    /** How long everything waits before the next try: 0 for at once, null until the next [start]. Caller holds [lock]. */
    private fun answered(head: OutboxEntry, result: TwitchResult<Unit>): Long? = when (result) {
        is TwitchResult.Ok, TwitchResult.NotFound, is TwitchResult.Forbidden -> {
            sent.add(head.redemptionId)
            change { current -> current.filterNot { it === head } }
            0
        }
        // Logged out: nothing can be sent until the session starts this again.
        TwitchResult.LoggedOut -> null
        is TwitchResult.RateLimited -> maxOf(result.retryAfterMs, MIN_WAIT_MS)
        is TwitchResult.BadRequest -> {
            // Something about this entry alone: the others go first, it waits its own backoff.
            val retried = head.copy(tries = head.tries + 1)
            change { current -> if (current.none { it === head }) current else current.filterNot { it === head } + retried }
            hold(retried, backoffFor(retried.tries))
            0
        }
        // A 401 that a refresh did not cure is retried like any failure: while the login itself still works, nothing
        // else would ever start this again. A login that is really dead ends the session, which stops this anyway.
        is TwitchResult.Failed, TwitchResult.LoginNeeded -> {
            val retried = head.copy(tries = head.tries + 1)
            change { current -> current.map { if (it === head) retried else it } }
            backoffFor(retried.tries)
        }
    }

    /**
     * The Log's view of an answer; null for one that only waits (logged out, rate limited), and for a refund sent once
     * more that Twitch no longer knows: what became of that redemption was reported the first time.
     */
    private fun reportOf(head: OutboxEntry, result: TwitchResult<Unit>): OutboxResult? = when (result) {
        is TwitchResult.Ok -> OutboxResult.Sent(head.redemptionId, head.status)
        TwitchResult.NotFound -> when {
            head.status != RedemptionStatus.CANCELED || head.tries > 0 -> OutboxResult.Sent(head.redemptionId, head.status)
            wasSent(head.redemptionId) -> null
            else -> OutboxResult.SettledElsewhere(head.redemptionId, head.status)
        }
        is TwitchResult.Forbidden -> OutboxResult.GaveUp(head.redemptionId, head.status)
        is TwitchResult.BadRequest, is TwitchResult.Failed, TwitchResult.LoginNeeded ->
            OutboxResult.Retrying(head.redemptionId, head.status, head.tries + 1)
        TwitchResult.LoggedOut, is TwitchResult.RateLimited -> null
    }

    private fun backoffFor(tries: Int): Long = backoffMs.getOrElse(tries - 1) { backoffMs.lastOrNull() ?: DEFAULT_BACKOFF_MS }

    /** Skips [entry] for [ms]. Caller holds [lock]. */
    private fun hold(entry: OutboxEntry, ms: Long) {
        held += entry
        scope.launch {
            delay(ms)
            synchronized(lock) { held -= entry }
            wake.trySend(Unit)
        }
    }

    /** Applies [f] and saves the result, or keeps it in memory and saves it later. Caller holds [lock]. */
    private fun change(f: (List<OutboxEntry>) -> List<OutboxEntry>) {
        val next = f(list)
        if (next == list) return
        list = next
        _entries.value = next
        unsaved = true
        if (!sync()) saveLater()
    }

    /**
     * Reads the saved file if it could not be read before (its entries go first: they are older; for a redemption in
     * both, the one in memory wins, except that a saved refund beats a fulfil), then hands what is unsaved to the
     * background save. False while the file still cannot be read. Caller holds [lock].
     */
    private fun sync(): Boolean {
        if (!loaded) {
            val saved = try {
                file.read()
            } catch (_: IOException) {
                return false
            }
            // A refund is final: a saved CANCELED wins over a FULFILLED made meanwhile (unless that is on its way).
            val refunds = saved.filter { it.status == RedemptionStatus.CANCELED }.mapTo(HashSet()) { it.redemptionId }
            val ours = list.filterNot { it.status == RedemptionStatus.FULFILLED && it.redemptionId in refunds && it !== inFlight }
            val ourIds = ours.mapTo(HashSet()) { it.redemptionId }
            list = saved.filter { it.redemptionId !in ourIds } + ours
            _entries.value = list
            loaded = true
            if (list != saved) unsaved = true
            if (list.isNotEmpty()) wake.trySend(Unit)
        }
        if (!unsaved) return true
        writer.save(list)
        unsaved = false
        return true
    }

    /** Retries [sync] (reading the unreadable file) on [backoffMs] (then the last value again) until it succeeds. Caller holds [lock]. */
    private fun saveLater() {
        if (saver?.isActive == true) return
        saver = scope.launch {
            var attempt = 0
            while (true) {
                delay(backoffMs.getOrElse(attempt++) { backoffMs.lastOrNull() ?: DEFAULT_BACKOFF_MS })
                if (synchronized(lock) { sync() }) return@launch
            }
        }
    }

    private companion object {
        const val DEFAULT_BACKOFF_MS = 300_000L

        /** A rate limit that is already over still waits this long, so the sender cannot spin. */
        const val MIN_WAIT_MS = 1_000L
        const val SENT_IDS = 1_000
    }
}
