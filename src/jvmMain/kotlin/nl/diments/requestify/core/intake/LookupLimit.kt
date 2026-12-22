package nl.diments.requestify.core.intake

/**
 * Holds a viewer back who keeps Spotify busy for nothing: when the last [LOOKUPS] songs looked up for them came within
 * [WINDOW_MS] and none was accepted, the next request is refused and what follows is ignored, for [HOLD_MS]. In memory
 * only.
 */
internal class LookupLimit(private val clock: () -> Long) {
    private class Viewer {
        /** When the last lookups without an accepted request were, oldest first. */
        val misses = ArrayDeque<Long>()
        var heldUntilMs: Long? = null
    }

    /** By viewer id; guarded by itself. */
    private val viewers = HashMap<String, Viewer>()

    /** How long [viewerId] is still held back; null when they are not. */
    fun heldMs(viewerId: String): Long? = synchronized(viewers) {
        // A clock that was set back does not hold anyone longer.
        viewers[viewerId]?.heldUntilMs?.let { it - clock() }?.takeIf { it in 1..HOLD_MS }
    }

    /** Before a song is looked up for [viewerId]: holds them back from now on when it is one too many, and says how long. */
    fun holdBack(viewerId: String): Long? = synchronized(viewers) {
        val viewer = viewers[viewerId] ?: return null
        if (viewer.misses.size < LOOKUPS || clock() - viewer.misses.first() !in 0 until WINDOW_MS) return null
        viewer.misses.clear()
        viewer.heldUntilMs = clock() + HOLD_MS
        HOLD_MS
    }

    /** A song was looked up for [viewerId]; [accepted]: their request is in the queue. */
    fun lookedUp(viewerId: String, accepted: Boolean): Unit = synchronized(viewers) {
        if (accepted) {
            viewers.remove(viewerId)
            return
        }
        val now = clock()
        viewers.values.removeAll { (it.misses.lastOrNull() ?: 0) <= now - WINDOW_MS && (it.heldUntilMs ?: 0) <= now }
        val misses = viewers.getOrPut(viewerId) { Viewer() }.misses
        misses.addLast(now)
        if (misses.size > LOOKUPS) misses.removeFirst()
    }

    private companion object {
        const val LOOKUPS = 4
        const val WINDOW_MS = 60_000L
        const val HOLD_MS = 60_000L
    }
}
