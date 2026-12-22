package nl.diments.requestify.core.donations.donolink

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import nl.diments.requestify.core.donations.Donation
import nl.diments.requestify.core.donations.DonationCursor
import nl.diments.requestify.core.donations.DonationCursorStore
import nl.diments.requestify.core.donations.DonationHealth
import nl.diments.requestify.core.donations.DonationSource
import nl.diments.requestify.core.donations.DonationStatus
import nl.diments.requestify.core.settings.DonationSourceKind

/**
 * DonoLink donations as requests. DonoLink has no push, so this asks every [pollMs] for what was recorded since the
 * saved [DonationCursor] and hands every new donation to [handle], oldest first, before the cursor moves past it: a
 * donation is handed over at least once (the handler drops one it already knows), never skipped. The very first start
 * begins at "now" (DonoLink's own, when this PC's clock is ahead of it); after that, a restart catches up from the
 * saved cursor, page by page. While the saved cursor cannot be read ([DonationCursorStore.loadFailed]) it asks from
 * "now" and saves nothing; once it can be, it goes back to the saved one, and what it handed over meanwhile is not
 * handed over again.
 *
 * While a donation that was handed over is only in memory ([allSaved]), the next ones do not wait for it, but the saved
 * cursor stays before it: after a crash it comes round again.
 *
 * A refused key stops it until the next [start] ([DonationStatus.KeyRefused]); a rate limit or maintenance waits as
 * long as DonoLink asks (never shorter than [pollMs]); anything else is tried again after 5 s, doubling to 60 s. While
 * failures go on it is [DonationStatus.Retrying], and so it is while waits do: from the second in a row, or the first
 * of a minute or more. The key's expiry is read at start and once a day.
 */
