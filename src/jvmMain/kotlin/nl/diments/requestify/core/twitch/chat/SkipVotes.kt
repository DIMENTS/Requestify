package nl.diments.requestify.core.twitch.chat

/**
 * The votes against the request that plays, one per viewer. They are for that request only: with the next one they are
 * gone, also when it is the same song.
 */
internal class SkipVotes {
    enum class Vote {
        First,

        /** One more, and not enough yet. */
        Counted,

        /** The one that reaches the number; there is only one per request, unless its skip failed ([skipFailed]). */
        Decisive,

        /** This viewer voted already and more votes are needed, or the number was reached before. */
        Ignored,
    }

    private var requestId: String? = null
    private val voters = HashSet<String>()
    private var decided = false

    @Synchronized
    fun add(requestId: String, voterId: String, needed: Int): Vote {
        if (requestId != this.requestId) {
            this.requestId = requestId
            voters.clear()
            decided = false
        }
        val isNew = voters.add(voterId)
        return when {
            decided || (!isNew && voters.size < needed) -> Vote.Ignored
            voters.size >= needed -> Vote.Decisive.also { decided = true }
            voters.size == 1 -> Vote.First
            else -> Vote.Counted
        }
    }

    /**
     * Enough viewers voted against [requestId], but Spotify did not skip it: the next vote decides again, also one of a
     * viewer who voted already.
     */
    @Synchronized
    fun skipFailed(requestId: String) {
        if (requestId == this.requestId) decided = false
    }
}
