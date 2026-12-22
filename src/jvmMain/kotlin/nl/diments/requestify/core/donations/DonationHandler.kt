package nl.diments.requestify.core.donations

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
import nl.diments.requestify.core.twitch.chat.ChatReplies
import nl.diments.requestify.core.twitch.chat.ChatReplySender
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.donation_anonymous
import org.jetbrains.compose.resources.getString

/**
 * Turns a [Donation] from either platform into a paid request, for its Spotify link or for the name behind the request
 * command ([paidAskOf]), the same way for both:
 * - one already here ([RequestIntake.isKnown]: a catch-up seeing it again) changes nothing;
 * - neither of those: not a request, ignored (the intake reports it for the Log), nothing said;
 * - a currency the minimum cannot be compared with, or an amount below the minimum: listed in Rejected with its track,
 *   so the streamer can still "Add anyway" (paid, never lost);
 * - otherwise queued with paid priority.
 * A source that hears of a donation only once has this decided, and the donation on disk, from its arrival ([arrive]).
 * A short chat message from the broadcaster says what happened, only while Twitch is connected, and never starts with
 * the donor's name ([ChatReplies.donationOutcome]).
 */
class DonationHandler(
    private val intake: RequestIntake,
    private val settings: SettingsStore,
    private val replies: ChatReplies,
    private val sender: ChatReplySender,
    private val twitchConnected: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
) {
    /** A donation that waits for its turn: [refused] when it is in the Rejected list, else the intake keeps it. */
    private class Arrived(val incoming: IncomingRequest, val refused: IntakeOutcome.Rejected?)

    private val lock = Any()
    private var job: Job? = null

    /** The donations [arrive] kept and neither [decide] nor [keepForLater] went on with yet, by id. */
    private val arrived = ConcurrentHashMap<String, Arrived>()

    /** The name an anonymous donor gets in [arrive], which cannot wait for it; in the app's language after [start]. */
    @Volatile
    private var anonymousName = "Anonymous"

    /** Replies to donations that waited for Spotify once they settle. */
    fun start() {
        synchronized(lock) {
            if (job?.isActive == true) return
            job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                launch { anonymousName = getString(Res.string.donation_anonymous) }
                intake.pendingResolved.collect { (incoming, outcome) ->
                    if (incoming.source == RequestSource.DONOLINK || incoming.source == RequestSource.STREAMELEMENTS) {
                        replySafely(incoming.requester.displayName, outcome)
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            job?.cancel()
            job = null
        }
    }

    /**
     * For a source that hears of a donation once and handles them one at a time: what [d] is gets decided now, by the
     * settings of this moment, and it is kept before this returns: a request in pending.json, one that is refused in the
     * Rejected list. One that is here already or asks for no song is not kept. The source calls [decide] when it is the turn
     * of [d], or [keepForLater] when it stops first. Waits for nothing, not even the queue.
     */
    fun arrive(d: Donation) {
        if (askOf(d) == null || intake.isKnownNow(d.id)) return
        val incoming = incomingOf(d, anonymousName)
        val refusal = refusalOf(d)
        if (refusal == null) intake.keepUntilSubmitted(incoming)
        arrived[d.id] = Arrived(incoming, refusal?.let { intake.listUntilFinished(incoming, it) })
    }

    /**
     * [decide], for a source that can fetch [d] again: returns only once the outcome is on disk, so the source saves
     * its cursor past [d] only then ([RequestIntake.awaitSaved]). A file that could not be read at start is not waited
     * for: [RequestIntake.awaitAllSaved] tells the source whether one still has to take something of it.
     */
    suspend fun handle(d: Donation): IntakeOutcome? = decide(d).also { intake.awaitSaved() }

    /**
     * What became of [d]; null when it was here already. Does not wait for the disk: a source that hears of a donation
     * once has nothing to fetch it again with, and while a file cannot be saved its next donations must not wait.
     */
    suspend fun decide(d: Donation): IntakeOutcome? {
        val kept = arrived[d.id]
        if (kept == null) {
            if (intake.isKnown(d.id)) return null
            val incoming = incomingOf(d)
            if (askOf(d) == null) return intake.submit(incoming)
            val refusal = refusalOf(d)
            return replied(incoming, if (refusal != null) intake.rejectBeforeRules(incoming, refusal) else intake.submit(incoming))
        }
        val known = kept.refused == null && intake.letGoIfKnown(d.id)
        // Nothing may wait between this and the intake: a donation that left [arrived] is the intake's to go on with.
        arrived.remove(d.id)
        if (known) return null
        return replied(kept.incoming, kept.refused?.let { intake.finishRefused(kept.incoming, it) } ?: intake.submit(kept.incoming))
    }

    private suspend fun replied(incoming: IncomingRequest, outcome: IntakeOutcome): IntakeOutcome {
        replySafely(incoming.requester.displayName, outcome)
        return outcome
    }

    /**
     * For a source that stops with [donations] it did not get to and will not hear of again: keeps them without asking
     * Spotify, so the app can close. What [decide] would hand to the rules waits for the next start, and what it would
     * refuse is listed, without its track, unless it was from its arrival.
     */
    suspend fun keepForLater(donations: List<Donation>) {
        // What closes can hold the queue: then one that is here already is kept again, which is harmless (the same id).
        val known = withTimeoutOrNull(KNOWN_TIMEOUT_MS) {
            donations.filter { !arrived.containsKey(it.id) && intake.isKnown(it.id) }
        }.orEmpty()
        for (d in donations.distinctBy { it.id } - known.toSet()) {
            val kept = arrived.remove(d.id)
            val incoming = kept?.incoming ?: incomingOf(d)
            val refusal = if (kept == null) refusalOf(d) else null
            when {
                kept?.refused != null -> intake.recordRefused(incoming, kept.refused)
                askOf(d) == null -> intake.submit(incoming)
                refusal != null -> intake.listRefused(incoming, refusal)
                else -> intake.keepForLater(incoming)
            }
        }
    }

    private fun askOf(d: Donation): PaidAsk? = paidAskOf(d.message, settings.settings.value.twitch.commands)

    /** Why [d] does not get to the rules; null when it does. */
    private fun refusalOf(d: Donation): RejectReason? {
        val currency = d.currency.uppercase()
        val (minimum, minimumCurrency) = minimumFor(d.source, currency)
        return when {
            currency != minimumCurrency -> RejectReason.OtherCurrency(currency)
            d.amountCents < minimum -> RejectReason.BelowMinimumAmount(minimum, minimumCurrency)
            else -> null
        }
    }

    /** A tip StreamElements rejected or failed: no request, but the Log shows it arrived ([reason]). */
    suspend fun ignore(d: Donation, reason: IgnoredReason) {
        intake.recordIgnored(incomingOf(d), reason)
    }

    private suspend fun incomingOf(d: Donation) = incomingOf(d, getString(Res.string.donation_anonymous))

    private fun incomingOf(d: Donation, anonymous: String): IncomingRequest {
        val ask = askOf(d)
        return IncomingRequest(
            id = d.id,
            input = ask?.input ?: d.message,
            linkOnly = ask?.linkOnly ?: true,
            requester = Requester(cleanName(d.donorName) ?: anonymous),
            source = d.source,
            payment = Payment.Money(d.amountCents, d.currency.uppercase()),
            receivedAtEpochMs = clock(),
            occurredAtEpochMs = d.occurredAtEpochMs,
        )
    }

    /** The minimum in cents and its currency: DonoLink is euros, StreamElements the channel's currency. */
    private fun minimumFor(source: RequestSource, currency: String): Pair<Long, String> {
        val s = settings.settings.value.donations
        return if (source == RequestSource.STREAMELEMENTS) {
            s.streamElementsMinimumCents to (s.streamElementsCurrency?.uppercase() ?: currency)
        } else {
            s.donoLinkMinimumCents to DONOLINK_CURRENCY
        }
    }

    private suspend fun replySafely(donorName: String, outcome: IntakeOutcome) {
        if (!twitchConnected.value) return
        try {
            replies.donationOutcome(outcome, donorName)?.let { sender.send(it, replyTo = null) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // a reply that cannot be made never loses the request
        }
    }

    /**
     * A donor's name as it may be shown and said in chat: free text, so without "@" (the broadcaster's account would
     * tag whoever has that name) and without control characters (a new line could start a command), on one line. Null
     * when nothing is left.
     */
    private fun cleanName(name: String?): String? = name
        ?.replace("@", "")
        ?.replace(Regex("\\p{Cntrl}+"), " ")
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    private companion object {
        const val DONOLINK_CURRENCY = "EUR"

        /** How long [keepForLater] waits for the queue. */
        const val KNOWN_TIMEOUT_MS = 500L
    }
}
