package nl.diments.requestify.core.queue

import kotlinx.serialization.Serializable
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.rules.Rules
import nl.diments.requestify.core.storage.JsonFileStore

@Serializable
data class PlayedEntry(val request: Request, val playedAtEpochMs: Long)

/**
 * The last song seen playing, where it was at [playedAtEpochMs]: shown at startup before Spotify answers. [request]
 * is who asked for it, null for the streamer's own music (and in files written before it was kept).
 */
@Serializable
data class LastPlayed(
    val track: Track,
    val progressMs: Long,
    val playedAtEpochMs: Long,
    val request: Request? = null,
)

/**
 * [handedOverAtEpochMs] is when [handedOver] went to Spotify's queue (wall time); null without it, and in files
 * written before it was kept. [handedOverCleared]: the end-of-stream clear came after that, so [handedOver] no longer goes
 * back to [queue] when Spotify does not play it.
 */
@Serializable
data class PersistedPlayback(
    val queue: RequestQueue = RequestQueue(),
    val handedOver: Request? = null,
    val playing: Request? = null,
    val history: List<PlayedEntry> = emptyList(),
    val lastPlayed: LastPlayed? = null,
    val handedOverAtEpochMs: Long? = null,
    val handedOverCleared: Boolean = false,
)

class QueueStore(private val file: JsonFileStore<PersistedPlayback>) {
    /** Throws [nl.diments.requestify.core.storage.StoreReadException] while the file cannot be read; never save then. */
    fun load(): PersistedPlayback = file.read()

    /** Keeps only the played entries that [kept] keeps. */
    fun save(p: PersistedPlayback) {
        file.write(p.copy(history = kept(p.history.sortedByDescending { it.playedAtEpochMs })))
    }

    companion object {
        /** How many played entries the Played tab shows; at least these are kept. */
        const val MAX_HISTORY = 50

        /** The most played entries kept: queue.json is written at every change. */
        private const val MAX_KEPT = 300

        /**
         * The played entries worth keeping of [newestFirst]: the [MAX_HISTORY] newest, and up to [MAX_KEPT] that the
         * longest "no duplicates" window ([Rules.MAX_DUPLICATE_WINDOW_MINUTES]) can still ask for.
         */
        fun kept(newestFirst: List<PlayedEntry>): List<PlayedEntry> {
            val since = (newestFirst.firstOrNull() ?: return newestFirst).playedAtEpochMs - Rules.MAX_DUPLICATE_WINDOW_MINUTES * 60_000L
            return newestFirst.take(MAX_KEPT).filterIndexed { i, entry -> i < MAX_HISTORY || entry.playedAtEpochMs >= since }
        }
    }
}
