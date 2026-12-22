package nl.diments.requestify.core.twitch.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.playback.NowPlayingKind
import nl.diments.requestify.core.playback.PlaybackController
import nl.diments.requestify.core.playback.RequestEvent
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.settings.TwitchSettings

/**
 * Tells a viewer in chat that their song starts ([TwitchSettings.songStartPing]), when it waited [MIN_WAIT_MS] or
 * longer: whoever asked a moment ago is still watching. It runs while Twitch is connected; a song that starts without
 * Twitch gets no message later.
 */
class SongStartPing(
    private val controller: PlaybackController,
    private val settings: SettingsStore,
    private val replies: ChatReplies,
    private val sender: ChatReplySender,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
) {
    private val lock = Any()
    private var job: Job? = null

    fun start() {
        synchronized(lock) {
            if (job?.isActive == true) return
            // Undispatched: it listens before this returns, as the events are not repeated.
            job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                controller.events.collect { event -> if (event is RequestEvent.Started) pingSafely(event.request) }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            job?.cancel()
            job = null
        }
    }

    private suspend fun pingSafely(request: Request) {
        try {
            if (isDue(request)) sender.send(replies.songStarted(request), replyTo = null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // one message that fails never ends the others
        }
    }

    /**
     * [RequestEvent.Started] comes once per request, but also for one that turns out to have played while the app was
     * closed, and for one that is skipped as it starts: neither is what plays now.
     */
    private fun isDue(request: Request): Boolean {
        if (!settings.settings.value.twitch.songStartPing) return false
        if (request.requester.twitchUserId == null || clock() - request.createdAtEpochMs < MIN_WAIT_MS) return false
        val now = controller.snapshot().nowPlaying ?: return false
        return now.kind == NowPlayingKind.Live && now.isPlaying && now.request?.id == request.id
    }

    private companion object {
        const val MIN_WAIT_MS = 5 * 60_000L
    }
}
