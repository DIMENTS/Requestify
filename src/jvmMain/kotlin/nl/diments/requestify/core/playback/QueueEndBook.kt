package nl.diments.requestify.core.playback

/** How many songs of its queue Spotify lists at most. */
private const val SPOTIFY_QUEUE_LIST = 20

/** How many songs a request may stay out of sight before it counts as gone after all. */
private const val MAX_SONGS_OUT_OF_SIGHT = 10

/**
 * Whether Spotify still has the handed-over request while its queue does not list it. Spotify lists only the first
 * [SPOTIFY_QUEUE_LIST] songs, so behind that many of the streamer's own the request is there, but out of sight. Taken for
 * gone it would be added again at every song change, and play as many times.
 *
 * It only counts as out of sight when a full list was read without it a while after the hand-over (right after it Spotify
 * may not list it yet), and as long as the list just moves on: it is gone when that gets shorter or changes (the streamer
 * cleared the queue), or after [MAX_SONGS_OUT_OF_SIGHT] songs, so a request Spotify dropped never holds up the others for
 * good. Not thread-safe: used only under the controller's `spotifyMutex`.
 */
internal class QueueEndBook(private val config: PlaybackConfig, private val clock: () -> Long) {
    private var sentAtMs = 0L

    /** Spotify listed the request, or has fewer songs than it can list: from now on it is gone when it is not listed. */
    private var inSight = false

    /** The full list last read, all of it before the request. Null while the request is not known to be out of sight. */
    private var before: List<String>? = null
    private var songs = 0

    /** A request went to Spotify's queue. */
    fun handedOver() {
        sentAtMs = clock()
        inSight = false
        before = null
        songs = 0
    }

    /**
     * Spotify listed [queue] while the request for [trackId] is handed over. True when it should be read again on the next
     * tick: the request may not be listed yet.
     */
    fun listed(queue: List<String>, trackId: String): Boolean {
        if (trackId in queue || queue.size < SPOTIFY_QUEUE_LIST) inSight = true
        if (inSight) return false
        if (before == null && clock() - sentAtMs in 0 until config.playIntentSettleMs) return true
        before = queue
        return false
    }

    /** Whether Spotify still has the request for [trackId], now that another song plays and it lists [queue]. */
    fun stillHas(trackId: String, queue: List<String>): Boolean {
        if (trackId in queue) {
            inSight = true
            return true
        }
        val from = before
        if (inSight || from == null || queue.size < SPOTIFY_QUEUE_LIST || !movedOn(from, queue)) return false
        if (++songs > MAX_SONGS_OUT_OF_SIGHT) return false
        before = queue
        return true
    }

    /** [to] is [from] without the songs that played since, and with others after it. */
    private fun movedOn(from: List<String>, to: List<String>): Boolean =
        from.indices.any { played -> to.take(from.size - played) == from.drop(played) }
}
