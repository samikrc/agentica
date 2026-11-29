package agentica.server

import agentica.observability.TraceLogger
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 *  Bounded SSE event queue with reserved capacity for lifecycle/control frames.
 *  Prevents high-volume token and progress streams from crowding out terminal
 *  events (`final`, `error`, `cancelled`, `done`), while remaining strictly non-blocking
 *  to prevent thread starvation or deadlocks when a client disconnects or stalls.
 *
 *  @param capacity       Total maximum buffered frames.
 *  @param reservedSlots  Slots reserved exclusively for control/lifecycle events.
 *  @param traceId        Trace identifier for structured diagnostic logging.
 *  @param runId          Run identifier for structured diagnostic logging.
 */
class SSEEventQueue(
    val capacity:      Int = 1024,
    val reservedSlots: Int = 64,
    traceId:           String = "-",
    runId:             String = "-"
)
{
    require(reservedSlots > 0 && reservedSlots < capacity,
        s"reservedSlots ($reservedSlots) must be positive and less than capacity ($capacity)")

    private val queue     = new LinkedBlockingQueue[String](capacity)
    private val dropCount = new AtomicLong(0)

    /**
     *  Enqueues an advisory high-volume frame (`token`, `tool_progress`).
     *  Drops the frame if available capacity is within the reserved control budget.
     *  @param frame Formatted SSE event string.
     *  @return `true` if buffered, `false` if dropped due to reserved capacity exhaustion.
     */
    def offerData(frame: String): Boolean =
    {
        if (queue.remainingCapacity() > reservedSlots && queue.offer(frame)) true
        else
        {
            val drops = dropCount.incrementAndGet()
            if (drops == 1 || drops % 1000 == 0)
            {
                TraceLogger.warn(traceId, "sse_queue_drop",
                    Map("runId" -> runId, "droppedTotal" -> drops.toString))
            }
            false
        }
    }

    /**
     *  Enqueues a critical lifecycle/control frame (`iteration`, `tool_start`,
     *  `tool_result`, `permission_required`, `final`, `cancelled`, `error`, `done`).
     *  Guaranteed immediate space exists via the reserved margin. If the queue is
     *  somehow exhausted, evicts the oldest buffered entry to ensure terminal state
     *  is never lost, and never blocks the worker thread.
     *  @param frame Formatted SSE event string.
     *  @return `true` if buffered, `false` only if evict-and-retry failed.
     */
    def offerControl(frame: String): Boolean =
    {
        if (queue.offer(frame)) true
        else
        {
            queue.poll()
            if (queue.offer(frame)) true
            else
            {
                TraceLogger.warn(traceId, "sse_control_drop", Map("runId" -> runId))
                false
            }
        }
    }

    /**
     *  Blocks until an event is available, or throws [[InterruptedException]].
     *  @return Dequeued SSE frame string.
     *  @throws InterruptedException if interrupted while waiting.
     */
    @throws[InterruptedException]
    def take(): String = queue.take()

    /**
     *  Returns the number of elements currently in the queue.
     *  @return Current queue size.
     */
    def size(): Int = queue.size()

    /**
     *  Returns the remaining capacity before the queue reaches its hard capacity limit.
     *  @return Remaining capacity count.
     */
    def remainingCapacity(): Int = queue.remainingCapacity()

    /**
     *  Returns the total number of data frames dropped due to backpressure.
     *  @return Cumulative drop count.
     */
    def droppedCount(): Long = dropCount.get()
}
