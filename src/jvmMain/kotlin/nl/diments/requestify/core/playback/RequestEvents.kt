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
 * `!queue` tell. [history] is newest first.
 */
data class PlaybackSnapshot(
    val queue: List<Request>,
    val handedOver: Request?,
    val playing: Request?,
    val history: List<PlayedEntry>,
    val nowPlaying: NowPlaying?,
)

/** What [PlaybackController.submit] did with a request. */
sealed interface SubmitOutcome {
    /**
     * In the queue (or already further along). [position] is 1-based in the queue; 0 when the id is already handed
     * over or playing. [waitMs] is about how long until it plays.
     */
    data class Accepted(val position: Int, val waitMs: Long) : SubmitOutcome

    data class Rejected(val reason: RejectReason) : SubmitOutcome
}

/** What [PlaybackController.skipFromChat] did. */
sealed interface ChatSkip {
    data class Skipped(val track: Track) : ChatSkip

    /** Nothing: a skip was taken a moment ago, and this one was for the song that one ended. */
    data object AlreadySkipped : ChatSkip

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
