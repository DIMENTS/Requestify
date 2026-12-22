package nl.diments.requestify.core.intake

import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.spotify.SpotifyCatalog
import nl.diments.requestify.core.spotify.SpotifyResult

/**
 * [catalog] with a memory for what viewers ask for: the same songs come back again and again, and Spotify allows only so
 * many calls. An answer counts for [KEEP_MS], in memory, for the last [MAX] lookups. Only one with a song that can be
 * played is remembered, never a failure or an empty answer: then the next viewer asks Spotify again. So a song that can
 * no longer be played is wrong for [KEEP_MS] at worst.
 */
class RememberingCatalog(private val catalog: SpotifyCatalog, private val clock: () -> Long) : SpotifyCatalog by catalog {
    private class Answer(val tracks: List<Track>, val atMs: Long)

    /** Least recently used first. Guarded by itself. */
    private val answers = object : LinkedHashMap<String, Answer>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Answer>) = size > MAX
    }

    override suspend fun track(id: String): SpotifyResult<Track> {
        val key = "track:$id"
        remembered(key)?.let { return SpotifyResult.Ok(it.single()) }
        return catalog.track(id).also { if (it is SpotifyResult.Ok) remember(key, listOf(it.value)) }
    }

    override suspend fun searchTracks(query: String, limit: Int): SpotifyResult<List<Track>> {
        val key = "search:$limit:${query.trim().lowercase().replace(Regex("\\s+"), " ")}"
        remembered(key)?.let { return SpotifyResult.Ok(it) }
        return catalog.searchTracks(query, limit).also { if (it is SpotifyResult.Ok) remember(key, it.value) }
    }

    private fun remembered(key: String): List<Track>? = synchronized(answers) {
        val answer = answers[key] ?: return null
        if (clock() - answer.atMs in 0 until KEEP_MS) answer.tracks else null.also { answers.remove(key) }
    }

    private fun remember(key: String, tracks: List<Track>) {
        if (tracks.none { it.isPlayable }) return
        synchronized(answers) { answers[key] = Answer(tracks, clock()) }
    }

    private companion object {
        const val KEEP_MS = 30 * 60_000L
        const val MAX = 200
    }
}
