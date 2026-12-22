package nl.diments.requestify.core.twitch.chat

/**
 * The votes against the request that plays, one per viewer. They are for that request only: with the next one they are
 * gone, also when it is the same song.
 */
internal class SkipVotes {
    enum class Vote {
        First,

        /** One more, and not enough yet, or the skip just failed ([skipFailed]). */
        Counted,

        /** The one that reaches the number; there is only one per request, unless its skip failed ([skipFailed]). */
        Decisive,

        /** This viewer voted already and more votes are needed, or the number was reached before. */
        Ignored,
    }

    private var requestId: String? = null
    private val voters = HashSet<String>()
    private var decided = false

    /** When Spotify last did not skip [requestId]. */
    private var failedAtMs: Long? = null

    @Synchronized
    fun add(requestId: String, voterId: String, needed: Int, nowMs: Long): Vote {
        if (requestId != this.requestId) {
            this.requestId = requestId
            voters.clear()
            decided = false
            failedAtMs = null
        }
        val isNew = voters.add(voterId)
        val justFailed = failedAtMs?.let { nowMs - it in 0 until AGAIN_AFTER_MS } == true
        return when {
            decided || (!isNew && (voters.size < needed || justFailed)) -> Vote.Ignored
            voters.size >= needed && !justFailed -> Vote.Decisive.also { decided = true }
            voters.size == 1 -> Vote.First
            else -> Vote.Counted
        }
    }

    /**
     * Enough viewers voted against [requestId], but Spotify did not skip it: the first vote from [AGAIN_AFTER_MS] later
     * decides again, also one of a viewer who voted already. Not sooner, as every try costs Spotify calls.
     */
    @Synchronized
    fun skipFailed(requestId: String, nowMs: Long) {
        if (requestId != this.requestId) return
        decided = false
        failedAtMs = nowMs
    }

    private companion object {
        const val AGAIN_AFTER_MS = 30_000L
    }
}
