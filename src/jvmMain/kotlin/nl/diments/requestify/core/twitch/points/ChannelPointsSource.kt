package nl.diments.requestify.core.twitch.points

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nl.diments.requestify.core.intake.IncomingRequest
import nl.diments.requestify.core.intake.IntakeOutcome
import nl.diments.requestify.core.intake.RequestIntake
import nl.diments.requestify.core.model.ChannelPointsRef
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.playback.PlaybackController
import nl.diments.requestify.core.playback.RequestEvent
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.twitch.Redemption
import nl.diments.requestify.core.twitch.RedemptionStatus
import nl.diments.requestify.core.twitch.TwitchApi
import nl.diments.requestify.core.twitch.TwitchResult
import nl.diments.requestify.core.twitch.chat.ChatCommand
import nl.diments.requestify.core.twitch.chat.ChatReplies
import nl.diments.requestify.core.twitch.chat.ChatReplySender
import nl.diments.requestify.core.twitch.chat.parseChatCommand
import nl.diments.requestify.core.twitch.eventsub.EventSubClient
import nl.diments.requestify.core.twitch.eventsub.EventSubEvent

/**
 * Turns Channel Points redemptions of the linked reward into requests while Channel Points are switched on, and
 * settles each redemption of Requestify's own reward ([ChannelPointsRef.managed]) through the [outbox]:
 *
 * - **Unfulfilled** while its request waits, also while it is handed over to Spotify (it can still come back).
 * - **Fulfilled** when it starts playing ([RequestEvent.Started]).
 * - **Canceled** (refunded) when it is rejected (closed requests included), and when it leaves the queue without
 *   playing ([RequestEvent.Removed]: X, `!wrongsong`, `!remove`, blacklist sweep, end-of-stream clear).
 * - **A refund is final:** a redemption refunded in this run is never fulfilled afterwards, also when the streamer
 *   lets the rejected request in anyway and it plays (the viewer was told the points came back).
 *
 * Two parts, started separately by the wiring:
 * - [startLifecycle], **once when the app starts**, before anything can change the queue (before
 *   `PlaybackController.start()` and before the UI is shown), and [stopLifecycle] only at exit: it turns the
 *   controller's [RequestEvent]s into outbox entries, whatever the Twitch login, and also while Channel Points are
 *   switched off (the redemptions still waiting stay refundable). It needs no login: the outbox keeps the entries
 *   until it can send them.
 * - [startSession] / [stopSession] **with the Twitch session** (logged in, EventSub running): new redemptions and
 *   catch-up. [startSession] also starts the lifecycle part when it is not running yet; [stopSession] leaves it
 *   running.
 *
 * A directly linked reward that Requestify did not create (`cpx:` refs) never reaches the outbox (Twitch refuses its
 * updates), is not caught up (Twitch does not list it), and no reply claims a refund for it.
 *
 * Replies are plain chat messages (a redemption has no chat message to reply to) starting with "@name", saying it was
 * added or why not; nothing for a blocked viewer.
 *
 * **Catch-up** ([catchUp]: on [startSession], after every fresh EventSub session, whose events in between are lost,
 * after another reward was linked and when Channel Points are switched on) reads the reward's unfulfilled redemptions
 * and settles each by what the app knows of it: queued, handed over or in the outbox: left alone; playing or in
 * history: fulfilled (unless refunded); known in this run (handled, settled or sent) but gone from the queue without
 * playing: refunded; otherwise a new redemption. While Twitch does not answer it is tried again.
 *
 * Redemptions and catch-ups are handled one at a time, in order, and each redemption once. None is judged before
 * [openKnown], for at most [OPEN_KNOWN_WAIT_MS]: a refund because requests are closed is final, and right after a
 * restart they are closed only until Twitch says the stream is live.
 */
