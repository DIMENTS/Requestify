package nl.diments.requestify.core.intake

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nl.diments.requestify.core.model.IgnoredReason
import nl.diments.requestify.core.blacklist.BlacklistStore
import nl.diments.requestify.core.model.ChannelPointsRef
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.model.isViewerRequest
import nl.diments.requestify.core.playback.PlaybackController
import nl.diments.requestify.core.playback.PlaybackSnapshot
import nl.diments.requestify.core.playback.RemoveReason
import nl.diments.requestify.core.playback.RemovedRequest
import nl.diments.requestify.core.playback.SubmitOutcome
import nl.diments.requestify.core.queue.QueuePlace
import nl.diments.requestify.core.rules.RuleContext
import nl.diments.requestify.core.rules.RuleEngine
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.spotify.ShortLinkResolver
import nl.diments.requestify.core.spotify.ShortLinkTarget
import nl.diments.requestify.core.spotify.SpotifyCatalog
import nl.diments.requestify.core.spotify.SpotifyInput
import nl.diments.requestify.core.spotify.SpotifyResult
import nl.diments.requestify.core.spotify.classifySpotifyInput
import nl.diments.requestify.core.spotify.follow

/** What [RequestIntake.submit] did with a request. */
sealed interface IntakeOutcome {
    data class Accepted(val request: Request, val position: Int, val waitMs: Long?) : IntakeOutcome

    /**
     * [listed]: it is in the Rejected list (false for free requests of blocked viewers and of a viewer who is held back
     * ([LookupLimit]), of which only the Log hears, and while [notSaved]).
     * [notSaved]: a free request that belongs in the list, which cannot take it now (its file could not be read at
     * start). Its viewer is no blocked one, so they are told why like anybody else.
     */
    data class Rejected(
        val reason: RejectReason,
        val track: Track?,
        val listed: Boolean,
        val notSaved: Boolean = false,
    ) : IntakeOutcome

    /** A donation or cheer that asks for no song: not a request. */
    data object Ignored : IntakeOutcome

    /** Paid, Spotify unreachable: waits in pending.json. */
    data object Pending : IntakeOutcome
}

/** How "Add anyway" goes on for a rejected request whose song was never looked up. */
sealed interface AddAnywayLookup {
    data object LookingUp : AddAnywayLookup

    /** Nothing was added: Spotify gave no answer (then it can be tried again), or it has no such song. */
    data class Failed(val reason: RejectReason) : AddAnywayLookup
}

/** What the intake did with [incoming], reported on [RequestIntake.records] once the outcome is kept. */
/** [ignoredReason]: why an [IntakeOutcome.Ignored] donation was no request (null: it asked for no song). */
data class IntakeRecord(
    val incoming: IncomingRequest,
    val outcome: IntakeOutcome,
    val atEpochMs: Long,
    val ignoredReason: IgnoredReason? = null,
)

/**
 * Where every source hands its requests: resolves the track, applies the rules atomically through the controller,
 * records rejections, and keeps paid requests safe while Spotify cannot be reached (they wait in pending.json and
 * are retried, across restarts too).
 *
 * A paid request is on disk in at least one file at every moment. It is in pending.json from before its link is looked
 * up ([keepPending]), or from its arrival when it waits for its turn first ([keepUntilSubmitted]), until the file that
 * holds its outcome is saved, the queue or the Rejected list ([settled]); only then does it leave, so a crash in
 * between leaves it in two files, never in none, and [start] drops it from pending.json when it finds it settled. It
 * gets one outcome per run: from then on it only has to leave. A file that could not be read at start takes what it
 * missed as soon as it can be read.
 */
