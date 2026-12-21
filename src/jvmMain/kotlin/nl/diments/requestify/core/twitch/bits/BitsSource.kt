package nl.diments.requestify.core.twitch.bits

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import nl.diments.requestify.core.intake.IncomingRequest
import nl.diments.requestify.core.intake.IntakeOutcome
import nl.diments.requestify.core.intake.RequestIntake
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.spotify.SpotifyInput
import nl.diments.requestify.core.spotify.classifySpotifyInput
import nl.diments.requestify.core.twitch.chat.ChatReplies
import nl.diments.requestify.core.twitch.chat.ChatReplySender
import nl.diments.requestify.core.twitch.eventsub.EventSubClient
import nl.diments.requestify.core.twitch.eventsub.EventSubEvent
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.bits_anonymous
import org.jetbrains.compose.resources.getString

/** Bits are link-only: a cheer without a Spotify link is just a cheer (a spotify.link short link counts). */
internal fun isBitsRequest(message: String): Boolean = when (classifySpotifyInput(message)) {
    is SpotifyInput.SearchText, SpotifyInput.Empty -> false
    else -> true
}

/**
 * Turns `channel.cheer` events into paid requests while Bits are switched on. Only a cheer with a Spotify link in its
 * message is a request (Bits are link-only; anything else is a plain cheer and ignored). With fewer Bits than the
 * minimum it is a rejected paid request: it goes to the Rejected list and the cheerer is told in chat.
 *
 * Replies are plain chat messages (not threaded: a cheer has no chat message to reply to), starting with "@name"; an
 * anonymous cheerer is shown as "Anonymous" and addressed by no name. A request that had to wait for Spotify is
 * answered when it settles (`pendingResolved`), the others at once. Cheers are handled one at a time, in order.
 *
 * Twitch keeps no history of cheers, so one that arrived is never dropped: what [stop] finds unhandled goes to the
 * intake too, which keeps it on disk.
 */
class BitsSource(
    private val events: Flow<EventSubEvent>,
    private val intake: RequestIntake,
    private val settings: SettingsStore,
    private val replies: ChatReplies,
    private val sender: ChatReplySender,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
) {
    constructor(
        eventSub: EventSubClient,
        intake: RequestIntake,
        settings: SettingsStore,
        replies: ChatReplies,
        sender: ChatReplySender,
        scope: CoroutineScope,
        clock: () -> Long,
    ) : this(eventSub.events, intake, settings, replies, sender, scope, clock)

    private val lock = Any()
    private var job: Job? = null

    /** The cheers the intake does not have yet, oldest first. Guarded by [lock]. */
    private val waiting = ArrayDeque<EventSubEvent.Cheer>()

    /** Tells the worker to look at [waiting] again. */
    private val arrived = Channel<Unit>(Channel.CONFLATED)

    /** The name an anonymous cheerer gets; in the app's language as soon as the source runs. */
    @Volatile
    private var anonymousName = "Anonymous"

    fun start() {
        synchronized(lock) {
            if (job?.isActive == true) return
            job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                // Both are subscribed before anything can arrive or settle (neither flow replays).
                launch(start = CoroutineStart.UNDISPATCHED) {
                    intake.pendingResolved.collect { (incoming, outcome) -> settled(incoming, outcome) }
                }
                launch { handleWaiting() }
                // Unconfined: a cheer is in [waiting] before the connection goes on, so a stop() right after finds it.
                launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                    events.collect { event -> if (event is EventSubEvent.Cheer) take(event) }
                }
            }
        }
    }

    /**
     * Stops listening. The cheers not handled yet are with the intake when this returns: at Quit no coroutine gets a
     * turn after it. The one being handled is there already.
     */
    fun stop() {
        val left = synchronized(lock) {
            job?.cancel()
            job = null
            waiting.toList().also { waiting.clear() }
        }
        left.forEach(::handOver)
    }

    private fun handOver(cheer: EventSubEvent.Cheer) {
        val twitch = settings.settings.value.twitch
        if (twitch.bitsEnabled && isBitsRequest(cheer.message) && cheer.bits >= twitch.bitsMinimum) {
            intake.keepForLater(incomingOf(cheer))
        } else {
            // One below the minimum is in the Rejected list before anything in here waits.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { handleSafely(cheer) }
        }
    }

    private fun take(cheer: EventSubEvent.Cheer) {
        synchronized(lock) { waiting.addLast(cheer) }
        arrived.trySend(Unit)
    }

    private suspend fun handleWaiting() {
        while (true) {
            // Here, as nothing may wait between taking a cheer out of [waiting] and handing it to the intake.
            anonymousName = getString(Res.string.bits_anonymous)
            val cheer = synchronized(lock) { waiting.removeFirstOrNull() }
            if (cheer == null) arrived.receive() else handleSafely(cheer)
        }
    }

    private suspend fun handleSafely(cheer: EventSubEvent.Cheer) {
        try {
            handle(cheer)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // one broken cheer never ends the source
        }
    }

    private suspend fun handle(cheer: EventSubEvent.Cheer) {
        val twitch = settings.settings.value.twitch
        if (!twitch.bitsEnabled) return
        val incoming = incomingOf(cheer)
        if (!isBitsRequest(cheer.message)) {
            intake.submit(incoming) // which ignores it and reports that for the Log; nothing is said in chat
            return
        }
        val outcome = if (cheer.bits < twitch.bitsMinimum) {
            // Listed with its track when the link resolves, so the streamer can still "Add anyway".
            intake.rejectBeforeRules(incoming, RejectReason.BelowMinimum(twitch.bitsMinimum))
        } else {
            intake.submit(incoming)
        }
        reply(incoming, outcome)
    }

    private fun incomingOf(cheer: EventSubEvent.Cheer) = IncomingRequest(
        id = cheer.messageId,
        input = cheer.message,
        linkOnly = true,
        requester = requesterOf(cheer),
        source = RequestSource.BITS,
        payment = Payment.Bits(cheer.bits),
        receivedAtEpochMs = clock(),
    )

    /** A paid request that waited for Spotify has settled. */
    private suspend fun settled(incoming: IncomingRequest, outcome: IntakeOutcome) {
        if (incoming.source != RequestSource.BITS) return
        try {
            reply(incoming, outcome)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // never let one reply end the collector
        }
    }

    private suspend fun reply(incoming: IncomingRequest, outcome: IntakeOutcome) {
        // A cheerer with no id is the anonymous one: addressed by no name.
        val mention = incoming.requester.takeIf { it.twitchUserId != null }?.let { "@${it.displayName} " }
        replies.outcome(outcome, mention, refundedPoints = false)?.let { sender.send(it, replyTo = null) }
    }

    private fun requesterOf(cheer: EventSubEvent.Cheer): Requester {
        val id = cheer.userId
        return if (cheer.isAnonymous || id == null) {
            Requester(anonymousName)
        } else {
            Requester(cheer.userName ?: cheer.userLogin ?: id, cheer.userLogin, id)
        }
    }
}
