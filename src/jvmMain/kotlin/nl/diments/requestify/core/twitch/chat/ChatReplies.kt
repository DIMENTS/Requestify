package nl.diments.requestify.core.twitch.chat

import kotlin.math.ceil
import nl.diments.requestify.core.intake.IntakeOutcome
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.playback.ChatSkip
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.NowPlayingKind
import nl.diments.requestify.core.playback.PlaybackSnapshot
import nl.diments.requestify.core.settings.ChatPermission
import nl.diments.requestify.core.stream.RequestsMode
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.chat_added
import nl.diments.requestify.resources.chat_added_no_time
import nl.diments.requestify.resources.chat_added_soon
import nl.diments.requestify.resources.chat_already_next
import nl.diments.requestify.resources.chat_blacklist_broadcaster
import nl.diments.requestify.resources.chat_blacklist_failed
import nl.diments.requestify.resources.chat_blacklist_too_late
import nl.diments.requestify.resources.chat_blacklist_usage
import nl.diments.requestify.resources.chat_blacklisted
import nl.diments.requestify.resources.chat_blocked_and_removed
import nl.diments.requestify.resources.chat_blocked_not_skipped
import nl.diments.requestify.resources.chat_denied_followers
import nl.diments.requestify.resources.chat_denied_moderators
import nl.diments.requestify.resources.chat_denied_subscribers
import nl.diments.requestify.resources.chat_denied_vips
import nl.diments.requestify.resources.chat_queue_empty
import nl.diments.requestify.resources.chat_queue_item
import nl.diments.requestify.resources.chat_queue_next
import nl.diments.requestify.resources.chat_queue_sent
import nl.diments.requestify.resources.chat_queue_wait
import nl.diments.requestify.resources.chat_queue_you
import nl.diments.requestify.resources.chat_queue_you_next
import nl.diments.requestify.resources.chat_queue_you_sent
import nl.diments.requestify.resources.chat_refunded
import nl.diments.requestify.resources.chat_remove_none
import nl.diments.requestify.resources.chat_remove_usage
import nl.diments.requestify.resources.chat_rejected_artist_blocked
import nl.diments.requestify.resources.chat_rejected_below_minimum
import nl.diments.requestify.resources.chat_rejected_closed
import nl.diments.requestify.resources.chat_rejected_cooldown
import nl.diments.requestify.resources.chat_rejected_duplicate
import nl.diments.requestify.resources.chat_rejected_explicit
import nl.diments.requestify.resources.chat_rejected_last_round
import nl.diments.requestify.resources.chat_rejected_no_match
import nl.diments.requestify.resources.chat_rejected_not_a_track
import nl.diments.requestify.resources.chat_rejected_not_a_track_generic
import nl.diments.requestify.resources.chat_rejected_other_link
import nl.diments.requestify.resources.chat_rejected_queue_full
import nl.diments.requestify.resources.chat_rejected_short_link
import nl.diments.requestify.resources.chat_donation_reply
import nl.diments.requestify.resources.chat_rejected_below_minimum_amount
import nl.diments.requestify.resources.chat_rejected_other_currency
import nl.diments.requestify.ui.common.formatMoney
import java.util.Locale
import nl.diments.requestify.resources.chat_rejected_spotify_unavailable
import nl.diments.requestify.resources.chat_rejected_too_long
import nl.diments.requestify.resources.chat_rejected_too_short
import nl.diments.requestify.resources.chat_rejected_track_blocked
import nl.diments.requestify.resources.chat_rejected_unplayable
import nl.diments.requestify.resources.chat_rejected_viewer_limit
import nl.diments.requestify.resources.chat_requests_closed
import nl.diments.requestify.resources.chat_requests_last_round
import nl.diments.requestify.resources.chat_requests_open
import nl.diments.requestify.resources.chat_requests_usage
import nl.diments.requestify.resources.chat_song_nothing
import nl.diments.requestify.resources.chat_song_own_music
import nl.diments.requestify.resources.chat_song_plain
import nl.diments.requestify.resources.chat_song_requested
import nl.diments.requestify.resources.chat_song_started
import nl.diments.requestify.resources.chat_song_unknown
import nl.diments.requestify.resources.chat_skip_failed
import nl.diments.requestify.resources.chat_skipped
import nl.diments.requestify.resources.chat_skipped_no_name
import nl.diments.requestify.resources.chat_usage
import nl.diments.requestify.resources.chat_viewer_blacklist_failed
import nl.diments.requestify.resources.chat_viewer_blacklisted
import nl.diments.requestify.resources.chat_viewer_not_found
import nl.diments.requestify.resources.chat_vote_first
import nl.diments.requestify.resources.chat_voted_away
import nl.diments.requestify.resources.chat_wrongsong_none
import nl.diments.requestify.resources.chat_wrongsong_removed
import nl.diments.requestify.resources.chat_wrongsong_stays
import nl.diments.requestify.resources.spotify_kind_album
import nl.diments.requestify.resources.spotify_kind_artist
import nl.diments.requestify.resources.spotify_kind_episode
import nl.diments.requestify.resources.spotify_kind_playlist
import nl.diments.requestify.resources.spotify_kind_show
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString

