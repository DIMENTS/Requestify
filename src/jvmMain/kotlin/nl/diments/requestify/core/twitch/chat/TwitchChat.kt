package nl.diments.requestify.core.twitch.chat

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nl.diments.requestify.core.intake.IncomingRequest
import nl.diments.requestify.core.intake.paidAskOf
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.model.isFreeViewerRequest
import nl.diments.requestify.core.playback.CHAT_SKIP_GAP_MS
import nl.diments.requestify.core.playback.ChatSkip
import nl.diments.requestify.core.playback.NowPlayingKind
import nl.diments.requestify.core.playback.PlaybackController
import nl.diments.requestify.core.playback.RemoveReason
import nl.diments.requestify.core.settings.ChatPermission
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.settings.TwitchSettings
import nl.diments.requestify.core.intake.RequestIntake
import nl.diments.requestify.core.twitch.TwitchApi
import nl.diments.requestify.core.twitch.TwitchResult
import nl.diments.requestify.core.stream.RequestsGate
import nl.diments.requestify.core.twitch.eventsub.EventSubClient
import nl.diments.requestify.core.twitch.eventsub.EventSubEvent

/**
 * Turns the broadcaster's chat into requests and answers: `!sr`, `!song`, `!queue` and `!wrongsong`, each answered as
 * a reply to the viewer's message through [sender]. Moderators and the broadcaster also have `!skip`, `!remove n`
 * and `!blacklist` (the playing song, a position in the queue or a @viewer); anyone else using them is ignored. So it
 * is with `!requests`, which opens and closes requests, but a moderator can only use that during a stream.
 * `!voteskip`, when it is on, is for the viewers who may use `!sr`.
 *
 * Ignored: everything while chat is switched off, messages from another channel in a shared chat (their
 * `sourceBroadcasterId` is not the broadcaster's), and the app's own replies. A `!sr` in a cheer or a redemption that
 * is a request already is ignored too: Twitch sends those as a chat message as well, and the song would come twice.
 *
 * `!sr` needs the role of the permission level (a higher role always may). The Followers level also lets every
 * subscriber, VIP, moderator and the broadcaster in; a plain viewer is looked up with [TwitchApi.follows]. A follower
 * stays a follower for the session; "not following" is believed for a minute (they may follow right after being
 * told). A failed lookup says nothing and is asked again next time. A refused viewer gets a short reply and no entry
 * in the Rejected list.
 */
