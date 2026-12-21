package nl.diments.requestify.core.overlay

import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.NowPlayingKind

internal val testWords = OverlayWords(
    nowPlaying = "NOW PLAYING",
    next = "UP NEXT",
    ownMusic = "Own music",
    streamersPick = "Streamer's pick",
    anonymous = "Anonymous",
    chat = "!sr",
    channelPoints = "Channel Points",
    bits = "%1\$d Bits",
    streamElements = "SE %1\$s",
    donoLink = "DonoLink %1\$s",
    demoTitle = "Example song",
    demoArtist = "An artist",
    demoViewer = "viewer",
)

/** Colours that are told apart by [name]. */
internal fun testPalette(name: String = "default") = OverlayPalette(name, "row", "text", "quiet", "accent", "track", "art", emptyMap())

internal fun testTrack(id: String, art: String? = "https://i.scdn.co/image/$id") =
    Track(id, "spotify:track:$id", "Song $id", listOf("Artist A", "Artist B"), 200_000, false, art)

internal fun testRequest(
    id: String,
    source: RequestSource = RequestSource.CHAT,
    payment: Payment? = null,
    name: String = "Viewer $id",
) = Request(id, testTrack("t-$id"), Requester(name, name.lowercase()), source, payment, createdAtEpochMs = 0)

internal fun playing(
    request: Request? = null,
    track: Track = request?.track ?: testTrack("own"),
    isPlaying: Boolean = true,
    kind: NowPlayingKind = NowPlayingKind.Live,
    requesterKnown: Boolean = true,
) = NowPlaying(track, progressMs = 60_000, isPlaying = isPlaying, request = request, sampledAtEpochMs = 1_000_000, kind = kind, requesterKnown = requesterKnown)
