package nl.diments.requestify.ui.home

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nl.diments.requestify.core.intake.AddAnywayLookup
import nl.diments.requestify.core.intake.RejectedEntry
import nl.diments.requestify.core.intake.RejectedStore
import nl.diments.requestify.core.intake.RequestIntake
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.PlaybackController
import nl.diments.requestify.core.playback.SpotifyHealth
import nl.diments.requestify.core.queue.PlayedEntry
import nl.diments.requestify.core.queue.QueueStore
import nl.diments.requestify.core.queue.RequestQueue
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.spotify.ShortLinkTarget
import nl.diments.requestify.core.spotify.SpotifyCatalog
import nl.diments.requestify.core.spotify.SpotifyInput
import nl.diments.requestify.core.spotify.SpotifyResult
import nl.diments.requestify.core.spotify.classifySpotifyInput
import nl.diments.requestify.core.spotify.found

/** Why the add field shows no results. */
sealed interface AddMessage {
    data object NoResults : AddMessage
    data class NotATrack(val kind: String) : AddMessage

    /** A link to something else than Spotify. */
    data object OtherLink : AddMessage
    data object SpotifyUnavailable : AddMessage

    /** Spotify knows it, but cannot play it in the streamer's country. */
    data object Unplayable : AddMessage
}

/**
 * Everything the Home screen shows. [handedOver] is the request Spotify has queued but not started yet (it is
 * not in [queue]), and with [handedOverRemovable] Spotify does not list it, so it can be removed;
 * [upcoming] is what Spotify itself plays after the requests, without [handedOver];
 * [queueDurationMs] counts the requests only. A queue that cannot be saved shows in the app-wide save banner;
 * [loadFailing] is true while the saved queue could not be read yet (it is retried). While [lookingUp], [results] still
 * answer the previous input and must not be acted on.
 */
data class HomeUiState(
    val queue: List<Request>,
    val queueDurationMs: Long,
    val history: List<PlayedEntry>,
    val nowPlaying: NowPlaying?,
    val health: SpotifyHealth,
    val results: List<Track>,
    val addMessage: AddMessage?,
    val handedOver: Request? = null,
    val handedOverRemovable: Boolean = false,
    val lookingUp: Boolean = false,
    val loadFailing: Boolean = false,
    val upcoming: List<Track> = emptyList(),
    /** The Rejected tab, newest first, and [rejectedBadge]: how many of them are paid. */
    val rejected: List<RejectedEntry> = emptyList(),
    val rejectedBadge: Int = 0,
    /** How "Add anyway" goes on for [rejected] ones whose song was never looked up, by id. */
    val addAnywayLookups: Map<String, AddAnywayLookup> = emptyMap(),
    /** The last block could not be saved to the blacklist; it clears with the next block that is saved. */
    val blockFailing: Boolean = false,
    /** What was removed last, as long as that can be undone. */
    val undo: Undo? = null,
) {
    /** Something can be skipped: the song shown, or a local file or a podcast, which Spotify plays without a song to show. */
    val canSkip: Boolean get() = nowPlaying != null || health == SpotifyHealth.Ok
}