class TwitchChat(
    private val events: Flow<EventSubEvent>,
    private val intake: RequestIntake,
    private val controller: PlaybackController,
    private val api: TwitchApi,
    private val settings: SettingsStore,
    private val replies: ChatReplies,
    private val sender: ChatReplySender,
    private val broadcasterId: () -> String?,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** What `!requests` opens and closes; null: that command is not there. */
    private val gate: RequestsGate? = null,
) {
    constructor(
        eventSub: EventSubClient,
        intake: RequestIntake,
        controller: PlaybackController,
        api: TwitchApi,
        settings: SettingsStore,
        replies: ChatReplies,
        sender: ChatReplySender,
        broadcasterId: () -> String?,
        scope: CoroutineScope,
        clock: () -> Long,
        gate: RequestsGate,
    ) : this(eventSub.events, intake, controller, api, settings, replies, sender, broadcasterId, scope, clock, gate)

    private val lock = Any()
    private var job: Job? = null

    /** Viewer ids the follower lookup found following: a follower stays one for the session. */
    private val followers = ConcurrentHashMap.newKeySet<String>()

    /** When the lookup last found a viewer not following: asked again after [NOT_FOLLOWING_FOR_MS], they may follow. */
    private val notFollowing = ConcurrentHashMap<String, Long>()
    private val followerCheck = Mutex()
    private val skipVotes = SkipVotes()

    /** When a `!blacklist` last skipped its song. Only the worker that handles the messages uses it. */
    private var blacklistSkippedAt: Long? = null

    fun start() {
        synchronized(lock) {
            if (job?.isActive == true) return
            followers.clear()
            notFollowing.clear()
            job = scope.launch {
                // The collector only hands messages over, so the event source is never held up; one worker handles
                // them one at a time in the order they came in (first come, first served, also for the replies).
                val inbox = Channel<EventSubEvent.ChatMessage>(Channel.UNLIMITED)
                coroutineScope {
                    launch { for (message in inbox) handleSafely(message) }
                    try {
                        events.collect { event -> if (event is EventSubEvent.ChatMessage) inbox.trySend(event) }
                    } finally {
                        inbox.close()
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

    private suspend fun handleSafely(message: EventSubEvent.ChatMessage) {
        try {
            handle(message)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // one broken message never ends the chat
        }
    }

    private suspend fun handle(message: EventSubEvent.ChatMessage) {
        val twitch = settings.settings.value.twitch
        if (!twitch.chatEnabled) return
        if (message.sourceBroadcasterId != null && message.sourceBroadcasterId != broadcasterId()) return
        // The bot's own replies come back through the streamer's chat subscription too.
        if (twitch.bot != null && message.chatterId == twitch.bot.userId) return
        if (sender.isOwnMessage(message.messageId)) return
        val command = parseChatCommand(message.text, twitch.commands) ?: return
        when (command) {
            is ChatCommand.Request -> if (!isRequestedElsewhere(message, twitch)) {
                // A cheermote is no part of the song's name.
                val asked = parseChatCommand(message.textWithoutCheermotes, twitch.commands) as? ChatCommand.Request
                request(message, asked ?: command, twitch.chatPermission, twitch.commands.request)
            }
            ChatCommand.Song -> reply(message, replies.song(controller.snapshot(), clock(), null))
            ChatCommand.Queue -> reply(message, replies.queue(controller.snapshot(), message.chatterId, clock(), null))
            ChatCommand.WrongSong -> wrongSong(message)
            // Moderator commands: anyone else is ignored without a word.
            ChatCommand.Skip -> if (isModerator(message)) skip(message)
            is ChatCommand.Remove -> if (isModerator(message)) remove(message, command.position, twitch.commands.remove)
            is ChatCommand.Blacklist -> if (isModerator(message)) blacklist(message, command.target, twitch.commands.blacklist)
            is ChatCommand.Requests -> gate?.let { requests(message, command.word, it, twitch.commands.requests) }
            ChatCommand.VoteSkip -> if (twitch.voteSkipEnabled) voteSkip(message, twitch)
        }
    }

    /**
     * Whether Bits or Channel Points make a request of [message]: a cheer that asks for a song, or the text of the reward.
     * A song's name with fewer Bits than the minimum is a free request like any other (`BitsSource` leaves it alone).
     */
    private fun isRequestedElsewhere(message: EventSubEvent.ChatMessage, twitch: TwitchSettings): Boolean {
        val points = twitch.channelPoints
        val ask = if (message.isCheer && twitch.bitsEnabled) paidAskOf(message.text, twitch.commands, message.textWithoutCheermotes) else null
        return (ask != null && (ask.linkOnly || message.cheeredBits >= twitch.bitsMinimum)) ||
            (points.enabled && points.rewardId != null && message.rewardId == points.rewardId)
    }

    private suspend fun request(
        message: EventSubEvent.ChatMessage,
        command: ChatCommand.Request,
        permission: ChatPermission,
        commandName: String,
    ) {
        when (mayRequest(message, permission)) {
            true -> Unit
            false -> {
                replies.denied(permission, null)?.let { reply(message, it) }
                return
            }
            // The follower lookup failed: nothing is said (the viewer may well follow); the next !sr asks again.
            null -> return
        }
        if (command.input.isBlank()) {
            reply(message, replies.usage(commandName, null))
            return
        }
        val outcome = intake.submit(
            IncomingRequest(
                id = message.messageId,
                input = command.input,
                linkOnly = false,
                requester = Requester(message.chatterName, message.chatterLogin, message.chatterId),
                source = RequestSource.CHAT,
                payment = null,
                receivedAtEpochMs = clock(),
                replyTo = message.messageId,
            ),
        )
        replies.outcome(outcome, mention = null, refundedPoints = false)?.let { reply(message, it) }
    }

    /** Null when it cannot be told now (the follower lookup failed). */
    private suspend fun mayRequest(message: EventSubEvent.ChatMessage, permission: ChatPermission): Boolean? {
        val role = roleOf(message.badges)
        return when (permission) {
            ChatPermission.Everyone -> true
            ChatPermission.Followers -> if (role != ChatRole.Viewer) true else follows(message.chatterId)
            ChatPermission.Subscribers -> role >= ChatRole.Subscriber
            ChatPermission.Vips -> role >= ChatRole.Vip
            ChatPermission.Moderators -> role >= ChatRole.Moderator
        }
    }

    /** Null when the lookup failed; it is asked again next time. */
    private suspend fun follows(userId: String): Boolean? {
        known(userId)?.let { return it }
        return followerCheck.withLock {
            known(userId)?.let { return@withLock it }
            when (val answer = api.follows(userId)) {
                is TwitchResult.Ok -> answer.value.also { following ->
                    if (following) followers += userId else notFollowing[userId] = clock()
                }
                else -> null
            }
        }
    }

    /** What the lookup said lately: true for good, false for [NOT_FOLLOWING_FOR_MS]; null when it has to ask. */
    private fun known(userId: String): Boolean? = when {
        userId in followers -> true
        notFollowing[userId]?.let { clock() - it < NOT_FOLLOWING_FOR_MS } == true -> false
        else -> null
    }

    /**
     * Removes the asker's newest queued request (never one handed over: the controller offers only queued ones). One that
     * played already is there because the streamer plays it again, so that is not theirs to take out: when they have no
     * other, the reply says so.
     */
    private suspend fun wrongSong(message: EventSubEvent.ChatMessage) {
        val removed = controller.removeMatching(RemoveReason.WrongSong) { queue ->
            val state = controller.snapshot()
            val newest = queue.withIndex()
                .filter { it.value.requester.twitchUserId == message.chatterId && !state.playsAgain(it.value) }
                .maxWithOrNull(compareBy({ it.value.createdAtEpochMs }, { it.index }))
            listOfNotNull(newest?.value)
        }.firstOrNull()
        val state = controller.snapshot()
        val stays = removed == null &&
            state.queue.any { it.requester.twitchUserId == message.chatterId && state.playsAgain(it) }
        reply(message, if (stays) replies.wrongSongStays(null) else replies.wrongSong(removed, null))
    }

    private fun isModerator(message: EventSubEvent.ChatMessage) = roleOf(message.badges) >= ChatRole.Moderator

    /**
     * The track that plays now, or null while Spotify has nothing active (the last-played card is not "playing") or gave
     * no news since well after its end.
     */
    private fun playingNow(): Track? =
        controller.snapshot().nowPlaying?.takeIf { it.kind == NowPlayingKind.Live && !it.isLongOver(clock()) }?.track

    /**
     * Skips like the app's own skip (a request next is handed over first) and says which song it was, or that Spotify did
     * not take the skip. Without a word right after another skip: somebody was first, and the song after it was not
     * meant ([PlaybackController.skipFromChat]).
     */
    private suspend fun skip(message: EventSubEvent.ChatMessage) {
        when (val skip = controller.skipFromChat()) {
            is ChatSkip.Skipped -> reply(message, replies.skipped(skip.track, null))
            ChatSkip.Refused -> reply(message, replies.skipFailed(null))
            ChatSkip.AlreadySkipped -> Unit
            ChatSkip.NothingPlays -> reply(message, replies.nothingPlays(null))
        }
    }

    /**
     * Removes queue position [position], numbered as `!queue` does; the request handed over cannot be removed. Without
     * a number it says how [commandName] is used.
     */
    private suspend fun remove(message: EventSubEvent.ChatMessage, position: Int?, commandName: String) {
        val removed = controller.removeMatching(RemoveReason.ModRemove) { offered ->
            val target = position?.let { controller.snapshot().queue.getOrNull(it - 1) }
            listOfNotNull(offered.firstOrNull { it.id == target?.id })
        }
        reply(message, replies.removed(removed.firstOrNull(), position, commandName, null))
    }

    private suspend fun blacklist(message: EventSubEvent.ChatMessage, target: BlacklistTarget, commandName: String) {
        when (target) {
            BlacklistTarget.PlayingSong -> blacklistPlaying(message)
            is BlacklistTarget.Position -> blacklistPosition(message, target.position)
            is BlacklistTarget.Viewer -> blacklistViewer(message, target.name)
            BlacklistTarget.Unclear -> reply(message, replies.blacklistUsage(commandName, null))
        }
    }

    /**
     * Blocks the playing track (by the moderator's login) and skips it, while it is still the one playing (otherwise the
     * reply says it was blocked only). A block that cannot be saved skips nothing and says so. Right after a skip it
     * blocks nothing, as it was meant for the song that is over, like [skip]. It says so, unless that skip was another
     * `!blacklist`: then two moderators meant the same song, and it is blocked.
     */
    private suspend fun blacklistPlaying(message: EventSubEvent.ChatMessage) {
        if (controller.justSkipped()) {
            val isBlocked = blacklistSkippedAt?.let { clock() - it in 0 until CHAT_SKIP_GAP_MS } == true
            if (!isBlocked) reply(message, replies.blacklistTooLate(null))
            return
        }
        val track = playingNow() ?: return reply(message, replies.song(controller.snapshot(), clock(), null))
        if (!intake.blockTrack(track, by = message.chatterLogin)) return reply(message, replies.blacklistFailed(null))
        val skipped = controller.skipIfPlaying(track.id)
        if (skipped) blacklistSkippedAt = clock()
        reply(message, if (skipped) replies.blacklisted(track, null) else replies.blockedNotSkipped(track, null))
    }

    /**
     * Opens or closes requests, or starts their last round, and says how they stand then; without a word it only says so.
     * The broadcaster always may, a moderator only during a stream (the broadcaster's own choice while offline stays),
     * and anyone else is ignored without a word. [commandName] is for the reply to another word than those.
     */
    private suspend fun requests(message: EventSubEvent.ChatMessage, word: RequestsWord?, gate: RequestsGate, commandName: String) {
        val role = roleOf(message.badges)
        if (role < ChatRole.Moderator || role == ChatRole.Moderator && !gate.status.value.live) return
        when (word) {
            RequestsWord.Unknown -> return reply(message, replies.requestsUsage(commandName, null))
            is RequestsWord.Choose -> gate.setMode(word.mode, by = message.chatterName.takeIf { role == ChatRole.Moderator })
            null -> Unit
        }
        reply(message, replies.requests(gate.status.value.mode, null))
    }

    /**
     * Blocks the song at queue position [position], numbered as `!queue` does, and takes that request out, also one the
     * rules do not apply to. One that Spotify takes at that very moment plays after all: the reply then says only that
     * the song is blocked.
     */
    private suspend fun blacklistPosition(message: EventSubEvent.ChatMessage, position: Int) {
        val request = controller.snapshot().queue.getOrNull(position - 1)
            ?: return reply(message, replies.noPosition(position, null))
        if (!intake.blockTrack(request.track, by = message.chatterLogin)) return reply(message, replies.blacklistFailed(null))
        intake.removeBlocked(request.id, RejectReason.TrackBlocked)
        val after = controller.loadedSnapshot()
        val removed = (after.queue + listOfNotNull(after.handedOver, after.playing)).none { it.id == request.id }
        reply(message, if (removed) replies.blockedAndRemoved(request.track, null) else replies.blockedNotSkipped(request.track, null))
    }

    /** Blocks the viewer called [name], whom Twitch looks up by login. Never the broadcaster. */
    private suspend fun blacklistViewer(message: EventSubEvent.ChatMessage, name: String) {
        val login = name.lowercase()
        val answer = if (LOGIN.matches(login)) api.userByLogin(login) else TwitchResult.NotFound
        val text = when {
            answer is TwitchResult.Ok && answer.value != null -> {
                val viewer = answer.value
                when {
                    viewer.id == broadcasterId() -> replies.broadcasterNotBlocked(null)
                    intake.blockViewer(viewer.id, viewer.login, by = message.chatterLogin) -> replies.viewerBlacklisted(viewer.displayName, null)
                    else -> replies.viewerBlacklistFailed(null)
                }
            }
            answer is TwitchResult.Ok || answer == TwitchResult.NotFound -> replies.viewerNotFound(name, null)
            else -> replies.viewerBlacklistFailed(null)
        }
        reply(message, text)
    }

    /**
     * A vote against the song that plays, which counts for a free viewer request only: what was paid for, the
     * streamer's own music and their own adds cannot be voted away. Nor can a paused song: the streamer stopped the
     * music, and a skip would start it again. Nor one that must be over by now, while Spotify gives no answer. Right after
     * a skip a vote was meant for the song that is over, like [skip].
     * Chat hears the first vote and the result; a vote that does not count gets no answer either, or chat would be full
     * of them. When Spotify does not take the skip nothing is said, and a vote from half a minute later tries again.
     */
    private suspend fun voteSkip(message: EventSubEvent.ChatMessage, twitch: TwitchSettings) {
        if (controller.justSkipped()) return
        val state = controller.loadedSnapshot()
        val playing = state.playing?.takeIf { it.isFreeViewerRequest } ?: return
        // The request can be left from before the app was closed, while Spotify has nothing active.
        if (state.nowPlaying?.track?.id != playing.track.id || (state.restOfTrackMs(clock()) ?: 0) <= 0) return
        val voter = Requester(message.chatterName, message.chatterLogin, message.chatterId)
        if (intake.isBlocked(voter) || mayRequest(message, twitch.chatPermission) != true) return
        val needed = twitch.voteSkipVotes.coerceIn(TwitchSettings.MIN_SKIP_VOTES, TwitchSettings.MAX_SKIP_VOTES)
        when (skipVotes.add(playing.id, message.chatterId, needed, clock())) {
            SkipVotes.Vote.First -> reply(message, replies.firstSkipVote(playing.track, needed, twitch.commands.voteSkip, null))
            SkipVotes.Vote.Decisive ->
                if (controller.skipIfPlaying(playing.track.id, byVotes = true)) {
                    reply(message, replies.votedAway(playing.track, null))
                } else {
                    skipVotes.skipFailed(playing.id, clock())
                }
            SkipVotes.Vote.Counted, SkipVotes.Vote.Ignored -> Unit
        }
    }

    private fun reply(message: EventSubEvent.ChatMessage, text: String) = sender.send(text, message.messageId)

    private companion object {
        /** How long "not following" is believed: a viewer told "followers only" may follow right after. */
        const val NOT_FOLLOWING_FOR_MS = 60_000L

        /** What a Twitch login looks like. */
        val LOGIN = Regex("[a-z0-9_]{1,25}")
    }
}
