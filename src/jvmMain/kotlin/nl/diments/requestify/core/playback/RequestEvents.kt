package nl.diments.requestify.core.playback

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.queue.PlayedEntry
import nl.diments.requestify.core.queue.QueuePlace

/**
 * The requests as [PlaybackController] holds them at one moment: what the rules decide on, and what `!song` and
 * `!queue` tell. [history] is newest first. [queuePlays]: whether queued requests go to Spotify now, so not while requests
 * are closed, Spotify's quota is used up or its login does not work.
 */
data class PlaybackSnapshot(
    val queue: List<Request>,
    val handedOver: Request?,
    val playing: Request?,
    val history: List<PlayedEntry>,
    val nowPlaying: NowPlaying?,
    val queuePlays: Boolean = true,
    /** A local file or a podcast episode plays (or is paused), so there is no [nowPlaying]. */
    val namelessPlays: Boolean = false,
    /** Spotify does not list [handedOver] ([PlaybackController.handedOverOutOfSight]). */
    val handedOverOutOfSight: Boolean = false,
    /** Spotify gave no answer to the last poll: without a live [nowPlaying] it is not known whether something plays. */
    val pollFailed: Boolean = false,
) {
    /** Whether [request], which waits, played before: then it is there because the streamer plays it again. */
    fun playsAgain(request: Request): Boolean = history.any { it.request.origin == request.origin }

    /**
     * About how long, at [nowMs], until the queued request at [index] plays: the rest of the track Spotify plays now,
     * then the handed-over request and the queued ones before it. Null when that cannot be told: nothing goes to
     * Spotify ([queuePlays]), it is not known what is left of the track that plays ([restOfTrackMs]), or the handed-over
     * request is behind who knows how many of the streamer's own songs ([handedOverOutOfSight]).
     */
    fun waitMs(index: Int, nowMs: Long): Long? {
        if (!queuePlays || handedOverOutOfSight) return null
        val restOfTrackMs = restOfTrackMs(nowMs) ?: return null
        return restOfTrackMs + (handedOver?.track?.durationMs ?: 0) + queue.take(index).sumOf { it.track.durationMs }
    }

    /**
     * What is left, at [nowMs], of the track Spotify plays; null while it plays nothing or is paused, and when that track
     * must be over for a while ([NowPlaying.isLongOver]).
     */
    fun restOfTrackMs(nowMs: Long): Long? = nowPlaying
        ?.takeIf { it.kind == NowPlayingKind.Live && it.isPlaying && !it.isLongOver(nowMs) }
        ?.let { it.track.durationMs - it.positionAt(nowMs) }
}

/** What [PlaybackController.submit] did with a request. */
sealed interface SubmitOutcome {
    /**
     * In the queue (or already further along). [position] is 1-based in the queue; 0 when the id is already handed
     * over or playing. [waitMs] is about how long until it plays; null when that cannot be told
     * ([PlaybackSnapshot.waitMs]).
     */
    data class Accepted(val position: Int, val waitMs: Long?) : SubmitOutcome

    data class Rejected(val reason: RejectReason) : SubmitOutcome
}

/** What [PlaybackController.skipFromChat] did. */
sealed interface ChatSkip {
    /**
     * [track] is null when its name is not known: a local file, a podcast, or whatever plays while Spotify gives no answer
     * and the last song heard of, if any, is long over.
     */
    data class Skipped(val track: Track?) : ChatSkip

    /** Nothing: Spotify did not take the skip. */
    data object Refused : ChatSkip

    /** Nothing: a skip was taken a moment ago, and this one was for the song that one ended. */
    data object AlreadySkipped : ChatSkip

    /** Nothing: Spotify says that nothing plays. */
    data object NothingPlays : ChatSkip
}

/** Who or what took a request out of the queue before it played. Saved in the Log under these names: never change them. */
@Serializable
enum class RemoveReason {
    /** The streamer's X. */
    @SerialName("streamer") Streamer,

    /** The viewer's own `!wrongsong`. */
    @SerialName("wrong_song") WrongSong,

    /** A moderator's `!remove`. */
    @SerialName("mod_remove") ModRemove,

    /** The end-of-stream clear. */
    @SerialName("stream_ended") StreamEnded,

    /** A blacklist sweep moved it to the Rejected list. */
    @SerialName("blacklisted") Blacklisted,

    /** Spotify took it but never played it: it moved to the Rejected list. */
    @SerialName("not_played") NotPlayed,
}

/**
 * A request that [PlaybackController.remove] took out, for [PlaybackController.putBack]. [place] is where it was; null when
 * Spotify had it, so it goes first.
 */
data class RemovedRequest(val request: Request, val place: QueuePlace?)

/** What happened to a request, emitted by [PlaybackController.events] once the change is saved. */
sealed interface RequestEvent {
    /**
     * Spotify started playing the handed-over [request]. For one that played while the app was away (closed), it
     * comes late, once Spotify's recently played shows it, and the request is in history by then.
     */
    data class Started(val request: Request) : RequestEvent

    /** [request] left the queue without playing. Handing a request over to Spotify does not remove it. */
    data class Removed(val request: Request, val why: RemoveReason) : RequestEvent

    /**
     * [request] was handed to Spotify's queue: it can no longer be pulled back, and plays next. It comes again when the
     * request had to go once more, as Spotify did not have it.
     */
    data class HandedOver(val request: Request) : RequestEvent
}