class DonoLinkSource(
    private val feed: DonoLinkFeed,
    private val handle: suspend (Donation) -> Unit,
    private val cursors: DonationCursorStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Whether everything handed over is on disk, waiting for a save that is under way. */
    private val allSaved: suspend () -> Boolean,
    private val pollMs: Long = 5_000,
    /** At most this many pages per poll; a long catch-up goes on at the next poll, from the saved cursor. */
    private val maxPagesPerPoll: Int = 10,
) : DonationSource {
    private val lock = Any()
    private var job: Job? = null
    private val _health = MutableStateFlow(DonationHealth(DonationSourceKind.DonoLink))
    override val health: StateFlow<DonationHealth> = _health.asStateFlow()

    /** The items handed over while the saved cursor could not be read: that cursor brings them round again. */
    private val handedOverUnsaved: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun start() {
        synchronized(lock) {
            if (job?.isActive == true) return
            _health.value = health.value.copy(status = DonationStatus.Connecting, retryingSinceMs = null)
            job = scope.launch { run() }
        }
    }

    override fun stop() {
        synchronized(lock) {
            job?.cancel()
            job = null
            _health.value = health.value.copy(status = DonationStatus.Off, retryingSinceMs = null)
        }
    }

    private sealed interface Polled {
        data object Done : Polled
        data class Refused(val status: Int) : Polled
        data class Wait(val ms: Long) : Polled
        data object Failed : Polled
    }

    private suspend fun run() {
        var savedUnread = cursors.loadFailed.value // before the cursor: what is found after this is the saved one
        var cursor = savedOr(DonationCursor(Instant.ofEpochMilli(clock()).toString()))
        var nextMeAt = 0L
        var failures = 0
        var downSince: Long? = null // the first wait or failure since the last answer
        while (true) {
            if (savedUnread && !cursors.loadFailed.value) {
                savedUnread = false
                cursor = savedOr(cursor)
            }
            if (clock() >= nextMeAt) {
                when (val me = guarded { feed.me() }) {
                    is DonoLinkResult.Ok -> {
                        _health.value = health.value.copy(keyExpiresAtEpochMs = me.value.keyExpiresAtEpochMs)
                        nextMeAt = clock() + DAY_MS
                    }
                    is DonoLinkResult.KeyRefused -> return refused(me.status)
                    else -> nextMeAt = clock() + HOUR_MS
                }
            }
            // Whatever goes wrong unexpectedly is one more failure, tried again with the backoff: never the end.
            val (polled, moved) = try {
                poll(cursor, savedUnread)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Polled.Failed to (cursors.get(DonationSourceKind.DonoLink) ?: cursor)
            }
            cursor = moved
            when (polled) {
                Polled.Done -> {
                    failures = 0
                    downSince = null
                    _health.value = health.value.copy(status = DonationStatus.Connected, retryingSinceMs = null)
                    delay(pollMs)
                }
                is Polled.Refused -> return refused(polled.status)
                is Polled.Wait -> {
                    val since = downSince
                    if (since != null || polled.ms >= LONG_WAIT_MS) retrying(since ?: clock())
                    downSince = since ?: clock()
                    delay(maxOf(polled.ms, pollMs)) // DonoLink may ask for no wait at all
                }
                Polled.Failed -> {
                    val since = downSince ?: clock()
                    downSince = since
                    retrying(since)
                    delay(BACKOFF_MS.getOrElse(failures) { BACKOFF_MS.last() })
                    failures++
                }
            }
        }
    }

    /** The saved cursor; [unsaved], saved at once, when there is none. */
    private suspend fun savedOr(unsaved: DonationCursor): DonationCursor =
        cursors.get(DonationSourceKind.DonoLink) ?: unsaved.also { save(it) }

    /** Saves [cursor], unless a donation before it is not on disk yet: the poll that finds it there does. */
    private suspend fun save(cursor: DonationCursor) {
        if (cursor == cursors.get(DonationSourceKind.DonoLink)) return // nothing new: nothing to wait for
        // Without ids no donation came by yet.
        if (cursor.seenAtSince.isEmpty() || allSaved()) cursors.save(DonationSourceKind.DonoLink, cursor)
    }

    private fun retrying(sinceMs: Long) {
        _health.value = health.value.copy(status = DonationStatus.Retrying, retryingSinceMs = sinceMs)
    }

    /** Stops: status 0 means no key is saved yet, anything else that DonoLink refused the key. A pasted key restarts it. */
    private fun refused(status: Int) {
        val now = if (status == 0) DonationStatus.NoKey else DonationStatus.KeyRefused
        _health.value = health.value.copy(status = now, retryingSinceMs = null)
    }

    private suspend fun <T> guarded(call: suspend () -> DonoLinkResult<T>): DonoLinkResult<T> = try {
        call()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        DonoLinkResult.Failed(e.message ?: e::class.simpleName ?: "error")
    }

    /**
     * Reads every page recorded since [start]'s cursor and hands each new donation over; returns how it ended and the
     * cursor as far as it got: [save]d after each page, unless the saved one was not read yet when this began
     * ([savedUnread]), as that may be further back.
     */
    private suspend fun poll(start: DonationCursor, savedUnread: Boolean): Pair<Polled, DonationCursor> {
        var cursor = start
        // DonoLink's times may come with a space instead of the T: read leniently, like every other time from it.
        val startMs = parseInstant(start.since) ?: clock()
        var pageCursor: String? = null
        var pages = 0
        while (true) {
            val page = when (val answer = feed.activity(start.since, pageCursor)) {
                is DonoLinkResult.Ok -> answer.value
                is DonoLinkResult.KeyRefused -> return Polled.Refused(answer.status) to cursor
                is DonoLinkResult.RateLimited -> return Polled.Wait(answer.retryAfterMs) to cursor
                is DonoLinkResult.Failed -> return Polled.Failed to cursor
            }
            cursor = notAheadOf(page.serverTimeMs, cursor)
            for (item in page.items) {
                val id = (item["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                val recorded = recordedAtOf(item) ?: continue
                val recordedMs = parseInstant(recorded) ?: continue
                val cursorMs = parseInstant(cursor.since) ?: startMs
                if (recordedMs < cursorMs || (recordedMs == cursorMs && id in cursor.seenAtSince)) continue
                val donation = if (id in handedOverUnsaved) null else parseDonoLinkDonation(item, clock())
                if (donation != null) {
                    try {
                        handle(donation)
                        if (savedUnread) handedOverUnsaved += id
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        return Polled.Failed to cursor // not past it: it is handed over again next time
                    }
                }
                cursor = if (recordedMs == cursorMs) cursor.copy(seenAtSince = cursor.seenAtSince + id) else DonationCursor(recorded, setOf(id))
            }
            if (!savedUnread) save(cursor)
            pageCursor = page.nextCursor
            if (++pages >= maxPagesPerPoll) return Polled.Done to cursor
            if (!page.hasMore || pageCursor == null) return Polled.Done to cursor
        }
    }

    /**
     * [cursor], but no later than DonoLink's own time [serverMs]: "now" by a PC clock that runs ahead would skip every
     * donation until DonoLink's clock gets there. A cursor taken from a donation (it has ids) is DonoLink's time already.
     */
    private fun notAheadOf(serverMs: Long?, cursor: DonationCursor): DonationCursor {
        if (serverMs == null || cursor.seenAtSince.isNotEmpty()) return cursor
        val sinceMs = parseInstant(cursor.since) ?: return cursor
        return if (sinceMs > serverMs) DonationCursor(Instant.ofEpochMilli(serverMs).toString()) else cursor
    }

    private companion object {
        /** A wait this long shows at once: the next answer is that far away. */
        const val LONG_WAIT_MS = 60_000L
        const val DAY_MS = 24 * 3_600_000L
        const val HOUR_MS = 3_600_000L
        val BACKOFF_MS = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
    }
}