/**
 * All chat texts, in the app language. None starts with `!`, so the app's own messages are never read back as
 * commands. [mention] ("@name ") is put in front of replies that are not threaded; a reply to a message already
 * shows who it answers. During the [lastRound] a request refused because requests are closed hears that it is that.
 */
class ChatReplies(private val lastRound: () -> Boolean = { false }) {
    /** Null when nothing is said: ViewerBlocked, Ignored, Pending. */
    suspend fun outcome(outcome: IntakeOutcome, mention: String?, refundedPoints: Boolean): String? = when (outcome) {
        is IntakeOutcome.Accepted -> mentioned(mention, accepted(outcome))
        is IntakeOutcome.Rejected -> {
            // Belongs in no list = a free request of a blocked viewer: no audience for trolls, whatever the reason.
            if (outcome.reason == RejectReason.ViewerBlocked || !(outcome.listed || outcome.notSaved)) {
                null
            } else {
                val text = reason(outcome.reason)
                mentioned(mention, if (refundedPoints) "$text ${getString(Res.string.chat_refunded)}" else text)
            }
        }
        IntakeOutcome.Ignored, IntakeOutcome.Pending -> null
    }

    /**
     * The reply to a donation request: always fixed words first ("Donation request from Jan: …"), so a donor named
     * like a command ("!skip", "/me") can never make the broadcaster post one. The name is cut to [MAX_NAME_CHARS] and
     * the reply to [MAX_CHARS]. Null when nothing is said: Ignored, Pending, and a rejection that is not listed.
     */
    suspend fun donationOutcome(outcome: IntakeOutcome, donorName: String): String? {
        val text = when (outcome) {
            is IntakeOutcome.Accepted -> accepted(outcome)
            is IntakeOutcome.Rejected -> if (outcome.listed) reason(outcome.reason) else return null
            IntakeOutcome.Ignored, IntakeOutcome.Pending -> return null
        }
        return getString(Res.string.chat_donation_reply, donorName.take(MAX_NAME_CHARS), text).take(MAX_CHARS)
    }