class RequestIntake(
    private val controller: PlaybackController,
    private val catalog: SpotifyCatalog,
    private val settings: SettingsStore,
    private val blacklist: BlacklistStore,
    private val rejected: RejectedStore,
    private val pending: PendingResolveStore,
    private val requestsOpen: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Follows `spotify.link/…` short links to the Spotify link behind them. */
    private val shortLinks: ShortLinkResolver,
    private val retryDelaysMs: List<Long> = listOf(5_000, 15_000, 30_000, 60_000), // then every 60 s
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val _pendingResolved =
        MutableSharedFlow<Pair<IncomingRequest, IntakeOutcome>>(extraBufferCapacity = Int.MAX_VALUE)

    /** A pending paid request settled (accepted or rejected): for its reply. */
    val pendingResolved: SharedFlow<Pair<IncomingRequest, IntakeOutcome>> = _pendingResolved.asSharedFlow()

    private val _records = MutableSharedFlow<IntakeRecord>(extraBufferCapacity = Int.MAX_VALUE)

    /**
     * Every outcome, for the Log: each [submit] and [rejectBeforeRules], each pending request when it settles, each
     * "Add anyway" and each request put back in the queue. It never drops or waits; it does not replay, so a listener
     * subscribes before [start].
     */
    val records: SharedFlow<IntakeRecord> = _records.asSharedFlow()

    private fun recorded(incoming: IncomingRequest, outcome: IntakeOutcome) {
        _records.tryEmit(IntakeRecord(incoming, outcome, clock()))
    }

    /** A donation or cheer that arrived but is no request ([reason]): only the Log hears of it. */
    fun recordIgnored(incoming: IncomingRequest, reason: IgnoredReason) {
        _records.tryEmit(IntakeRecord(incoming, IntakeOutcome.Ignored, clock(), reason))
    }

    /** Viewer id to when their last request was accepted. In memory only: a cooldown paces a stream, not restarts. */
    private val lastAccepted = ConcurrentHashMap<String, Long>()
    private val lookupLimit = LookupLimit(clock)
    private val retrying = ConcurrentHashMap.newKeySet<String>()

    /** Paid requests that wait to be listed ([saveRejectionLater]), by id. */
    private val savingRejection = ConcurrentHashMap<String, RejectedEntry>()

    /** The paid requests this run took on, whatever became of them: one found in pending.json is not taken on again. */
    private val taken = ConcurrentHashMap.newKeySet<String>()

    /** Paid requests of this run whose outcome is not on disk yet: only for these pending.json must be saved ([awaitSaved]). */
    private val unsettled = MutableStateFlow<Set<String>>(emptySet())

    /** Unsettled paid requests pending.json did not take: it could not be read at start. Guarded by itself. */
    private val notInPending = LinkedHashMap<String, IncomingRequest>()

    /** Bumped when Spotify answered a paid request: the ones that wait for it try again at once ([retryLater]). */
    private val spotifyAnswers = MutableStateFlow(0L)

    /** One waits for queue.json at a time ([awaitQueueSaved]). */
    private val queueSave = Mutex()

    /**
     * Requests a block takes out of the queue as soon as it can ([leaveQueue]). Each leaves this set when it left the
     * queue, or when it plays after all: Spotify took it, or the streamer let it in ([addAnyway]).
     */
    private val leaving = ConcurrentHashMap.newKeySet<String>()

    /** Entries "Add anyway" queued: they leave the Rejected list once queue.json has their request. Guarded by itself. */
    private val addedAnyway = HashSet<String>()

    private val _addAnywayLookups = MutableStateFlow<Map<String, AddAnywayLookup>>(emptyMap())

    /** The Rejected entries whose song [addAnyway] looks up now, or could not find, by id. */
    val addAnywayLookups: StateFlow<Map<String, AddAnywayLookup>> = _addAnywayLookups.asStateFlow()

    /** How many paid rejections wait to be saved later ([saveRejectionLater]). */
    private val rejectionsWaiting = MutableStateFlow(0)

    /** Bumped to make every waiting rejection try again at once ([awaitRejectionsSavedLater]). */
    private val retryRejectionsNow = MutableStateFlow(0L)

    /**
     * Resumes the paid requests the last run did not settle, as soon as pending.json can be read. When blacklist.json
     * could not be read, what it blocks and was let in meanwhile leaves the queue once it can. From now on a request that
     * Spotify takes but does not play gets out of the way of the others ([giveUp]), and one that was blocked while Spotify
     * had it leaves when it comes back ([sweepReturned]).
     */
    fun start() {
        scope.launch {
            rejected.loadFailed.first { !it } // it lists what is given up
            controller.stuck.filterNotNull().collect(::giveUp)
        }
        scope.launch {
            rejected.loadFailed.first { !it }
            controller.blockedReturns.collect(::sweepReturned)
        }
        if (blacklist.loadFailed.value) {
            scope.launch {
                blacklist.loadFailed.first { !it }
                rejected.loadFailed.first { !it } // it lists what leaves
                sweepBlockedViewers()
                sweepBlockedTracks()
                sweepBlockedArtists()
            }
        }
        scope.launch {
            pending.loadFailed.first { !it }
            val s = controller.loadedSnapshot()
            for (left in pending.pending.value) {
                when {
                    !taken.add(left.id) -> Unit
                    // Settled, but the app ended before it left the file.
                    s.has(left.id) || isRejected(left.id) -> pending.remove(left.id)
                    else -> retryLater(left)
                }
            }
        }
    }

    suspend fun submit(incoming: IncomingRequest): IntakeOutcome = decide(incoming).also { recorded(incoming, it) }

    private suspend fun decide(incoming: IncomingRequest): IntakeOutcome {
        if (incoming.payment == null) return decideFree(incoming)
        // What is answered at once needs no keeping, unless it is in pending.json already ([keepUntilSubmitted]).
        if (!needsLookup(incoming) && incoming.id !in taken) {
            return answer(incoming) ?: reject(incoming, RejectReason.SpotifyUnavailable, null)
        }
        taken.add(incoming.id)
        keepPending(incoming)
        var outcome: IntakeOutcome? = null
        try {
            outcome = answer(incoming)
        } finally {
            // Also when the lookup was cut off (its source stopped) or broke: a paid request is always tried again.
            if (outcome == null) retryLater(incoming) else settled(incoming.id, outcome)
        }
        return outcome ?: IntakeOutcome.Pending
    }

    /**
     * What needs no song is looked at before Spotify is asked for it, so a free request that is refused anyway costs no
     * call; [process] looks at everything again. One that is here already is left alone, also when requests closed since.
     * A viewer who keeps asking in chat for what is not let in is held back ([LookupLimit]): told so once, then ignored.
     */
    private suspend fun decideFree(incoming: IncomingRequest): IntakeOutcome {
        // Never who redeemed Channel Points: they are always answered, and get their points back.
        val chatter = incoming.requester.twitchUserId?.takeIf { incoming.source == RequestSource.CHAT }
        chatter?.let(lookupLimit::heldMs)?.let { return IntakeOutcome.Rejected(RejectReason.Cooldown(it, heldBack = true), null, listed = false) }
        val needsLookup = needsLookup(incoming)
        if (needsLookup) {
            val snapshot = controller.loadedSnapshot()
            if (!snapshot.has(incoming.id)) {
                RuleEngine.decideWithoutSong(incoming.requester, ruleContext(snapshot, incoming.requester))
                    ?.let { return reject(incoming, it, null) }
                chatter?.let(lookupLimit::holdBack)?.let { return reject(incoming, RejectReason.Cooldown(it, heldBack = true), null) }
            }
        }
        val outcome = answer(incoming) ?: reject(incoming, RejectReason.SpotifyUnavailable, null)
        if (needsLookup && chatter != null) lookupLimit.lookedUp(chatter, accepted = outcome is IntakeOutcome.Accepted)
        return outcome
    }

    /** What becomes of [incoming] now; null while Spotify cannot be reached. */
    private suspend fun answer(incoming: IncomingRequest): IntakeOutcome? = when (val resolved = resolve(incoming)) {
        is Resolved.Found -> process(incoming, resolved.track)
        is Resolved.Fail -> reject(incoming, resolved.reason, null)
        Resolved.Ignore -> IntakeOutcome.Ignored
        Resolved.Unavailable -> null
    }

    /**
     * For a source that handles its paid requests one at a time: keeps [incoming] in pending.json from its arrival,
     * while it waits for its turn. The source then calls [submit], or [keepForLater] when it stops first. Only for what
     * it would [submit]: one it refuses before the rules goes to [rejectBeforeRules].
     */
    fun keepUntilSubmitted(incoming: IncomingRequest) {
        taken.add(incoming.id)
        keepPending(incoming)
    }

    /**
     * [keepUntilSubmitted]'s counterpart for a request its source refuses before the rules: lists [incoming] from its
     * arrival, without its track. The source hands what this returns to [finishRefused] when it is its turn, or to
     * [recordRefused] when it stops first. It is known from now on ([isKnown]), so once dismissed it stays gone.
     */
    fun listUntilFinished(incoming: IncomingRequest, reason: RejectReason): IntakeOutcome.Rejected {
        taken.add(incoming.id)
        return reject(incoming, reason, null)
    }

    /**
     * True when the request with [id], which [keepUntilSubmitted] keeps, was here already after all ([isKnownNow] could
     * not tell: the queue or the Rejected list was not read yet). It leaves pending.json again: do not [submit] it.
     */
    suspend fun letGoIfKnown(id: String): Boolean {
        val known = controller.loadedSnapshot().has(id) || isRejected(id)
        if (known) settled(id, IntakeOutcome.Ignored)
        return known
    }

    /**
     * For a source that stops with a paid request it did not get to: like [keepUntilSubmitted], but the intake tries
     * [incoming] itself, on the retry schedule or at the next start. It returns at once, so it works while the app
     * closes; [listRefused] is its counterpart for one that is refused before the rules.
     */
    fun keepForLater(incoming: IncomingRequest) {
        keepUntilSubmitted(incoming)
        retryLater(incoming)
    }

    /**
     * Lists a request its source refuses before the rules (Bits below the minimum), with its track when the link
     * resolves now, so the row can "Add anyway". When Spotify cannot be reached, or the link is no track, it is listed
     * without one ([canAddAnyway]). It is listed before the lookup, so nothing is lost when that is cut
     * off; never in pending.json, as the rules alone could let it in at the next start.
     */
    suspend fun rejectBeforeRules(incoming: IncomingRequest, reason: RejectReason): IntakeOutcome.Rejected =
        finishRefused(incoming, reject(incoming, reason, null))

    /**
     * What [rejectBeforeRules] does once [incoming] is [listed]: its track is looked up and the Log hears of it. An entry
     * the streamer dismissed meanwhile stays gone.
     */
    suspend fun finishRefused(incoming: IncomingRequest, listed: IntakeOutcome.Rejected): IntakeOutcome.Rejected {
        var outcome = listed
        try {
            (resolve(incoming) as? Resolved.Found)?.track?.let { track ->
                val request = buildRequest(incoming, track)
                savingRejection.computeIfPresent(incoming.id) { _, entry -> entry.copy(request = request) }
                rejected.setRequest(incoming.id, request)
                outcome = outcome.copy(track = track)
            }
        } finally {
            recorded(incoming, outcome)
        }
        return outcome
    }

    /**
     * [finishRefused] for a source that stops: only the Log hears of it, as Spotify may not answer before the app has
     * closed. It is not listed again: the streamer may have dismissed it.
     */
    fun recordRefused(incoming: IncomingRequest, listed: IntakeOutcome.Rejected) = recorded(incoming, listed)

    /**
     * Returns once everything decided so far is on disk: the queue, the Rejected list and the requests waiting for
     * Spotify. A source saves what it has handled (a donation cursor) only after this, so a crash in between makes it
     * fetch the item again (and [isKnown] drops it), never skip it. A pending.json that cannot be saved holds it up
     * only while a request has no other file yet. What a file that could not be read at start did not take yet is not
     * waited for ([awaitPendingSavedLater], [awaitRejectionsSavedLater]): that could take for ever.
     */
    suspend fun awaitSaved() {
        rejected.awaitSaved()
        merge(unsettled.filter { it.isEmpty() }.map { }, flow { emit(pending.awaitSaved()) }).first() // whichever is first
        controller.awaitSaved()
    }

    /**
     * [awaitSaved] for a [source] that can fetch what it handed over again: false, without waiting, while a paid request
     * of its own is only in memory, as a file that could not be read at start did not take it yet. The source saves its
     * cursor only when this is true, and asks again later: a crash meanwhile makes it fetch that request again. One of
     * another source does not count: a cursor that stays behind cannot bring that back, only what is settled already,
     * like a request the streamer took out of the queue.
     */
    suspend fun awaitAllSaved(source: RequestSource): Boolean {
        // Looked at before the wait: what leaves these two is given to its file first, and that is waited for.
        if (savingRejection.values.any { it.source == source }) return false
        if (synchronized(notInPending) { notInPending.values.any { it.source == source } }) return false
        awaitSaved()
        return true
    }

    /**
     * Quit and Windows shutting down: the paid rejections that wait to be saved later (their file could not be read at
     * start) try again at once, and this returns once none waits any more. Bound it with a timeout: while the file
     * stays unreadable it does not return. Not part of [awaitSaved], which a donation source awaits for every donation.
     */
    suspend fun awaitRejectionsSavedLater() {
        retryRejectionsNow.update { it + 1 }
        rejectionsWaiting.first { it == 0 }
        rejected.awaitSaved()
    }

    /**
     * Like [awaitRejectionsSavedLater], for paid requests that wait for Spotify and are not in pending.json yet (it
     * could not be read at start): returns once it has them.
     */
    suspend fun awaitPendingSavedLater() {
        if (synchronized(notInPending) { notInPending.isEmpty() }) return
        savePendingLater()
        pending.awaitSaved()
    }

    /**
     * True when a request with [id] is already here: queued, handed over, playing, played, in the Rejected list (or
     * about to be) or waiting for Spotify, or a paid one this run took on before. A source that may see the same item
     * twice (a catch-up after a restart) checks this first.
     */
    suspend fun isKnown(id: String): Boolean = isKnownHere(id) || controller.loadedSnapshot().has(id)

    /**
     * [isKnown] without waiting: false for a request in a queue that is not loaded yet, or that changes places in it
     * right now. A source that goes on with what this does not know asks [letGoIfKnown] later.
     */
    fun isKnownNow(id: String): Boolean = isKnownHere(id) || controller.snapshot().has(id)

    /** The intake's own side of [isKnown]. */
    private fun isKnownHere(id: String): Boolean =
        id in taken || savingRejection.containsKey(id) || isRejected(id) ||
            pending.pending.value.any { it.id == id }

    private fun isRejected(id: String): Boolean =
        rejected.entries.value.any { it.id == id || it.request?.hasId(id) == true }

    /** The queue's side of [isKnown]. */
    private fun PlaybackSnapshot.has(id: String): Boolean = queue.any { it.hasId(id) } || isWithSpotify(id)

    /** Handed over, playing or played: it cannot be taken back. */
    private fun PlaybackSnapshot.isWithSpotify(id: String): Boolean =
        handedOver?.hasId(id) == true || playing?.hasId(id) == true || history.any { it.request.hasId(id) }

    /**
     * True when the rejection is in the Rejected list, or is a paid one that will be (it is saved again on the retry
     * schedule until it is). False for what is not listed: free requests of blocked viewers, and free rejections
     * that could not be saved.
     */
    private fun record(incoming: IncomingRequest, reason: RejectReason, track: Track?): Boolean {
        if (!isListed(incoming.payment, incoming.requester)) return false
        val entry = RejectedEntry(
            id = incoming.id,
            request = track?.let { buildRequest(incoming, it) },
            input = incoming.input,
            requester = incoming.requester,
            source = incoming.source,
            payment = incoming.payment,
            reason = reason,
            atEpochMs = clock(),
            refunded = isManagedChannelPoints(incoming.sourceRef),
        )
        if (rejected.add(entry)) return true
        if (entry.payment == null) return false
        saveRejectionLater(entry)
        return true
    }

    /** Saves a paid rejection that could not be written yet, on the retry schedule. */
    private fun saveRejectionLater(entry: RejectedEntry) {
        if (savingRejection.putIfAbsent(entry.id, entry) != null) return
        rejectionsWaiting.update { it + 1 }
        scope.launch {
            try {
                var attempt = 0
                while (true) {
                    val seen = retryRejectionsNow.value
                    // The retry schedule, cut short by [awaitRejectionsSavedLater].
                    withTimeoutOrNull(retryDelaysMs.getOrElse(attempt) { retryDelaysMs.lastOrNull() ?: 60_000L }) {
                        retryRejectionsNow.first { it != seen }
                    }
                    attempt++
                    if (rejected.add(savingRejection.getValue(entry.id))) return@launch
                }
            } finally {
                savingRejection.remove(entry.id)
                rejectionsWaiting.update { it - 1 }
            }
        }
    }

    /**
     * "Add anyway": queues the rejected request past the rules, and takes it off the list once the queue is saved, so
     * it is always in one of the two files. A block still waiting to take it out of the queue leaves it alone, and so do
     * later ones. Points that went back stay with the viewer: it no longer refers to its redemption. One that was put back
     * and waits under another id is not added a second time. Asked again before the entry is gone, it does nothing. One
     * without its song ([canAddAnyway]) is looked up first ([addAnywayLookups]).
     */
    fun addAnyway(entryId: String) {
        val entry = rejected.entries.value.firstOrNull { it.id == entryId } ?: return
        val listed = entry.request ?: return lookUpToAdd(entry)
        val request = listed.copy(rulesWaived = true, sourceRef = listed.sourceRef.takeUnless { entry.refunded })
        if (!synchronized(addedAnyway) { addedAnyway.add(entryId) }) return
        leaving.remove(entryId) // before the add: what a block took out just before this is added again
        controller.enqueue(request)
        scope.launch {
            awaitQueueSaved()
            synchronized(addedAnyway) { if (addedAnyway.remove(entryId)) rejected.remove(entryId) }
        }
        recordAdded(
            IncomingRequest(
                id = request.origin, input = entry.input, linkOnly = false, requester = entry.requester, source = entry.source,
                payment = entry.payment, sourceRef = listed.sourceRef, receivedAtEpochMs = entry.atEpochMs,
            ),
            request,
        )
    }

    /** Finds the song of [entry], which then goes on in [addAnyway]; when there is none the entry stays, and says why. */
    private fun lookUpToAdd(entry: RejectedEntry) {
        if (!entry.canAddAnyway) return
        val before = _addAnywayLookups.getAndUpdate { it + (entry.id to AddAnywayLookup.LookingUp) }
        if (before[entry.id] == AddAnywayLookup.LookingUp) return
        val incoming = IncomingRequest(
            id = entry.id, input = entry.input, linkOnly = false, requester = entry.requester,
            source = entry.source, payment = entry.payment, receivedAtEpochMs = entry.atEpochMs,
        )
        scope.launch {
            val resolved = try {
                resolve(incoming)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Resolved.Unavailable
            }
            val failed = when (resolved) {
                is Resolved.Found -> null
                is Resolved.Fail -> resolved.reason
                Resolved.Ignore -> RejectReason.NoMatch
                Resolved.Unavailable -> RejectReason.SpotifyUnavailable
            }
            if (resolved is Resolved.Found) rejected.setRequest(entry.id, buildRequest(incoming, resolved.track))
            _addAnywayLookups.update { all ->
                val stillListed = rejected.entries.value.any { it.id == entry.id }
                if (failed != null && stillListed) all + (entry.id to AddAnywayLookup.Failed(failed)) else all - entry.id
            }
            if (failed == null) addAnyway(entry.id)
        }
    }

    /** The streamer's own add from Home: queued at the end, past the rules, and reported like any other request. */
    fun addOwn(request: Request) {
        controller.enqueue(request)
        recordAdded(incomingOf(request), request)
    }

    /** Undoes a removal: [removed] goes back to its place in the queue. */
    fun putBack(removed: RemovedRequest) = putBack(removed.request, removed.place)

    /**
     * A request that has [played] goes first in the queue, to play again. The streamer asks for it, so no rule or block
     * takes it out, as after "Add anyway".
     */
    fun playAgain(played: Request) = putBack(played.copy(rulesWaived = true, createdAtEpochMs = clock()), place = null)

    /**
     * Queues [request] again with its requester, source and payment, but under a new id and without its redemption: that was
     * settled when it left the queue or played, which is final. Nothing changes when it waits already.
     */
    private fun putBack(request: Request, place: QueuePlace?) {
        val back = request.copy(id = newId(), originId = request.origin, sourceRef = null)
        controller.putBack(back, place)
        scope.launch {
            awaitQueueSaved() // the Log hears of the removal once that is saved: this comes after it
            val position = controller.loadedSnapshot().queue.indexOfFirst { it.id == back.id } + 1
            if (position > 0) recorded(incomingOf(back), IntakeOutcome.Accepted(back, position, waitMs = 0))
        }
    }

    /** [request] as it came in, for the Log: under the id of its row. */
    private fun incomingOf(request: Request) = IncomingRequest(
        id = request.origin, input = request.track.uri, linkOnly = false, requester = request.requester,
        source = request.source, payment = request.payment, sourceRef = request.sourceRef,
        receivedAtEpochMs = request.createdAtEpochMs,
    )

    /** Reports [request], just enqueued, with where it went (a later read of the same lock-guarded state). */
    private fun recordAdded(incoming: IncomingRequest, request: Request) {
        scope.launch {
            val position = controller.loadedSnapshot().queue.indexOfFirst { it.origin == request.origin } + 1
            recorded(incoming, IntakeOutcome.Accepted(request, position, waitMs = 0))
        }
    }

    /**
     * Takes a rejected request off the list. Returns it for [restore]; null when there is nothing to undo: it was gone, or it
     * is in the queue already ("Add anyway").
     */
    fun dismiss(entryId: String): DismissedEntry? = synchronized(addedAnyway) {
        _addAnywayLookups.update { it - entryId }
        rejected.take(entryId)?.takeUnless { entryId in addedAnyway }
    }

    /** Undoes a [dismiss]: the entry is back in its place in the Rejected list. */
    fun restore(dismissed: DismissedEntry) {
        rejected.putBack(dismissed)
    }

    /**
     * [rejectBeforeRules] for a source that stops: lists [incoming] at once, without its track, as Spotify may not answer
     * before the app has closed.
     */
    fun listRefused(incoming: IncomingRequest, reason: RejectReason) {
        recorded(incoming, reject(incoming, reason, null))
    }

    suspend fun blockTrack(track: Track, by: String?): Boolean {
        if (!blacklist.addTrack(track, by, clock())) return false
        sweepBlockedTracks()
        return true
    }

    suspend fun blockArtist(id: String?, name: String, by: String?): Boolean {
        if (!blacklist.addArtist(id, name, by, clock())) return false
        sweepBlockedArtists()
        return true
    }

    suspend fun blockViewer(userId: String, login: String, by: String?): Boolean {
        if (!blacklist.addViewer(userId, login, by, clock())) return false
        sweepBlockedViewers()
        return true
    }

    /** Whether [viewer] is on the blacklist. */
    fun isBlocked(viewer: Requester): Boolean = blacklist.blacklist.value.blocksViewer(viewer)

    private suspend fun sweepBlockedTracks() =
        sweep(RejectReason.TrackBlocked) { r -> blacklist.blacklist.value.blocksTrack(r.track) }

    private suspend fun sweepBlockedArtists() =
        sweep(RejectReason.ArtistBlocked) { r -> blacklist.blacklist.value.blocksArtistOf(r.track) }

    private suspend fun sweepBlockedViewers() =
        sweep(RejectReason.ViewerBlocked) { r -> blacklist.blacklist.value.blocksViewer(r.requester) }

    /**
     * Moves the queued viewer requests that [matches] to the Rejected list, before it returns (a skip right after a
     * block must not hand one of them over). Own and "added anyway" ones stay.
     */
    private suspend fun sweep(reason: RejectReason, matches: (Request) -> Boolean) {
        val ids = controller.loadedSnapshot().queue
            .filter { it.isViewerRequest && matches(it) && listedToLeave(it, reason) }
            .mapTo(HashSet()) { it.id }
        leaveQueueOnceListed(ids)
    }

    /**
     * The block left the requests with [ids] alone, as Spotify had them. They came back without having played, so they go to
     * the Rejected list after all.
     */
    private suspend fun sweepReturned(ids: Set<String>) {
        val leave = controller.loadedSnapshot().queue.filter { request ->
            request.id in ids && blacklist.blacklist.value.blockOf(request)?.let { listedToLeave(request, it) } == true
        }
        leaveQueueOnceListed(leave.mapTo(HashSet()) { it.id })
    }

    /** [listedOrNeedNot], and [request] is [leaving] from now on. An entry [addAnyway] was about to take off stays. */
    private fun listedToLeave(request: Request, reason: RejectReason): Boolean = synchronized(addedAnyway) {
        addedAnyway.remove(request.id)
        listedOrNeedNot(request, reason).also { if (it) leaving += request.id }
    }

    /**
     * [leaveQueue], once the Rejected entries of [ids] are on disk: a request whose entry cannot be saved yet stays
     * queued (and leaves later, in the background, once it is), and a crash in between leaves a duplicate, never a
     * loss. Waits at most [SWEEP_SAVE_WAIT_MS], so a failing disk never holds a block up.
     */
    private suspend fun leaveQueueOnceListed(ids: Set<String>) {
        if (ids.isEmpty()) return
        if (withTimeoutOrNull(SWEEP_SAVE_WAIT_MS) { rejected.awaitSaved() } != null) {
            leaveQueue(ids)
        } else {
            scope.launch {
                rejected.awaitSaved()
                leaveQueue(ids)
            }
        }
    }

    /**
     * Takes the [leaving] requests with [ids] out of the queue. One that is being sent to Spotify right now is looked
     * at again in the background: it leaves when Spotify refuses it, and otherwise plays after all.
     */
    private suspend fun leaveQueue(ids: Set<String>) {
        if (tryLeaveQueue(ids)) return
        scope.launch {
            do delay(HAND_OVER_CHECK_MS) while (!tryLeaveQueue(ids))
        }
    }

    /** True once none of [ids] is [leaving] any more. The entry of one that Spotify took leaves Rejected again. */
    private suspend fun tryLeaveQueue(ids: Set<String>): Boolean {
        // Asked under the queue's lock, so an "Add anyway" comes either before this or after the removal.
        controller.removeMatching(RemoveReason.Blacklisted) { queue -> queue.filter { it.id in ids && leaving.remove(it.id) } }
        if (ids.none { it in leaving }) return true
        val s = controller.loadedSnapshot()
        ids.filter { id -> s.queue.none { it.id == id } }.forEach { id ->
            if (leaving.remove(id) && s.isWithSpotify(id)) rejected.remove(id)
        }
        return ids.none { it in leaving }
    }

    /**
     * The streamer blocked something from the queue row of [id]: that request leaves the queue too, also when the
     * sweep left it (the streamer's own add, which simply goes, or one let in anyway, which is listed like a swept
     * one: a paid request is never just dropped).
     */
    suspend fun removeBlocked(id: String, reason: RejectReason) {
        val request = controller.loadedSnapshot().queue.firstOrNull { it.id == id } ?: return
        if (request.source == RequestSource.MANUAL) {
            leaving += id
            leaveQueue(setOf(id))
        } else if (listedToLeave(request, reason)) {
            leaveQueueOnceListed(setOf(id))
        }
    }

    /**
     * Spotify took [request] but does not play it: as soon as another request waits for it, it goes to the Rejected list, and
     * once it is on disk there it makes way. It stays with Spotify when it shows up meanwhile or nobody waits for it any more
     * (then its entry leaves again), and also when the streamer took its entry off or let it in ([addAnyway]) before that.
     */
    private suspend fun giveUp(request: Request) {
        while (controller.awaitInTheWay(request.id)) {
            val listed = synchronized(addedAnyway) {
                addedAnyway.remove(request.id)
                listedOrNeedNot(request, RejectReason.Unplayable)
            }
            if (!listed) return
            rejected.awaitSaved()
            var agreed = true
            val gone = controller.giveUp(request.id) {
                agreed = synchronized(addedAnyway) { request.id !in addedAnyway } &&
                    (isRejected(request.id) || !isListed(request.payment, request.requester))
                agreed
            }
            if (gone || !agreed) return
            rejected.remove(request.id)
        }
    }

    /**
     * Lists a request that leaves the queue for [reason]: true once it is listed or needs no entry (a free request of
     * a blocked viewer); false while rejected.json could not be read yet (the request then stays queued).
     */
    private fun listedOrNeedNot(request: Request, reason: RejectReason): Boolean =
        !isListed(request.payment, request.requester) || rejected.add(
            RejectedEntry(
                id = request.id,
                request = request,
                input = "${request.track.artists.joinToString(", ")} - ${request.track.name}",
                requester = request.requester,
                source = request.source,
                payment = request.payment,
                reason = reason,
                atEpochMs = clock(),
                refunded = isManagedChannelPoints(request.sourceRef),
            ),
        )

    private sealed interface Resolved {
        data class Found(val track: Track) : Resolved
        data class Fail(val reason: RejectReason) : Resolved
        data object Ignore : Resolved
        data object Unavailable : Resolved
    }

    /** Whether [resolve] has to ask Spotify (or follow a short link); the rest is answered at once. */
    private fun needsLookup(incoming: IncomingRequest): Boolean = when (classifySpotifyInput(incoming.input)) {
        is SpotifyInput.TrackId, is SpotifyInput.ShortLink -> true
        is SpotifyInput.SearchText -> !incoming.linkOnly
        is SpotifyInput.ArtistId, is SpotifyInput.NotATrack, SpotifyInput.OtherLink, SpotifyInput.Empty -> false
    }

    private suspend fun resolve(incoming: IncomingRequest): Resolved =
        resolve(classifySpotifyInput(incoming.input), incoming).also {
            if (it is Resolved.Found && incoming.payment != null) spotifyAnswers.update { n -> n + 1 }
        }

    /**
     * A short link is a Spotify link (so a link-only cheer with one is a request): it is followed and what it leads to
     * is resolved. One that leads to no Spotify link is rejected; one that cannot be followed now counts as Spotify
     * being unreachable (a paid request waits and is tried again).
     */
    private suspend fun resolve(input: SpotifyInput, incoming: IncomingRequest): Resolved = when (input) {
        is SpotifyInput.TrackId -> when (val r = catalog.track(input.id)) {
            is SpotifyResult.Ok -> if (r.value.isPlayable) Resolved.Found(r.value) else Resolved.Fail(RejectReason.Unplayable)
            SpotifyResult.NotFound -> Resolved.Fail(RejectReason.NoMatch)
            else -> Resolved.Unavailable
        }
        is SpotifyInput.ArtistId -> Resolved.Fail(RejectReason.NotATrack("artist"))
        is SpotifyInput.NotATrack -> Resolved.Fail(RejectReason.NotATrack(input.kind))
        is SpotifyInput.ShortLink -> when (val target = followShortLink(input)) {
            is ShortLinkTarget.Link -> resolve(target.input, incoming)
            ShortLinkTarget.Unresolvable -> Resolved.Fail(RejectReason.ShortLinkUnresolved)
            ShortLinkTarget.Unreachable -> Resolved.Unavailable
        }
        is SpotifyInput.SearchText -> if (incoming.linkOnly) Resolved.Ignore else search(input.query)
        SpotifyInput.OtherLink ->
            if (incoming.linkOnly) Resolved.Ignore else Resolved.Fail(RejectReason.NotATrack(RejectReason.NotATrack.OTHER_LINK))
        SpotifyInput.Empty -> if (incoming.linkOnly) Resolved.Ignore else Resolved.Fail(RejectReason.NoMatch)
    }

    /** Where [link] leads; for the streamer's own add fields too. */
    suspend fun followShortLink(link: SpotifyInput.ShortLink): ShortLinkTarget = shortLinks.follow(link)

    private suspend fun search(query: String): Resolved = when (val r = catalog.searchTracks(query, 5)) {
        is SpotifyResult.Ok -> {
            val first = r.value.firstOrNull { it.isPlayable }
            when {
                first != null -> Resolved.Found(first)
                r.value.isEmpty() -> Resolved.Fail(RejectReason.NoMatch)
                else -> Resolved.Fail(RejectReason.Unplayable)
            }
        }
        SpotifyResult.NotFound -> Resolved.Fail(RejectReason.NoMatch)
        else -> Resolved.Unavailable
    }

    private fun buildRequest(incoming: IncomingRequest, track: Track) = Request(
        id = incoming.id,
        track = track,
        requester = incoming.requester,
        source = incoming.source,
        payment = incoming.payment,
        createdAtEpochMs = incoming.receivedAtEpochMs,
        sourceRef = incoming.sourceRef,
    )

    /** Runs the rules and the add as one step; the cooldown memory is updated in that same step. */
    private suspend fun process(incoming: IncomingRequest, track: Track): IntakeOutcome {
        val request = buildRequest(incoming, track)
        val viewerId = request.requester.twitchUserId
        val outcome = controller.submit(request) { snapshot ->
            val reason = if (request.isViewerRequest) RuleEngine.decide(request, ruleContext(snapshot, request.requester)) else null
            if (reason == null && viewerId != null) lastAccepted[viewerId] = clock()
            reason
        }
        return when (outcome) {
            is SubmitOutcome.Accepted -> IntakeOutcome.Accepted(request, outcome.position, outcome.waitMs)
            is SubmitOutcome.Rejected -> reject(incoming, outcome.reason, track)
        }
    }

    private fun ruleContext(snapshot: PlaybackSnapshot, requester: Requester) = RuleContext(
        rules = settings.settings.value.rules,
        requestsOpen = requestsOpen.value,
        snapshot = snapshot,
        lastAcceptedAtMs = requester.twitchUserId?.let { lastAccepted[it] },
        blacklist = blacklist.blacklist.value,
        nowMs = clock(),
    )

    private fun reject(incoming: IncomingRequest, reason: RejectReason, track: Track?): IntakeOutcome.Rejected {
        val listed = record(incoming, reason, track)
        return IntakeOutcome.Rejected(reason, track, listed, notSaved = !listed && isListed(incoming.payment, incoming.requester))
    }

    /** Every rejection is listed except free requests of blocked viewers. */
    private fun isListed(payment: Payment?, requester: Requester) =
        payment != null || !blacklist.blacklist.value.blocksViewer(requester)

    private fun isManagedChannelPoints(sourceRef: String?) = ChannelPointsRef.parse(sourceRef)?.managed == true

    /**
     * Tries a pending paid request again on [retryDelaysMs] (then every 60 s, and at once when Spotify answers another
     * one) until it has an outcome, which is reported at once. A lookup that breaks counts as no answer.
     */
    private fun retryLater(incoming: IncomingRequest) {
        if (!retrying.add(incoming.id)) return
        var seen = spotifyAnswers.value
        scope.launch {
            try {
                var attempt = 0
                while (true) {
                    withTimeoutOrNull(retryDelaysMs.getOrElse(attempt) { retryDelaysMs.lastOrNull() ?: 60_000L }) {
                        spotifyAnswers.first { it != seen }
                    }
                    attempt++
                    seen = spotifyAnswers.value
                    val outcome = try {
                        answer(incoming)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    _pendingResolved.tryEmit(incoming to outcome)
                    recorded(incoming, outcome)
                    settled(incoming.id, outcome)
                    return@launch
                }
            } finally {
                retrying.remove(incoming.id)
            }
        }
    }

    /** Puts [incoming] in pending.json, or while that file cannot be read, as soon as it can. */
    private fun keepPending(incoming: IncomingRequest) {
        unsettled.update { it + incoming.id }
        synchronized(notInPending) {
            if (pending.add(incoming)) return
            notInPending[incoming.id] = incoming
            if (notInPending.size > 1) return // the first one's coroutine takes this one along
        }
        scope.launch { savePendingLater() }
    }

    /** Hands pending.json what it did not take, once it can be read. */
    private suspend fun savePendingLater() {
        pending.loadFailed.first { !it }
        synchronized(notInPending) {
            notInPending.values.forEach { pending.add(it) }
            notInPending.clear()
        }
    }

    /** The paid request [id] has its [outcome]: it leaves pending.json once the file that holds it now is saved. */
    private fun settled(id: String, outcome: IntakeOutcome) {
        scope.launch {
            when (outcome) {
                is IntakeOutcome.Accepted -> awaitQueueSaved()
                is IntakeOutcome.Rejected -> {
                    rejectionsWaiting.first { it == 0 }
                    rejected.awaitSaved()
                }
                IntakeOutcome.Ignored, IntakeOutcome.Pending -> Unit // kept nowhere else
            }
            unsettled.update { it - id }
            synchronized(notInPending) { notInPending.remove(id) }
            pending.loadFailed.first { !it }
            pending.remove(id)
        }
    }

    /**
     * Returns once the queue as it is now is in queue.json, also when it could not be read yet. One waits at a time:
     * while saving fails, each would write the file every second.
     */
    private suspend fun awaitQueueSaved() = queueSave.withLock {
        controller.loadedSnapshot()
        controller.awaitSaved()
    }
}

/** How long a blacklist sweep waits for its Rejected entries to reach disk before the request leaves in the background. */
private const val SWEEP_SAVE_WAIT_MS = 2_000L

/** How often a blocked request that is being sent to Spotify is looked at again. */
private const val HAND_OVER_CHECK_MS = 250L
