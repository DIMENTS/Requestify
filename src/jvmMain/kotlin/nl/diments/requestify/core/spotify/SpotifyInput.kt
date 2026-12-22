package nl.diments.requestify.core.spotify

sealed interface SpotifyInput {
    data class TrackId(val id: String) : SpotifyInput
    data class ArtistId(val id: String) : SpotifyInput
    data class NotATrack(val kind: String) : SpotifyInput

    /**
     * A Spotify short link (`spotify.link/…` or `spotify.app.link/…`, as the phone app shares them), as the https
     * [url] to follow. What it leads to is known only once it is followed ([ShortLinkResolver]).
     */
    data class ShortLink(val url: String) : SpotifyInput
    data class SearchText(val query: String) : SpotifyInput

    /** Only a link, and to something else than Spotify, such as a YouTube video: there is no name to search for. */
    data object OtherLink : SpotifyInput
    data object Empty : SpotifyInput
}

private const val KINDS = "track|album|playlist|episode|artist|show"
private const val ID = "([A-Za-z0-9]{22})(?![A-Za-z0-9])"

private val urlLink = Regex("""open\.spotify\.com/(?:intl-[a-z-]+/)?($KINDS)/$ID""")
private val uriLink = Regex("spotify:($KINDS):$ID")

/** A short link's host and code; not part of a longer host name. */
private val shortLink = Regex("""(?<![A-Za-z0-9.-])(spotify\.link|spotify\.app\.link)/([A-Za-z0-9_-]+)""")

/**
 * A link to something else than Spotify: any http(s) address, and without one only an address on a well-known music or
 * video site, as a song or artist can look like an address too ("will.i.am", "www.memory").
 */
private val otherLink = Regex(
    """https?://(?!(?:[a-z0-9-]+\.)*spotify\.)\S+|""" +
        """(?<![a-z0-9.-])(?:[a-z0-9-]+\.)*(?:youtube\.com|youtu\.be|music\.apple\.com|soundcloud\.com|deezer\.com|tidal\.com)/\S+""",
    RegexOption.IGNORE_CASE,
)

/**
 * The first Spotify link anywhere in [input] wins, whether URL, `spotify:` URI or short link form. Without one it is text
 * to search for, less the links to something else in it.
 */
fun classifySpotifyInput(input: String): SpotifyInput {
    val text = input.trim()
    if (text.isEmpty()) return SpotifyInput.Empty
    val link = listOfNotNull(urlLink.find(text), uriLink.find(text), shortLink.find(text)).minByOrNull { it.range.first }
        ?: return withoutOtherLinks(text)
    val (kind, id) = link.destructured
    return when (kind) {
        "track" -> SpotifyInput.TrackId(id)
        "artist" -> SpotifyInput.ArtistId(id)
        "spotify.link", "spotify.app.link" -> SpotifyInput.ShortLink("https://$kind/$id")
        else -> SpotifyInput.NotATrack(kind)
    }
}

private fun withoutOtherLinks(text: String): SpotifyInput {
    if (!otherLink.containsMatchIn(text)) return SpotifyInput.SearchText(text)
    val name = text.replace(otherLink, " ").trim().replace(Regex("\\s+"), " ")
    return if (name.any { it.isLetterOrDigit() }) SpotifyInput.SearchText(name) else SpotifyInput.OtherLink
}