/** Runs on the caller's [scope] (an app-lifetime scope); it starts nothing that outlives it. */
class HomeViewModel(
    private val controller: PlaybackController,
    private val catalog: SpotifyCatalog,
    settings: SettingsStore,
    private val intake: RequestIntake,
    private val rejected: RejectedStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    /** [results] and [message] answer [input]; while [lookingUp], the results are the previous input's. */
    private class AddState(
        val input: String = "",
        val results: List<Track> = emptyList(),
        val message: AddMessage? = null,
        val lookingUp: Boolean = false,
    )

    private class HandedOver(val request: Request?, val removable: Boolean)

    private class Playback(
        val queue: List<Request>,
        val queueDurationMs: Long,
        val handedOver: HandedOver,
        val upcoming: List<Track>,
        val history: List<PlayedEntry>,
        val nowPlaying: NowPlaying?,
    )

    private class Storage(val persistError: String?, val loadError: String?, val blockFailed: Boolean)

    /** What only this screen knows: the add field, and what was removed last. */
    private class Own(val add: AddState, val undo: Undo?)

    private class Rejections(val entries: List<RejectedEntry>, val paidCount: Int, val lookups: Map<String, AddAnywayLookup>)

    private val add = MutableStateFlow(AddState())
    private val blockFailed = MutableStateFlow(false)
    private val undo = MutableStateFlow<Undo?>(null)
    private val undoHeld = MutableStateFlow(false)
    private var lookup: Job? = null

    val settings: StateFlow<Settings> = settings.settings

    val state: StateFlow<HomeUiState> = combine(
        combine(
            controller.queue,
            combine(controller.handedOver, controller.handedOverOutOfSight, ::HandedOver),
            controller.upcoming,
            controller.history,
            controller.nowPlaying,
            ::playback,
        ),
        controller.health,
        combine(controller.persistError, controller.loadError, blockFailed, ::Storage),
        combine(rejected.entries, rejected.paidCount, intake.addAnywayLookups, ::Rejections),
        combine(add, undo, ::Own),
        ::uiState,
    ).stateIn(scope, SharingStarted.Eagerly, initialState())

    init {
        scope.launch {
            combine(undo, undoHeld, ::Pair).collectLatest { (offered, held) ->
                if (offered == null || held) return@collectLatest
                delay(UNDO_MS)
                undo.compareAndSet(offered, null)
            }
        }
    }

    /**
     * A track link is looked up at once, search text after a [SEARCH_DEBOUNCE_MS] pause in typing. Until the
     * answer arrives the previous results stay on screen, marked as stale ([HomeUiState.lookingUp]).
     */
    fun onAddInput(text: String) {
        lookup?.cancel()
        when (val input = classifySpotifyInput(text)) {
            SpotifyInput.Empty -> add.value = AddState()
            is SpotifyInput.NotATrack -> add.value = AddState(text, message = AddMessage.NotATrack(input.kind))
            is SpotifyInput.ArtistId -> add.value = AddState(text, message = AddMessage.NotATrack("artist"))
            SpotifyInput.OtherLink -> add.value = AddState(text, message = AddMessage.OtherLink)
            is SpotifyInput.TrackId -> lookUp(text) { catalog.track(input.id).found() }
            // A short link is followed first; one to an album or artist says so, like a full link does.
            is SpotifyInput.ShortLink -> {
                add.value = AddState(text, results = add.value.results, lookingUp = true)
                lookup = scope.launch {
                    val state = when (val target = intake.followShortLink(input)) {
                        is ShortLinkTarget.Link -> when (val linked = target.input) {
                            is SpotifyInput.TrackId -> answer(text, catalog.track(linked.id).found())
                            is SpotifyInput.NotATrack -> AddState(text, message = AddMessage.NotATrack(linked.kind))
                            is SpotifyInput.ArtistId -> AddState(text, message = AddMessage.NotATrack("artist"))
                            else -> AddState(text, message = AddMessage.NoResults)
                        }
                        ShortLinkTarget.Unresolvable -> AddState(text, message = AddMessage.NoResults)
                        ShortLinkTarget.Unreachable -> AddState(text, message = AddMessage.SpotifyUnavailable)
                    }
                    ensureActive() // newer input replaced this lookup while it ran
                    add.value = state
                }
            }
            is SpotifyInput.SearchText -> lookUp(text) {
                delay(SEARCH_DEBOUNCE_MS)
                catalog.searchTracks(input.query, SEARCH_LIMIT).valueOrNull()
            }
        }
    }

    /**
     * Enter in the add field: queues the first result, but only when the results answer exactly [input] (so
     * never a previous search's while the next one is still pending). Returns whether a track was queued.
     */
    fun onAddSubmit(input: String): Boolean {
        val current = add.value
        val first = current.results.firstOrNull()
        if (input.isBlank() || current.lookingUp || current.input != input || first == null) return false
        onAddTrack(first)
        return true
    }

    /** Queues [track] as the streamer's own free request, at the end, and clears the results. */
    fun onAddTrack(track: Track) {
        lookup?.cancel()
        add.value = AddState()
        intake.addOwn(
            Request(
                id = newId(),
                track = track,
                requester = Requester(""),
                source = RequestSource.MANUAL,
                payment = null,
                createdAtEpochMs = clock(),
            ),
        )
    }

    /** The X on a request: it leaves the queue, and can be put back for a while ([HomeUiState.undo]). */
    fun onRemove(id: String) = controller.remove(id) { removed ->
        undo.value = Undo(removed.request.track.name) { intake.putBack(removed) }
    }

    /** Puts back what was removed, once: it does nothing when [undo] is not offered any more. */
    fun onUndo(undo: Undo) {
        if (this.undo.compareAndSet(undo, null)) undo.restore()
    }

    /** What was removed stays removed. */
    fun onUndoClose(undo: Undo) {
        this.undo.compareAndSet(undo, null)
    }

    /** While [held] (the pointer is on it, or the focus in it) the offer to undo stays; then its time starts again. */
    fun onUndoHeld(held: Boolean) {
        undoHeld.value = held
    }

    /** A request that has [played] goes first in the queue, to play again. */
    fun onPlayAgain(played: Request) = intake.playAgain(played)

    fun onMove(id: String, toIndex: Int) = controller.move(id, toIndex)

    /**
     * "Add anyway" on a rejected request: it is queued past the rules and leaves the Rejected list, once its song is found
     * when that was never looked up ([HomeUiState.addAnywayLookups]).
     */
    fun onAddAnyway(id: String) = intake.addAnyway(id)

    /** Takes a rejected request off the list; it can be put back for a while ([HomeUiState.undo]). */
    fun onDismiss(id: String) {
        val dismissed = intake.dismiss(id) ?: return
        val entry = dismissed.entry
        undo.value = Undo(entry.request?.track?.name ?: entry.input) { intake.restore(dismissed) }
    }

    /** Blocks [target] for good: the queue is swept of what it now matches. Nothing is skipped. */
    fun onBlock(target: BlockTarget) {
        scope.launch { block(target) }
    }

    /**
     * A queue row's block menu: blocks [target] (the queue is swept of what it now matches) and takes that row's
     * [request] out too, also the streamer's own add or one let in anyway, which the sweep leaves alone. Nothing is
     * taken out when the block could not be saved.
     */
    fun onBlockFromRow(request: Request, target: BlockTarget) {
        scope.launch {
            if (!block(target)) return@launch
            val reason = when (target) {
                is BlockTarget.Song -> RejectReason.TrackBlocked
                is BlockTarget.Artist -> RejectReason.ArtistBlocked
                is BlockTarget.Viewer -> RejectReason.ViewerBlocked
            }
            intake.removeBlocked(request.id, reason)
        }
    }

    /**
     * Now Playing's block menu: blocks [target], and skips the song when it is the song or its artist that was
     * blocked, as long as that song is still the one playing. Blocking a viewer leaves what is playing alone. A block
     * that could not be saved skips nothing.
     */
    fun onBlockCurrentAndSkip(target: BlockTarget) {
        scope.launch {
            if (!block(target)) return@launch
            when (target) {
                is BlockTarget.Song -> controller.skipIfPlaying(target.track.id)
                is BlockTarget.Artist -> controller.skipIfPlaying(target.track.id)
                is BlockTarget.Viewer -> Unit
            }
        }
    }

    /**
     * The streamer blocks: no moderator is named. A viewer without a login is blocked under their name. Returns
     * false when the blacklist could not be written (then [HomeUiState.blockFailing] is set until a block succeeds);
     * blocking what is blocked already counts as done.
     */
    private suspend fun block(target: BlockTarget): Boolean {
        val saved = when (target) {
            is BlockTarget.Song -> intake.blockTrack(target.track, by = null)
            is BlockTarget.Artist -> {
                val id = target.track.artistIds.firstOrNull()
                val name = target.track.artists.firstOrNull().orEmpty()
                if (id != null || name.isNotBlank()) intake.blockArtist(id, name, by = null) else true
            }
            is BlockTarget.Viewer -> target.requester.twitchUserId?.let { userId ->
                intake.blockViewer(userId, target.requester.login ?: target.requester.displayName, by = null)
            } ?: true
        }
        blockFailed.value = !saved
        return saved
    }

    fun onPrevious() {
        scope.launch { controller.previous() }
    }

    fun onSkip() {
        scope.launch { controller.skip() }
    }

    fun onTogglePause() {
        scope.launch { controller.togglePause() }
    }

    /** Looks up the results for [input]; [find] returns null when Spotify could not answer. */
    private fun lookUp(input: String, find: suspend () -> List<Track>?) {
        add.value = AddState(input, results = add.value.results, lookingUp = true)
        lookup = scope.launch {
            val found = find()
            ensureActive() // newer input replaced this lookup while it ran
            add.value = answer(input, found)
        }
    }

    /**
     * What to show for [input] now that Spotify [found] these tracks, null when it could not answer. A track it cannot
     * play is not offered: once at the head of the queue it could hold up every request behind it.
     */
    private fun answer(input: String, found: List<Track>?): AddState {
        val playable = found.orEmpty().filter { it.isPlayable }
        return when {
            found == null -> AddState(input, message = AddMessage.SpotifyUnavailable)
            found.isEmpty() -> AddState(input, message = AddMessage.NoResults)
            playable.isEmpty() -> AddState(input, message = AddMessage.Unplayable)
            else -> AddState(input, results = playable)
        }
    }

    private fun <T> SpotifyResult<T>.valueOrNull(): T? = (this as? SpotifyResult.Ok)?.value

    private fun initialState() = uiState(
        playback(
            controller.queue.value,
            HandedOver(controller.handedOver.value, controller.handedOverOutOfSight.value),
            controller.upcoming.value,
            controller.history.value,
            controller.nowPlaying.value,
        ),
        controller.health.value,
        Storage(controller.persistError.value, controller.loadError.value, blockFailed.value),
        Rejections(rejected.entries.value, rejected.paidCount.value, intake.addAnywayLookups.value),
        Own(add.value, undo.value),
    )

    private fun playback(
        queue: RequestQueue,
        handedOver: HandedOver,
        upcoming: List<Track>,
        history: List<PlayedEntry>,
        nowPlaying: NowPlaying?,
    ) = Playback(queue.items, queue.totalDurationMs, handedOver, upcoming, history, nowPlaying)

    private fun uiState(
        playback: Playback,
        health: SpotifyHealth,
        storage: Storage,
        rejections: Rejections,
        own: Own,
    ) = HomeUiState(
        queue = playback.queue,
        queueDurationMs = playback.queueDurationMs,
        history = playback.history.take(QueueStore.MAX_HISTORY),
        nowPlaying = playback.nowPlaying,
        health = health,
        results = own.add.results,
        addMessage = own.add.message,
        handedOver = playback.handedOver.request,
        handedOverRemovable = playback.handedOver.removable,
        lookingUp = own.add.lookingUp,
        loadFailing = storage.loadError != null,
        blockFailing = storage.blockFailed,
        upcoming = playback.upcoming,
        rejected = rejections.entries,
        rejectedBadge = rejections.paidCount,
        addAnywayLookups = rejections.lookups,
        undo = own.undo,
    )

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 300L
        const val SEARCH_LIMIT = 5

        /** How long a removal can be undone: Material's long snackbar. */
        const val UNDO_MS = 10_000L
    }
}

/** What a block menu blocks: a song, a song's (first) artist, or the viewer who asked for it. */
sealed interface BlockTarget {
    data class Song(val track: Track) : BlockTarget
    data class Artist(val track: Track) : BlockTarget
    data class Viewer(val requester: Requester) : BlockTarget
}