    suspend fun usage(commandName: String, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_usage, "!$commandName"))

    /** What a viewer below [permission] is told; null for [ChatPermission.Everyone]. */
    suspend fun denied(permission: ChatPermission, mention: String?): String? {
        val text = when (permission) {
            ChatPermission.Everyone -> return null
            ChatPermission.Followers -> getString(Res.string.chat_denied_followers)
            ChatPermission.Subscribers -> getString(Res.string.chat_denied_subscribers)
            ChatPermission.Vips -> getString(Res.string.chat_denied_vips)
            ChatPermission.Moderators -> getString(Res.string.chat_denied_moderators)
        }
        return mentioned(mention, text)
    }

    /**
     * What plays at [nowMs]. While Spotify has nothing active the last-played card is not "playing". A local file or a
     * podcast is no song this can name, nor is whatever plays while Spotify gives no answer and the last song heard of, if
     * any, is long over ([NowPlaying.isLongOver]). A song the streamer added themselves is their own music.
     */
    suspend fun song(snapshot: PlaybackSnapshot, nowMs: Long, mention: String?): String {
        val now = snapshot.nowPlaying?.takeIf { it.kind == NowPlayingKind.Live }
            ?: return if (snapshot.namelessPlays || snapshot.pollFailed) unknownSong(mention) else nothingPlays(mention)
        if (now.isLongOver(nowMs)) return unknownSong(mention)
        val name = now.track.name
        val artists = artistsOf(now.track)
        val request = now.request
        val requester = request?.requester?.let { it.displayName.ifBlank { it.login.orEmpty() } }.orEmpty()
        val isOwn = if (request != null) request.source == RequestSource.MANUAL else now.requesterKnown
        val text = when {
            isOwn -> getString(Res.string.chat_song_own_music, name, artists)
            requester.isNotBlank() -> getString(Res.string.chat_song_requested, name, artists, requester)
            else -> getString(Res.string.chat_song_plain, name, artists)
        }
        return mentioned(mention, text)
    }

    suspend fun nothingPlays(mention: String?): String = mentioned(mention, getString(Res.string.chat_song_nothing))

    private suspend fun unknownSong(mention: String?): String = mentioned(mention, getString(Res.string.chat_song_unknown))

    /**
     * The request handed over to Spotify, then the next [QUEUE_ITEMS] numbered, then where the asker's own requests
     * are and about how long that takes at [nowMs], when that can be told. One handed over that Spotify does not list is
     * not called next: many of the streamer's own songs can come first. Never longer than [MAX_CHARS]: numbered items are
     * dropped from the end, whole, and then the asker's last positions.
     */
    suspend fun queue(snapshot: PlaybackSnapshot, askerId: String?, nowMs: Long, mention: String?): String {
        fun Request.isAskers() = askerId != null && requester.twitchUserId == askerId
        val prefix = mention.orEmpty()
        val nextText = if (snapshot.handedOverOutOfSight) Res.string.chat_queue_sent else Res.string.chat_queue_next
        val next = snapshot.handedOver?.let { getString(nextText, it.track.name, artistsOf(it.track)) }
        val items = snapshot.queue.take(QUEUE_ITEMS).mapIndexed { i, r ->
            getString(Res.string.chat_queue_item, i + 1, r.track.name, artistsOf(r.track))
        }
        val youNextText = if (snapshot.handedOverOutOfSight) Res.string.chat_queue_you_sent else Res.string.chat_queue_you_next
        val youNext = snapshot.handedOver?.takeIf { it.isAskers() }?.let { getString(youNextText) }
        val own = snapshot.queue.withIndex().filter { it.value.isAskers() }.map { (index, _) ->
            val position = "#${index + 1}"
            snapshot.waitMs(index, nowMs)?.let { getString(Res.string.chat_queue_wait, position, minutes(it).coerceAtLeast(1)) } ?: position
        }

        if (next == null && items.isEmpty()) return prefix + getString(Res.string.chat_queue_empty)

        suspend fun render(items: List<String>, own: List<String>): String {
            val you = if (own.isEmpty()) null else getString(Res.string.chat_queue_you, own.joinToString(", "))
            return prefix + listOfNotNull(next, items.joinToString(" ").ifEmpty { null }, youNext, you).joinToString("; ")
        }

        var count = items.size
        while (count > 0 && render(items.take(count), own).length > MAX_CHARS) count--
        var positions = own.size
        while (positions > 1 && render(items.take(count), own.take(positions)).length > MAX_CHARS) positions--
        return render(items.take(count), own.take(positions))
    }

    /** For the viewer whose [request] starts to play. It answers no message, so it always names them. */
    suspend fun songStarted(request: Request): String = mentioned(
        "@${request.requester.displayName} ",
        getString(Res.string.chat_song_started, request.track.name, artistsOf(request.track)),
    )

    suspend fun wrongSong(removed: Request?, mention: String?): String = mentioned(
        mention,
        if (removed == null) {
            getString(Res.string.chat_wrongsong_none)
        } else {
            getString(Res.string.chat_wrongsong_removed, removed.track.name, artistsOf(removed.track))
        },
    )

    /** A `!wrongsong` of a viewer who only has a song waiting that the streamer plays again. */
    suspend fun wrongSongStays(mention: String?): String = mentioned(mention, getString(Res.string.chat_wrongsong_stays))

    /** A moderator's `!skip`: the song that was playing, or null when its name is not known ([ChatSkip.Skipped]). */
    suspend fun skipped(track: Track?, mention: String?): String = mentioned(
        mention,
        if (track == null) getString(Res.string.chat_skipped_no_name) else getString(Res.string.chat_skipped, track.name, artistsOf(track)),
    )

    /** A moderator's `!skip` that Spotify did not take: the song plays on. */
    suspend fun skipFailed(mention: String?): String = mentioned(mention, getString(Res.string.chat_skip_failed))

    /** The first of the [needed] votes to skip [track], and how to join in: with [commandName]. */
    suspend fun firstSkipVote(track: Track, needed: Int, commandName: String, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_vote_first, needed, track.name, artistsOf(track), "!$commandName"))

    /** Enough votes: the song that was skipped. */
    suspend fun votedAway(track: Track, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_voted_away, track.name, artistsOf(track)))

    /** A moderator's `!blacklist`: the song that was blocked and skipped. */
    suspend fun blacklisted(track: Track, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_blacklisted, track.name, artistsOf(track)))

    /** A moderator's `!blacklist` whose song had stopped playing by then: blocked, nothing skipped. */
    suspend fun blockedNotSkipped(track: Track, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_blocked_not_skipped, track.name, artistsOf(track)))

    /** A moderator's `!blacklist <position>`: the song that was blocked, and its request taken out. */
    suspend fun blockedAndRemoved(track: Track, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_blocked_and_removed, track.name, artistsOf(track)))

    /** A moderator's `!blacklist` that could not be saved: nothing was blocked or skipped. */
    suspend fun blacklistFailed(mention: String?): String = mentioned(mention, getString(Res.string.chat_blacklist_failed))

    /** A moderator's `!blacklist` right after a skip: the song it was meant for is over, and was not blocked. */
    suspend fun blacklistTooLate(mention: String?): String =
        mentioned(mention, getString(Res.string.chat_blacklist_too_late))

    /** A moderator's `!blacklist @viewer`. */
    suspend fun viewerBlacklisted(viewer: String, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_viewer_blacklisted, viewer))

    /** Twitch knows no [viewer]. */
    suspend fun viewerNotFound(viewer: String, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_viewer_not_found, viewer.take(MAX_NAME_CHARS)))

    /** Twitch gave no answer, or the block could not be saved: that viewer is not blocked. */
    suspend fun viewerBlacklistFailed(mention: String?): String =
        mentioned(mention, getString(Res.string.chat_viewer_blacklist_failed))

    suspend fun broadcasterNotBlocked(mention: String?): String =
        mentioned(mention, getString(Res.string.chat_blacklist_broadcaster))

    /** How `!blacklist`, configured as [commandName], is used. */
    suspend fun blacklistUsage(commandName: String, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_blacklist_usage, "!$commandName"))

    /**
     * A moderator's `!remove`: the removed request, or "No position n". Without a number ([position] null) it says how
     * the command, configured as [commandName], is used.
     */
    suspend fun removed(removed: Request?, position: Int?, commandName: String, mention: String?): String = mentioned(
        mention,
        when {
            removed != null -> getString(Res.string.chat_wrongsong_removed, removed.track.name, artistsOf(removed.track))
            position == null -> getString(Res.string.chat_remove_usage, "!$commandName")
            else -> return noPosition(position, mention)
        },
    )

    /** `!requests`: how requests stand, also right after the command changed that. */
    suspend fun requests(mode: RequestsMode, mention: String?): String = mentioned(
        mention,
        when (mode) {
            RequestsMode.Open -> getString(Res.string.chat_requests_open)
            RequestsMode.LastRound -> getString(Res.string.chat_requests_last_round)
            RequestsMode.Closed -> getString(Res.string.chat_requests_closed)
        },
    )

    /** `!requests` with another word than the ones it knows; it is configured as [commandName]. */
    suspend fun requestsUsage(commandName: String, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_requests_usage, "!$commandName"))

    /** The queue has no [position]. */
    suspend fun noPosition(position: Int, mention: String?): String =
        mentioned(mention, getString(Res.string.chat_remove_none, position.toString()))

    private suspend fun accepted(outcome: IntakeOutcome.Accepted): String {
        val track = outcome.request.track
        val name = track.name
        val artists = artistsOf(track)
        if (outcome.position <= 0) return getString(Res.string.chat_already_next, name, artists)
        val minutes = outcome.waitMs?.let(::minutes)
        return when {
            minutes == null -> getString(Res.string.chat_added_no_time, name, artists, outcome.position)
            minutes < 1 -> getString(Res.string.chat_added_soon, name, artists, outcome.position)
            else -> getString(Res.string.chat_added, name, artists, outcome.position, minutes)
        }
    }

    /** A wait in whole minutes, rounded up. */
    private fun minutes(waitMs: Long): Int = ceil(waitMs / 60_000.0).toInt()

    private suspend fun reason(reason: RejectReason): String = when (reason) {
        is RejectReason.NotATrack ->
            if (reason.kind == RejectReason.NotATrack.OTHER_LINK) {
                getString(Res.string.chat_rejected_other_link)
            } else {
                kindName(reason.kind)?.let { getString(Res.string.chat_rejected_not_a_track, it) }
                    ?: getString(Res.string.chat_rejected_not_a_track_generic)
            }
        RejectReason.NoMatch -> getString(Res.string.chat_rejected_no_match)
        RejectReason.Unplayable -> getString(Res.string.chat_rejected_unplayable)
        RejectReason.SpotifyUnavailable -> getString(Res.string.chat_rejected_spotify_unavailable)
        RejectReason.ViewerBlocked -> ""
        RejectReason.TrackBlocked -> getString(Res.string.chat_rejected_track_blocked)
        RejectReason.ArtistBlocked -> getString(Res.string.chat_rejected_artist_blocked)
        RejectReason.Explicit -> getString(Res.string.chat_rejected_explicit)
        is RejectReason.TooShort -> getString(Res.string.chat_rejected_too_short, minSec(reason.minMs))
        is RejectReason.TooLong -> getString(Res.string.chat_rejected_too_long, minSec(reason.maxMs))
        RejectReason.Closed -> getString(if (lastRound()) Res.string.chat_rejected_last_round else Res.string.chat_rejected_closed)
        is RejectReason.QueueFull -> getPluralString(Res.plurals.chat_rejected_queue_full, reason.max, reason.max)
        is RejectReason.ViewerLimit -> getPluralString(Res.plurals.chat_rejected_viewer_limit, reason.max, reason.max)
        is RejectReason.Cooldown -> getString(Res.string.chat_rejected_cooldown, minSec(reason.remainingMs))
        RejectReason.Duplicate -> getString(Res.string.chat_rejected_duplicate)
        is RejectReason.BelowMinimum -> getString(Res.string.chat_rejected_below_minimum, reason.minBits)
        RejectReason.ShortLinkUnresolved -> getString(Res.string.chat_rejected_short_link)
        is RejectReason.BelowMinimumAmount -> getString(
            Res.string.chat_rejected_below_minimum_amount,
            formatMoney(reason.minCents, reason.currency, Locale.getDefault()),
        )
        is RejectReason.OtherCurrency -> getString(Res.string.chat_rejected_other_currency, reason.currency)
    }

    private suspend fun kindName(kind: String): String? = when (kind) {
        "album" -> getString(Res.string.spotify_kind_album)
        "playlist" -> getString(Res.string.spotify_kind_playlist)
        "artist" -> getString(Res.string.spotify_kind_artist)
        "episode" -> getString(Res.string.spotify_kind_episode)
        "show" -> getString(Res.string.spotify_kind_show)
        else -> null
    }

    /** "m:ss", rounded up to the second. */
    private fun minSec(ms: Long): String {
        val seconds = ceil(ms.coerceAtLeast(0) / 1000.0).toLong()
        return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    }

    private fun artistsOf(track: Track) = track.artists.joinToString(", ")

    private fun mentioned(mention: String?, text: String) = mention.orEmpty() + text

    private companion object {
        const val QUEUE_ITEMS = 5
        const val MAX_CHARS = 500
        const val MAX_NAME_CHARS = 50
    }
}
