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
import nl.diments.requestify.core.intake.PaidAsk
import nl.diments.requestify.core.intake.RequestIntake
import nl.diments.requestify.core.intake.paidAskOf
import nl.diments.requestify.core.model.IgnoredReason
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.settings.TwitchSettings
import nl.diments.requestify.core.twitch.chat.ChatCommand
import nl.diments.requestify.core.twitch.chat.ChatReplies
import nl.diments.requestify.core.twitch.chat.ChatReplySender
import nl.diments.requestify.core.twitch.chat.parseChatCommand
import nl.diments.requestify.core.twitch.eventsub.EventSubClient
import nl.diments.requestify.core.twitch.eventsub.EventSubEvent
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.bits_anonymous
import org.jetbrains.compose.resources.getString

/** A word that can be a cheermote with its Bits ("Cheer100", "4Head50"), or a name such as "Blink182". */
private val cheermoteLike = Regex("([A-Za-z0-9]*[A-Za-z])([1-9][0-9]{0,6})")

/**
 * [message] of a cheer of [bits] without its cheermotes. `channel.cheer` does not say which words those are, and channels
 * have their own, so it goes by the Bits: all words that can be one when they add up to [bits], or else the ones of one
 * cheermote that do ("Cheer100 !sr Blink182" keeps the band). Unchanged when nothing adds up.
 */
internal fun withoutCheermotes(message: String, bits: Int): String {
    val words = message.trim().split(Regex("\\s+"))
    val amounts = words.withIndex().mapNotNull { (at, word) ->
        cheermoteLike.matchEntire(word)?.destructured?.let { (name, amount) -> Triple(at, name.lowercase(), amount.toLong()) }
    }
    fun List<Triple<Int, String, Long>>.addUp() = sumOf { it.third } == bits.toLong()
    val cheermotes = amounts.takeIf { it.addUp() }
        ?: amounts.groupBy { it.second }.values.filter { it.addUp() }.maxByOrNull { it.first().second.startsWith("cheer") }
        ?: return message
    val dropped = cheermotes.mapTo(HashSet()) { it.first }
    return words.filterIndexed { at, _ -> at !in dropped }.joinToString(" ")
}

/**
 * Turns `channel.cheer` events into paid requests while Bits are switched on. A cheer is a request with a Spotify link in
 * its message, or with the request command and a song's name ([paidAskOf]); anything else is a plain cheer and ignored.
 * With fewer Bits than the minimum it is a rejected paid request: it goes to the Rejected list and the cheerer is told in
 * chat. Only a `!sr <name>` with too few Bits stays what it is without them, a free request that chat takes.
 *
 * Replies are plain chat messages (not threaded: a cheer has no chat message to reply to), starting with "@name"; an
 * anonymous cheerer is shown as "Anonymous" and addressed by no name. A request that had to wait for Spotify is
 * answered when it settles (`pendingResolved`), the others at once. Requests are handled one at a time, in order.
 *
 * Twitch keeps no history of cheers, so one that arrived is never dropped: what it is gets decided on arrival, and
 * from then on it is on disk (also when the app is killed), a request that waits for its turn in pending.json, one
 * below the minimum in the Rejected list.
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

    /** The requests that wait for their turn, oldest first; the intake keeps them meanwhile. Guarded by [lock]. */
    private val waiting = ArrayDeque<IncomingRequest>()

    /** Tells the worker to look at [waiting] again. */
    private val arrived = Channel<Unit>(Channel.CONFLATED)

    /** The name an anonymous cheerer gets; in the app's language as soon as the source runs. */
    @Volatile
    private var anonymousName = "Anonymous"

    fun start() {
        synchronized(lock) {
            if (job?.isActive == true) return
            job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val untilStop = this
                // Both are subscribed before anything can arrive or settle (neither flow replays).
                launch(start = CoroutineStart.UNDISPATCHED) {
                    intake.pendingResolved.collect { (incoming, outcome) ->
                        if (incoming.source == RequestSource.BITS) safely { reply(incoming, outcome) }
                    }
                }
                launch {
                    anonymousName = getString(Res.string.bits_anonymous)
                    handleWaiting()
                }
                // Unconfined: a cheer is kept, and in [waiting] for a stop() right after, before the connection goes on.
                launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                    events.collect { event -> if (event is EventSubEvent.Cheer) safely { take(event, untilStop) } }
                }
            }
        }
    }

    /** Stops listening. The intake goes on with the requests that still waited for their turn, now or at the next start. */
    fun stop() {
        val left = synchronized(lock) {
            job?.cancel()
            job = null
            waiting.toList().also { waiting.clear() }
        }
        left.forEach(intake::keepForLater)
    }

    /** Decides what [cheer] is, by the settings of this moment, and has it kept before this returns. */
    private fun take(cheer: EventSubEvent.Cheer, untilStop: CoroutineScope) {
        val twitch = settings.settings.value.twitch
        if (!twitch.bitsEnabled) return
        val ask = paidAskOf(cheer.message, twitch.commands, withoutCheermotes(cheer.message, cheer.bits))
        val incoming = incomingOf(cheer, ask)
        when {
            ask == null -> intake.recordIgnored(incoming, IgnoredReason.NoLink) // nothing is said in chat
            cheer.bits < twitch.bitsMinimum -> if (!isLeftToChat(cheer, ask, twitch)) refuse(incoming, twitch.bitsMinimum, untilStop)
            else -> {
                intake.keepUntilSubmitted(incoming)
                synchronized(lock) { waiting.addLast(incoming) }
                arrived.trySend(Unit)
            }
        }
    }

    /** Whether chat takes [cheer], with too few Bits, as a free request (`TwitchChat` decides the same): it is no refused one then. */
    private fun isLeftToChat(cheer: EventSubEvent.Cheer, ask: PaidAsk, twitch: TwitchSettings): Boolean =
        !ask.linkOnly && twitch.chatEnabled && parseChatCommand(cheer.message, twitch.commands) is ChatCommand.Request

    /**
     * Lists [incoming] as below the [minimum] at once, and with its track when the link resolves, so the streamer can
     * still "Add anyway". That goes on after [stop], but the reply does not: after a new login it would answer an old
     * session.
     */
    private fun refuse(incoming: IncomingRequest, minimum: Int, untilStop: CoroutineScope) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            safely {
                val outcome = intake.rejectBeforeRules(incoming, RejectReason.BelowMinimum(minimum))
                untilStop.launch { safely { reply(incoming, outcome) } }
            }
        }
    }

    private suspend fun handleWaiting() {
        while (true) {
            // Nothing may wait between these two: a request that left [waiting] is the intake's to go on with.
            val incoming = synchronized(lock) { waiting.removeFirstOrNull() }
            if (incoming == null) arrived.receive() else safely { reply(incoming, intake.submit(incoming)) }
        }
    }

    /** One broken cheer or reply never ends the source. */
    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun incomingOf(cheer: EventSubEvent.Cheer, ask: PaidAsk?) = IncomingRequest(
        id = cheer.messageId,
        input = ask?.input ?: cheer.message,
        linkOnly = ask?.linkOnly ?: true,
        requester = requesterOf(cheer),
        source = RequestSource.BITS,
        payment = Payment.Bits(cheer.bits),
        receivedAtEpochMs = clock(),
    )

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
