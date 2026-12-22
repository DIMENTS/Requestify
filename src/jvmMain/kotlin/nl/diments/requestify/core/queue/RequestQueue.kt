package nl.diments.requestify.core.queue

import kotlinx.serialization.Serializable
import nl.diments.requestify.core.model.Request

/** A place in the queue: behind the requests [before] and ahead of the requests [after] (their ids, in queue order). */
data class QueuePlace(val before: List<String>, val after: List<String>)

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

    /** Where the request with [id] is; null when it is not in the queue. */
    fun placeOf(id: String): QueuePlace? {
        val ids = items.map { it.id }
        val index = ids.indexOf(id)
        return if (index < 0) null else QueuePlace(before = ids.take(index), after = ids.drop(index + 1))
    }

    /**
     * Puts [request] back in [place], also when the queue changed meanwhile: right behind the nearest request it was behind,
     * or at the front when those are all gone. With [paidPriority] the paid requests that came in there meanwhile stay
     * ahead of a free one.
     */
    fun putBack(request: Request, place: QueuePlace, paidPriority: Boolean): RequestQueue {
        val ids = items.map { it.id }
        var index = (place.before.lastOrNull { it in ids }?.let(ids::indexOf) ?: -1) + 1
        val end = place.after.firstOrNull { it in ids }?.let(ids::indexOf) ?: ids.size
        if (paidPriority && !request.isPaid) while (index < end && items[index].isPaid) index++
        return RequestQueue(items.toMutableList().apply { add(index, request) })
    }

    /** The request with [id] counts as "added anyway" from now on, where it is. */
    fun waiveRules(id: String): RequestQueue = RequestQueue(items.map { if (it.hasId(id)) it.copy(rulesWaived = true) else it })

    fun move(id: String, toIndex: Int): RequestQueue {
        val item = items.firstOrNull { it.id == id } ?: return this
        val rest = items.filterNot { it.id == id }
        return RequestQueue(rest.toMutableList().apply { add(toIndex.coerceIn(0, rest.size), item) })
    }
}
