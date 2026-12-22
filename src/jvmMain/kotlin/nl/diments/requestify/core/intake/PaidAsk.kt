package nl.diments.requestify.core.intake

import nl.diments.requestify.core.settings.ChatCommandNames
import nl.diments.requestify.core.spotify.SpotifyInput
import nl.diments.requestify.core.spotify.classifySpotifyInput
import nl.diments.requestify.core.twitch.chat.textBehindRequest

/** What a donation or cheer asks for, as [IncomingRequest.input] and [IncomingRequest.linkOnly]. */
data class PaidAsk(val input: String, val linkOnly: Boolean)

/**
 * The song the [message] of a donation or cheer asks for: its Spotify link, wherever it is, or else what follows the
 * request command (`!sr mr brightside`). Null when it is only a message: a name without the command is no request, as
 * most people who pay just say something nice. [withoutCheermotes] is where the command is looked for in a cheer.
 */
fun paidAskOf(message: String, names: ChatCommandNames, withoutCheermotes: String = message): PaidAsk? =
    when (classifySpotifyInput(message)) {
        is SpotifyInput.SearchText, SpotifyInput.OtherLink, SpotifyInput.Empty ->
            textBehindRequest(withoutCheermotes, names)?.let { PaidAsk(it, linkOnly = false) }
        else -> PaidAsk(message, linkOnly = true)
    }
