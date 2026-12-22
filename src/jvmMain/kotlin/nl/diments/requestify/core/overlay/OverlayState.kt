package nl.diments.requestify.core.overlay

import java.util.Locale
import kotlinx.serialization.Serializable
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.NowPlayingKind
import nl.diments.requestify.core.playback.PlaybackConfig
import nl.diments.requestify.core.settings.OverlayLayout
import nl.diments.requestify.core.settings.OverlaySettings
import nl.diments.requestify.core.settings.OverlayVisibility
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.now_playing_label
import nl.diments.requestify.resources.overlay_anonymous
import nl.diments.requestify.resources.overlay_demo_artist
import nl.diments.requestify.resources.overlay_demo_title
import nl.diments.requestify.resources.overlay_demo_viewer
import nl.diments.requestify.resources.overlay_next
import nl.diments.requestify.resources.overlay_own_music
import nl.diments.requestify.resources.overlay_streamers_pick
import nl.diments.requestify.resources.source_bits
import nl.diments.requestify.resources.source_channel_points
import nl.diments.requestify.resources.source_chat
import nl.diments.requestify.resources.source_donolink
import nl.diments.requestify.resources.source_streamelements
import nl.diments.requestify.ui.common.formatMoney
import org.jetbrains.compose.resources.getString

/** The most next requests the page gets; the compact layout shows only the first. */
const val OVERLAY_NEXT_LIMIT = 3

/**
 * How long a song may stay after its end while nothing new is heard from Spotify. Longer than the longest usual wait
 * for news ([PlaybackConfig.quietPlayingPollMs]), so a song never goes and comes back between two answers.
 */
const val OVERLAY_SONG_GRACE_MS = 90_000L

/** Names and titles longer than this are cut off before they go to the page, which has room for far less. */
private const val MAX_TEXT = 200

/** A chip's two colours, as CSS colours ("#rrggbb"). */
@Serializable
data class OverlayChipColors(val container: String, val content: String)

/** The page's colours, ready-made as CSS colours ("#rrggbb"): the page only puts them where they belong. */
@Serializable
data class OverlayPalette(
    val card: String,
    /** The rows of the next requests, on the card. */
    val row: String,
    val text: String,
    val textQuiet: String,
    val accent: String,
    /** The part of the progress line that is still to come. */
    val track: String,
    /** Behind the album art, and all of it when there is none. */
    val art: String,
    /** The chip of each source a viewer can ask through. */
    val chips: Map<RequestSource, OverlayChipColors>,
)

/**
 * Who asked for a song: a viewer with the chip of how ([source], [chip]), or only [name] when it says that the
 * streamer chose it.
 */
@Serializable
data class OverlayRequester(val name: String, val source: RequestSource? = null, val chip: String? = null)

/**
 * The song on the page. [key] is another one for every song that starts (and for the next request for the same track).
 * [progressMs] is the position at [sampledAtEpochMs]: the page runs on the same PC, so on the same clock. Null for the
 * example: that plays from when the page got it.
 */
@Serializable
data class OverlaySong(
    val key: String,
    val title: String,
    val artist: String,
    val artUrl: String?,
    val durationMs: Long,
    val progressMs: Long,
    val sampledAtEpochMs: Long?,
    /** Null when it is not known who asked: the page then claims nothing. */
    val requester: OverlayRequester?,
) {
    /** From when it no longer shows, unless Spotify says something new before then. Null for the example. */
    val overAtEpochMs: Long?
        get() = sampledAtEpochMs?.let { it + (durationMs - progressMs).coerceAtLeast(0) + OVERLAY_SONG_GRACE_MS }
}

@Serializable
data class OverlayNext(
    val key: String,
    val title: String,
    val artist: String,
    val artUrl: String?,
    val requester: OverlayRequester?,
)

/** All the overlay's page shows. Without a [song] it fades out. */
@Serializable
data class OverlayState(
    val layout: OverlayLayout,
    val visibility: OverlayVisibility,
    val showNext: Boolean,
    val nowPlayingLabel: String,
    val nextLabel: String,
    val palette: OverlayPalette,
    val song: OverlaySong?,
    val next: List<OverlayNext>,
)

/** The page's few words, in the app's language. The chips with an amount are format patterns. */
data class OverlayWords(
    val nowPlaying: String,
    val next: String,
    val ownMusic: String,
    val streamersPick: String,
    val anonymous: String,
    val chat: String,
    val channelPoints: String,
    val bits: String,
    val streamElements: String,
    val donoLink: String,
    val demoTitle: String,
    val demoArtist: String,
    val demoViewer: String,
)

suspend fun overlayWords() = OverlayWords(
    nowPlaying = getString(Res.string.now_playing_label),
    next = getString(Res.string.overlay_next),
    ownMusic = getString(Res.string.overlay_own_music),
    streamersPick = getString(Res.string.overlay_streamers_pick),
    anonymous = getString(Res.string.overlay_anonymous),
    chat = getString(Res.string.source_chat),
    channelPoints = getString(Res.string.source_channel_points),
    bits = getString(Res.string.source_bits),
    streamElements = getString(Res.string.source_streamelements),
    donoLink = getString(Res.string.source_donolink),
    demoTitle = getString(Res.string.overlay_demo_title),
    demoArtist = getString(Res.string.overlay_demo_artist),
    demoViewer = getString(Res.string.overlay_demo_viewer),
)