class ChannelPointsSource(
    private val events: Flow<EventSubEvent>,
    private val freshSessions: Flow<Unit>,
    private val intake: RequestIntake,
    private val controller: PlaybackController,
    private val api: TwitchApi,
    private val outbox: RedemptionOutbox,
    private val settings: SettingsStore,
    private val replies: ChatReplies,
    private val sender: ChatReplySender,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Fires when another reward was linked and its events are heard from now on. */
    private val rewardSubscribed: Flow<Unit> = emptyFlow(),
    /** Whether closed requests are a decision ([nl.diments.requestify.core.stream.RequestsGate.openKnown]). */
    private val openKnown: StateFlow<Boolean> = MutableStateFlow(true),
) {
    constructor(
        eventSub: EventSubClient,
        intake: RequestIntake,
        controller: PlaybackController,
        api: TwitchApi,
        outbox: RedemptionOutbox,
        settings: SettingsStore,
        replies: ChatReplies,
        sender: ChatReplySender,
        scope: CoroutineScope,
        clock: () -> Long,
        openKnown: StateFlow<Boolean>,
    ) : this(
        eventSub.events, eventSub.freshSessions, intake, controller, api, outbox, settings, replies, sender, scope, clock,
        eventSub.rewardSubscribed, openKnown,
    )

    private sealed interface Work {
        data class Redeem(val redemption: EventSubEvent.Redemption) : Work
        data object CatchUp : Work
    }

    private val lock = Any()
    private var lifecycle: Job? = null
    private var session: Job? = null

    /** One redemption or catch-up at a time. */
    private val turn = Mutex()

    /** Redemption ids handled, caught up or settled in this run. */
    private val known = RecentIds(KNOWN_IDS)

    /** Redemption ids refunded in this run: never fulfilled afterwards. */
    private val refunded = RecentIds(KNOWN_IDS)

    /**
     * Starts turning request events into outbox entries, for the whole app lifetime; does nothing when it runs
     * already. Call it once at app start, before anything can change the queue: the events do not replay.
     */
    fun startLifecycle() {
        synchronized(lock) { startLifecycleLocked() }
    }

    /** Only at app exit: request events after this are not settled (catch-up recovers them within this run). */
    fun stopLifecycle() {
        synchronized(lock) {
            lifecycle?.cancel()
            lifecycle = null
        }
    }

    /**
     * With the Twitch session: starts listening to redemptions, then catches up; also starts the lifecycle part when
     * it does not run yet. Safe before the controller has started or read its saved state: catch-up waits for it.
     */
    fun startSession() {
        synchronized(lock) {
            startLifecycleLocked()
            if (session?.isActive == true) return
            session = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                // All flows are subscribed before startSession() returns: none replays.
                val inbox = Channel<Work>(Channel.UNLIMITED)
                coroutineScope {
                    for (signal in listOf(freshSessions, rewardSubscribed, switchedOn())) {
                        launch(start = CoroutineStart.UNDISPATCHED) { signal.collect { inbox.trySend(Work.CatchUp) } }
                    }
                    inbox.trySend(Work.CatchUp)
                    launch { handleAll(inbox) }
                    try {
                        events.collect { event -> if (event is EventSubEvent.Redemption) inbox.trySend(Work.Redeem(event)) }
                    } finally {
                        inbox.close()
                    }
                }
            }
        }
    }

    /** The Twitch session ended: no redemptions or catch-ups until [startSession]. The lifecycle part keeps running. */
    fun stopSession() {
        synchronized(lock) {
            session?.cancel()
            session = null
        }
    }

    /** Caller holds [lock]. */
    private fun startLifecycleLocked() {
        if (lifecycle?.isActive == true) return
        lifecycle = scope.launch(start = CoroutineStart.UNDISPATCHED) { controller.events.collect { settle(it) } }
    }

    /**
     * Settles the linked reward's unfulfilled redemptions (Requestify's own reward only); see the class comment. Null
     * when nothing is left to ask Twitch; when it did not answer, how long to leave it alone before trying again (0:
     * it did not say).
     */
    suspend fun catchUp(): Long? {
        val channelPoints = settings.settings.value.twitch.channelPoints
        val rewardId = channelPoints.rewardId ?: return null
        if (!channelPoints.managed) return null
        turn.withLock {
            val waiting = when (val result = api.unfulfilledRedemptions(rewardId)) {
                is TwitchResult.Ok -> result.value
                TwitchResult.NotFound -> { // deleted on Twitch while nobody listened
                    markRemoved(rewardId)
                    return null
                }
                is TwitchResult.RateLimited -> return result.retryAfterMs
                // A login that is really dead ends the session, and this with it.
                is TwitchResult.Failed, TwitchResult.LoginNeeded -> return 0
                // These never change by themselves; a new login starts a new session.
                TwitchResult.LoggedOut, is TwitchResult.BadRequest, is TwitchResult.Forbidden -> return null
            }
            for (redemption in waiting) caughtUp(redemption)
        }
        return null
    }

    /** Channel Points going from off to on: what was redeemed before that still waits. */
    private fun switchedOn(): Flow<Unit> =
        settings.settings.map { it.twitch.channelPoints.enabled }.distinctUntilChanged().drop(1).filter { it }.map { }

    /**
     * The session's work, in order, once [openKnown]. A catch-up that Twitch did not answer comes back after a while
     * (5 s, doubling to 60 s) unless another one comes first; redemptions go on meanwhile.
     */
    private suspend fun handleAll(inbox: Channel<Work>) = coroutineScope {
        withTimeoutOrNull(OPEN_KNOWN_WAIT_MS) { openKnown.first { it } }
        var retry: Job? = null
        var failures = 0
        for (work in inbox) {
            when (work) {
                is Work.Redeem -> safely(Unit) { turn.withLock { redeemed(work.redemption) } }
                Work.CatchUp -> {
                    retry?.cancel()
                    val againAfterMs = safely(0L) { catchUp() }
                    if (againAfterMs == null) {
                        failures = 0
                        continue
                    }
                    val waitMs = maxOf(againAfterMs, RETRY_MS.getOrElse(failures++) { RETRY_MS.last() })
                    retry = launch {
                        delay(waitMs)
                        inbox.trySend(Work.CatchUp)
                    }
                }
            }
        }
    }

    /** [block], or [onError]: one broken redemption never ends the source; a catch-up settles it later. */
    private suspend fun <T> safely(onError: T, block: suspend () -> T): T = try {
        block()
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive() // only the session's own end ends it
        onError
    }

    /** Caller holds [turn]. */
    private suspend fun redeemed(event: EventSubEvent.Redemption) {
        val channelPoints = settings.settings.value.twitch.channelPoints
        if (!channelPoints.enabled || channelPoints.rewardId == null || event.rewardId != channelPoints.rewardId) return
        if (!known.add(event.id)) return
        submit(event.id, event.rewardId, event.userId, event.userLogin, event.userName, event.userInput, channelPoints.managed)
    }

    /** One unfulfilled redemption of Requestify's own reward. Caller holds [turn]. */
    private suspend fun caughtUp(redemption: Redemption) {
        val id = redemption.id
        val snapshot = controller.loadedSnapshot()
        val waits = (snapshot.queue + listOfNotNull(snapshot.handedOver)).any { isFor(it, id) }
        val played = snapshot.playing?.let { isFor(it, id) } == true || snapshot.history.any { isFor(it.request, id) }
        when {
            waits || outbox.entries.value.any { it.redemptionId == id } -> known.add(id)
            played -> fulfil(redemption.rewardId, id)
            // Known in this run and gone without playing: it left the queue while nobody listened, or Twitch's list
            // was read just before its refund landed. Refunding again is harmless; running it through the rules is not.
            id in known || outbox.wasSent(id) -> refund(redemption.rewardId, id)
            !settings.settings.value.twitch.channelPoints.enabled -> Unit // new, but switched off: it waits
            else -> {
                known.add(id)
                submit(id, redemption.rewardId, redemption.userId, redemption.userLogin, redemption.userName,
                    redemption.userInput, managed = true)
            }
        }
    }

    /** Twitch no longer knows the reward: the card offers "Create again" (the reward is not recreated by itself). */
    private fun markRemoved(rewardId: String) {
        settings.tryUpdate { s ->
            val points = s.twitch.channelPoints
            if (points.rewardId != rewardId || points.rewardRemoved) {
                s
            } else {
                s.copy(twitch = s.twitch.copy(channelPoints = points.copy(rewardRemoved = true)))
            }
        }
    }

    private fun isFor(request: Request, redemptionId: String) =
        ChannelPointsRef.parse(request.sourceRef)?.redemptionId == redemptionId

    /** A new redemption: through the rules, refunded when rejected (own reward only), and answered in chat. */
    private suspend fun submit(
        redemptionId: String,
        rewardId: String,
        userId: String,
        userLogin: String,
        userName: String,
        userInput: String,
        managed: Boolean,
    ) {
        // Out of habit some viewers type "!sr" here too; it is no part of the song.
        val command = parseChatCommand(userInput, settings.settings.value.twitch.commands) as? ChatCommand.Request
        val incoming = IncomingRequest(
            id = redemptionId,
            input = command?.input ?: userInput,
            linkOnly = false,
            requester = Requester(userName, userLogin, userId),
            source = RequestSource.CHANNEL_POINTS,
            payment = null,
            sourceRef = ChannelPointsRef(rewardId, redemptionId, managed).format(),
            receivedAtEpochMs = clock(),
        )
        val outcome = intake.submit(incoming)
        val refundedNow = managed && outcome is IntakeOutcome.Rejected
        if (refundedNow) refund(rewardId, redemptionId)
        replies.outcome(outcome, "@$userName ", refundedPoints = refundedNow)?.let { sender.send(it, replyTo = null) }
    }

    /** A request of Requestify's own reward started playing, or left the queue without playing. */
    private fun settle(event: RequestEvent) {
        try {
            val request = when (event) {
                is RequestEvent.Started -> event.request
                is RequestEvent.Removed -> event.request
                is RequestEvent.HandedOver -> return // still refundable until it plays: nothing to settle yet
            }
            val ref = ChannelPointsRef.parse(request.sourceRef)?.takeIf { it.managed } ?: return
            when (event) {
                is RequestEvent.Started -> fulfil(ref.rewardId, ref.redemptionId)
                is RequestEvent.Removed -> refund(ref.rewardId, ref.redemptionId)
                is RequestEvent.HandedOver -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // never let one event end the collector
        }
    }

    /** Every refund goes through here: it is final. */
    private fun refund(rewardId: String, redemptionId: String) {
        known.add(redemptionId)
        refunded.add(redemptionId)
        outbox.enqueue(rewardId, redemptionId, RedemptionStatus.CANCELED)
    }

    /** Every fulfil goes through here: never for a redemption refunded in this run. */
    private fun fulfil(rewardId: String, redemptionId: String) {
        known.add(redemptionId)
        if (redemptionId in refunded) return
        outbox.enqueue(rewardId, redemptionId, RedemptionStatus.FULFILLED)
    }

    private companion object {
        const val KNOWN_IDS = 1_000
        const val OPEN_KNOWN_WAIT_MS = 30_000L
        val RETRY_MS = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
    }
}
