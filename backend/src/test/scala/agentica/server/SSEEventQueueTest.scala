package agentica.server

import org.scalatest.funsuite.AnyFunSuite

/** Tests for [[SSEEventQueue]] reserved capacity, drop tracking, and control frame delivery. */
class SSEEventQueueTest extends AnyFunSuite
{
    test("offerData buffers frames when capacity is available") {
        val q = new SSEEventQueue(capacity = 10, reservedSlots = 2)
        assert(q.offerData("data-1"))
        assert(q.offerData("data-2"))
        assert(q.size() == 2)
        assert(q.droppedCount() == 0)
    }

    test("offerData drops frames when remaining capacity hits reservedSlots") {
        // capacity = 5, reserved = 2 -> can accept 5 - 2 = 3 data frames
        val q = new SSEEventQueue(capacity = 5, reservedSlots = 2)
        assert(q.offerData("data-1"))
        assert(q.offerData("data-2"))
        assert(q.offerData("data-3"))
        assert(q.remainingCapacity() == 2)

        // 4th data frame rejected to preserve reserved control margin
        assert(!q.offerData("data-4"))
        assert(!q.offerData("data-5"))
        assert(q.size() == 3)
        assert(q.droppedCount() == 2)
    }

    test("offerControl succeeds even when data frames are being rejected") {
        val q = new SSEEventQueue(capacity = 5, reservedSlots = 2)
        q.offerData("data-1")
        q.offerData("data-2")
        q.offerData("data-3")
        assert(!q.offerData("data-4")) // rejected

        // Control frames take the reserved slots
        assert(q.offerControl("final"))
        assert(q.offerControl("done"))
        assert(q.size() == 5)

        // Verifies order: data frames first, then control frames
        assert(q.take() == "data-1")
        assert(q.take() == "data-2")
        assert(q.take() == "data-3")
        assert(q.take() == "final")
        assert(q.take() == "done")
    }

    test("offerControl evicts oldest entry if queue is completely full") {
        val q = new SSEEventQueue(capacity = 3, reservedSlots = 1)
        q.offerData("d-1")
        q.offerData("d-2")
        // Now at 2 items, remaining capacity is 1 (the reserved slot)
        q.offerControl("ctrl-1")
        assert(q.size() == 3)
        assert(q.remainingCapacity() == 0)

        // Offering another control frame evicts the oldest entry ("d-1") to make space
        assert(q.offerControl("ctrl-2"))
        assert(q.size() == 3)
        assert(q.take() == "d-2")
        assert(q.take() == "ctrl-1")
        assert(q.take() == "ctrl-2")
    }

    test("constructor validates reservedSlots bounds against capacity") {
        assertThrows[IllegalArgumentException] {
            new SSEEventQueue(capacity = 10, reservedSlots = 0)
        }
        assertThrows[IllegalArgumentException] {
            new SSEEventQueue(capacity = 10, reservedSlots = 10)
        }
        assertThrows[IllegalArgumentException] {
            new SSEEventQueue(capacity = 10, reservedSlots = 15)
        }
    }
}
