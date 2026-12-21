package nl.diments.requestify.core.queue

import kotlinx.serialization.Serializable
import nl.diments.requestify.core.model.Request

@Serializable
data class RequestQueue(val items: List<Request> = emptyList()) {
    val head: Request? get() = items.firstOrNull()
    val totalDurationMs: Long get() = items.sumOf { it.track.durationMs }

    /**
     * Free requests append. With [paidPriority], a paid one goes right after the last paid request (or at 0). One that
     * had to wait for Spotify goes before the paid ones there that came in later; one "added anyway" counts from now.
     */
    fun add(request: Request, paidPriority: Boolean): RequestQueue {
        if (!request.isPaid) return RequestQueue(items + request)
        var index = if (paidPriority) items.indexOfLast { it.isPaid } + 1 else items.size
        if (!request.rulesWaived) {
            while (index > 0 && items[index - 1].let { it.isPaid && it.createdAtEpochMs > request.createdAtEpochMs }) index--
        }
        return RequestQueue(items.toMutableList().apply { add(index, request) })
    }

    fun addFirst(request: Request): RequestQueue = RequestQueue(listOf(request) + items)

    fun remove(id: String): RequestQueue =
        if (items.none { it.id == id }) this else RequestQueue(items.filterNot { it.id == id })

    /** The request with [id] counts as "added anyway" from now on, where it is. */
    fun waiveRules(id: String): RequestQueue = RequestQueue(items.map { if (it.id == id) it.copy(rulesWaived = true) else it })

    fun move(id: String, toIndex: Int): RequestQueue {
        val item = items.firstOrNull { it.id == id } ?: return this
        val rest = items.filterNot { it.id == id }
        return RequestQueue(rest.toMutableList().apply { add(toIndex.coerceIn(0, rest.size), item) })
    }
}
