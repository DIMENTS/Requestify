package nl.diments.requestify.core.queue

import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RequestQueueTest {
    private fun req(id: String, paid: Boolean = false, at: Long = 0) = Request(
        id = id,
        track = Track(id, "spotify:track:$id", "Song $id", listOf("Artist"), 200_000, false, null),
        requester = Requester("Viewer"),
        source = RequestSource.MANUAL,
        payment = if (paid) Payment.Bits(100) else null,
        createdAtEpochMs = at,
    )

    private fun RequestQueue.ids() = items.map { it.id }

    @Test fun freeRequestsAppendInOrder() =
        assertEquals(listOf("f1", "f2"), RequestQueue().add(req("f1"), true).add(req("f2"), true).ids())

    @Test fun paidGoesAfterLastPaidBeforeFree() = assertEquals(
        listOf("p1", "p2", "f1"),
        RequestQueue().add(req("f1"), true).add(req("p1", paid = true), true).add(req("p2", paid = true), true).ids(),
    )

    @Test fun paidPriorityOffAppends() = assertEquals(
        listOf("f1", "p1"),
        RequestQueue().add(req("f1"), false).add(req("p1", paid = true), false).ids(),
    )

    @Test fun manualMoveIsRespected() {
        val q = RequestQueue(listOf(req("p1", paid = true), req("f1"))).move("f1", 0)
        assertEquals(listOf("f1", "p1", "p2"), q.add(req("p2", paid = true), true).ids())
    }

    @Test fun aPaidRequestThatHadToWaitGoesBeforeThePaidOnesThatCameLater() {
        val waited = req("p1", paid = true, at = 1)
        val later = listOf(req("p0", paid = true, at = 0), req("p2", paid = true, at = 2), req("p3", paid = true, at = 3))
        assertEquals(listOf("p0", "p1", "p2", "p3", "f0"), RequestQueue(later + req("f0", at = 0)).add(waited, true).ids())
        assertEquals(listOf("f9", "p1", "p2"), RequestQueue(listOf(req("f9", at = 9), later[1])).add(waited, true).ids(), "never past a free one")
        assertEquals(listOf("f0", "p1", "p2"), RequestQueue(listOf(req("f0"), later[1])).add(waited, false).ids(), "also without paid priority")
        assertEquals(listOf("p2", "p1"), RequestQueue(listOf(later[1])).add(waited.copy(rulesWaived = true), true).ids(), "added anyway: from now")
    }

    @Test fun waivingTheRulesKeepsThePlace() {
        val q = RequestQueue(listOf(req("a"), req("b"), req("c")))
        assertEquals(RequestQueue(listOf(req("a"), req("b").copy(rulesWaived = true), req("c"))), q.waiveRules("b"))
    }

    @Test fun moveClampsIndex() = assertEquals(
        listOf("b", "a"),
        RequestQueue(listOf(req("a"), req("b"))).move("a", 99).ids(),
    )

    @Test fun removeUnknownIdIsNoOp() {
        val q = RequestQueue(listOf(req("a")))
        assertEquals(q, q.remove("x"))
    }

    @Test fun addFirstPutsAtHead() =
        assertEquals("x", RequestQueue(listOf(req("a"))).addFirst(req("x")).head?.id)

    private fun queueOf(vararg ids: String) = RequestQueue(ids.map { req(it, paid = it.startsWith("p")) })

    @Test fun aRequestGoesBackWhereItWas() {
        val q = queueOf("a", "b", "c")
        for (id in listOf("a", "b", "c")) {
            val place = assertNotNull(q.placeOf(id))
            assertEquals(q, q.remove(id).putBack(req(id), place, true))
        }
        assertNull(q.placeOf("x"))
    }

    @Test fun aRequestGoesBackBetweenItsNeighboursThatAreLeft() {
        val place = assertNotNull(queueOf("a", "b", "x", "c", "d").placeOf("x"))
        fun back(vararg now: String) = queueOf(*now).putBack(req("x"), place, true).ids()
        assertEquals(listOf("a", "x", "d"), back("a", "d"), "the ones next to it are gone")
        assertEquals(listOf("x", "c", "d"), back("c", "d"), "everything before it played")
        assertEquals(listOf("b", "x", "n"), back("b", "n"), "everything behind it is gone: not behind what came later")
        assertEquals(listOf("x"), back(), "nothing is left")
        assertEquals(listOf("x", "n"), back("n"), "nothing it knew is left")
        assertEquals(listOf("d", "c", "b", "x", "a"), back("d", "c", "b", "a"), "moved about meanwhile: behind the one that was right before it")
    }

    @Test fun paidRequestsThatCameMeanwhileStayAheadOfAFreeOne() {
        val place = QueuePlace(before = listOf("p1"), after = listOf("b"))
        fun back(id: String, paidPriority: Boolean) =
            queueOf("p1", "p2", "p3", "b").putBack(req(id, paid = id.startsWith("p")), place, paidPriority).ids()
        assertEquals(listOf("p1", "p2", "p3", "x", "b"), back("x", true))
        assertEquals(listOf("p1", "x", "p2", "p3", "b"), back("x", false))
        assertEquals(listOf("p1", "px", "p2", "p3", "b"), back("px", true), "it was there first")
    }

    @Test fun totalDuration() =
        assertEquals(400_000, RequestQueue(listOf(req("a"), req("b"))).totalDurationMs)
}