/**
 * What the page shows of what plays and waits at [nowEpochMs]. Only a song that really plays shows: not a paused one,
 * not the last one played, and not one that must have ended long ago while Spotify gives no answer (its limit is used
 * up, the login stopped working): something else plays by then. The next requests are the one already with Spotify,
 * then the queue as it stands (nothing is left out, the streamer's own adds neither); while the queue does not go to
 * Spotify ([queuePlays] false) only the first of those will play, so only that one shows. A hidden donor's name never
 * reaches the page.
 */
fun overlayState(
    settings: OverlaySettings,
    nowPlaying: NowPlaying?,
    handedOver: Request?,
    queue: List<Request>,
    queuePlays: Boolean,
    palette: OverlayPalette,
    words: OverlayWords,
    nowEpochMs: Long,
): OverlayState {
    val playing = nowPlaying?.takeIf { it.kind == NowPlayingKind.Live && it.isPlaying }
    val coming = if (settings.showNext) listOfNotNull(handedOver) + (if (queuePlays) queue else emptyList()) else emptyList()
    return OverlayState(
        layout = settings.layout,
        visibility = settings.visibility,
        showNext = settings.showNext,
        nowPlayingLabel = words.nowPlaying,
        nextLabel = words.next,
        palette = palette,
        song = playing?.let { song(it, settings.hideDonorNames, words) }
            ?.takeIf { song -> song.overAtEpochMs.let { it == null || nowEpochMs < it } },
        next = coming.take(OVERLAY_NEXT_LIMIT).map { request ->
            OverlayNext(
                key = request.id,
                title = request.track.name.shown(),
                artist = request.track.artists.joinToString(", ").shown(),
                artUrl = request.track.albumArtUrl,
                requester = requester(request, settings.hideDonorNames, words),
            )
        },
    )
}

/** This state, with an example song (and next requests, when they show) while nothing plays: for the preview. */
fun OverlayState.orExample(words: OverlayWords): OverlayState = if (song != null) this else copy(
    song = OverlaySong(
        key = "example",
        title = words.demoTitle,
        artist = words.demoArtist,
        artUrl = null,
        durationMs = 204_000,
        progressMs = 74_000,
        sampledAtEpochMs = null,
        requester = OverlayRequester(words.demoViewer, RequestSource.CHAT, words.chat),
    ),
    next = next.ifEmpty {
        if (!showNext) return@ifEmpty emptyList()
        listOf(RequestSource.CHANNEL_POINTS to words.channelPoints, RequestSource.BITS to words.bitsChip(500), RequestSource.CHAT to words.chat)
            .mapIndexed { i, (source, chip) ->
                OverlayNext("example-$i", "${words.demoTitle} ${i + 2}", words.demoArtist, null, OverlayRequester("${words.demoViewer}${i + 2}", source, chip))
            }
    },
)

private fun song(playing: NowPlaying, hideDonorNames: Boolean, words: OverlayWords): OverlaySong {
    val request = playing.request
    return OverlaySong(
        key = "${playing.track.id}:${request?.id.orEmpty()}",
        title = playing.track.name.shown(),
        artist = playing.track.artists.joinToString(", ").shown(),
        artUrl = playing.track.albumArtUrl,
        durationMs = playing.track.durationMs,
        progressMs = playing.progressMs,
        sampledAtEpochMs = playing.sampledAtEpochMs,
        requester = when {
            request != null -> requester(request, hideDonorNames, words)
            playing.requesterKnown -> OverlayRequester(words.ownMusic)
            else -> null
        },
    )
}

private fun requester(request: Request, hideDonorNames: Boolean, words: OverlayWords): OverlayRequester {
    val chip = when (request.source) {
        RequestSource.MANUAL -> return OverlayRequester(words.streamersPick)
        RequestSource.CHAT -> words.chat
        RequestSource.CHANNEL_POINTS -> words.channelPoints
        RequestSource.BITS -> words.bitsChip((request.payment as? Payment.Bits)?.count ?: 0)
        RequestSource.STREAMELEMENTS -> words.moneyChip(words.streamElements, request.payment)
        RequestSource.DONOLINK -> words.moneyChip(words.donoLink, request.payment)
    }
    val donor = request.source == RequestSource.STREAMELEMENTS || request.source == RequestSource.DONOLINK
    val name = if (donor && hideDonorNames) words.anonymous else request.requester.displayName.ifBlank { request.requester.login.orEmpty() }
    return OverlayRequester(name.shown(), request.source, chip)
}

private fun OverlayWords.bitsChip(count: Int): String = bits.format(count)

private fun OverlayWords.moneyChip(pattern: String, payment: Payment?): String {
    val amount = (payment as? Payment.Money)?.let { formatMoney(it.amountCents, it.currency, Locale.getDefault()) }.orEmpty()
    return pattern.format(amount).trim()
}

/** At most [MAX_TEXT] long; an emoji on the edge goes as a whole. */
private fun String.shown(): String =
    if (length <= MAX_TEXT) this else take(if (this[MAX_TEXT - 1].isHighSurrogate()) MAX_TEXT - 1 else MAX_TEXT)
