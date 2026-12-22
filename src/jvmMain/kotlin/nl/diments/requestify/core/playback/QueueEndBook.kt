package nl.diments.requestify.core.playback

/**
 * Spotify lists the first 20 songs of its queue. Local files and episodes among them are left out, so a list this long can
 * be a full one.
 */
private const val FULL_LIST = 15

/**
 * How many songs a request may be missing after it went to Spotify again, until the next one no longer waits for it. With
 * this many it still shows up behind 30 of the streamer's own songs: 20 are listed, and one song goes by before it is sent
 * again.
 */
private const val MAX_SONGS_MISSING = 10

/**
 * Whether Spotify still has the handed-over request while its queue does not list it. A full list without the request
 * can mean two things: it is behind more of the streamer's own songs than Spotify lists, or Spotify dropped it. Only
 * sending it once more tells: when that one is listed (or plays), the first was dropped, and it cost one song. When it
 * is not listed either the request is out of sight, and Spotify counts as having it as long as the list just moves on.
 * So it is added twice at most, however long the streamer's queue is.
 *
 * It is gone when Spotify listed it before, lists fewer songs than it can, or lists others at once (the streamer cleared
 * the queue). When it is not listed for [MAX_SONGS_MISSING] songs either it is [stuck]: Spotify takes it but never plays it,
 * as with an explicit song on an account that blocks those, or it is behind still more of the streamer's own songs. Not
 * thread-safe: used only under the controller's `spotifyMutex`.
 */
internal class QueueEndBook(private val config: PlaybackConfig, private val clock: () -> Long) {
    private var requestId: String? = null
    private var sentAtMs = 0L

    /** How often in a row [requestId] went to Spotify without ever being listed. */
    private var sends = 0

    /** Spotify listed the request, or has fewer songs than it can list: from now on it is gone when it is not listed. */
    private var inSight = false

    /** The full list last read, all of it before the request. Null while the request is not known to be out of sight. */
    private var before: List<String>? = null

    /** Spotify lists other songs at once than [before]. */
    private var replaced = false

    /** How often [requestId] went to Spotify since it was last listed, also when a short list said that it was gone. */
    private var copies = 0

    /** How many songs started since the second of [copies], none of them this one. */
    private var songsMissing = 0

    /** The last song that played. One that goes on after a pause, when Spotify had nothing active, did not start again. */
    private var lastSong: String? = null

    /** Spotify took the request more than once, and still does not list it after [MAX_SONGS_MISSING] songs. */
    val stuck: Boolean get() = songsMissing >= MAX_SONGS_MISSING

    /** Spotify took the request, and does not list it although it had the time to. */
    val outOfSight: Boolean get() = stuck || (!inSight && before != null)

    /**
     * The request with [id] went to Spotify's queue. One that was [stuck] starts over: somebody asked for it again, or the
     * songs before it were gone.
     */
    fun handedOver(id: String) {
        val again = id == requestId && !stuck
        sends = if (again && !inSight) sends + 1 else 1
        copies = if (again) copies + 1 else 1
        if (!again) songsMissing = 0
        requestId = id
        sentAtMs = clock()
        inSight = false
        before = null
        replaced = false
    }

    /**
     * Spotify listed [queue] while the request for [trackId] is handed over. True when it should be read again on the next
     * tick: the request may not be listed yet.
     */
    fun listed(queue: List<String>, trackId: String): Boolean {
        look(queue, trackId)
        if (inSight) return false
        val from = before
        if (from == null && clock() - sentAtMs in 0 until config.playIntentSettleMs) return true
        if (from != null && !movedOn(from, queue)) replaced = true
        before = queue
        return false
    }

    /**
     * Whether Spotify still has the request for [trackId], now that another [song] plays, or nothing at all (null), and it
     * lists [queue]. One that is [stuck] although it was sent again after each of those songs counts as there: sending it
     * another time is no use.
     */
    fun stillHas(trackId: String, queue: List<String>, song: String?): Boolean {
        look(queue, trackId)
        if (trackId in queue) return true
        if (song != null && song != lastSong) {
            lastSong = song
            if (copies > 1) songsMissing++
        }
        if (stuck && copies > MAX_SONGS_MISSING) return true
        val from = before
        if (inSight || replaced || sends < 2 || (from != null && !movedOn(from, queue))) return false
        if (from != null) before = queue
        return true
    }

    private fun look(queue: List<String>, trackId: String) {
        if (trackId in queue || queue.size < FULL_LIST) inSight = true
        if (trackId in queue) {
            copies = 0
            songsMissing = 0
        }
    }

    /** [to] is [from] without the songs that played since, and with others after it. */
    private fun movedOn(from: List<String>, to: List<String>): Boolean =
        from.indices.any { played -> to.take(from.size - played) == from.drop(played) }
}
