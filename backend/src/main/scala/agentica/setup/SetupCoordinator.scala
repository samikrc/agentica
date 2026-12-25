package agentica.setup

import agentica.agent.AgentEvent
import upickle.default.*
import java.util.UUID
import java.util.concurrent.{CompletableFuture, ExecutionException, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.concurrent.TrieMap

/**
 *  Generic progress update for a setup flow.
 *  @param requestId       Setup request identifier.
 *  @param kind            Setup flow identifier, e.g. `audio-transcription`.
 *  @param itemId          Download item identifier.
 *  @param label           Human-readable item label.
 *  @param downloadedBytes Bytes downloaded so far.
 *  @param totalBytes      Expected item size.
 *  @param status          Current status (`downloading`, `verifying`, `extracting`, `done`, `failed`).
 *  @param message         Optional status message.
 */
case class SetupProgress(
    requestId:       String,
    kind:            String,
    itemId:          String,
    label:           String,
    downloadedBytes: Long,
    totalBytes:      Long,
    status:          String,
    message:         String = ""
) derives ReadWriter

/**
 *  Generic user decision for a setup prompt.
 */
enum SetupDecision
{
    case Approve
    case Manual
    case Cancel
}

object SetupDecision
{
    /**
     *  Parses a wire decision value.
     *  @param value  Wire value (`download`/`approve`, `manual`, or `cancel`).
     *  @return       Matching decision, if recognized.
     */
    def fromWire(value: String): Option[SetupDecision] =
        Option(value).map(_.trim.toLowerCase) match
        {
            case Some("download") | Some("approve") | Some("continue") => Some(SetupDecision.Approve)
            case Some("manual") => Some(SetupDecision.Manual)
            case Some("cancel") => Some(SetupDecision.Cancel)
            case _              => None
        }
}

/**
 *  Coordinates one-shot generic setup approval decisions for a single agent run.
 *  @param runId       Run identifier owning setup requests.
 *  @param timeout     Approval timeout duration.
 *  @param timeoutUnit Approval timeout unit.
 */
final class SetupCoordinator private[setup] (
    val runId: String,
    timeout:   Long,
    timeoutUnit: TimeUnit
)
{
    /**
     *  Creates a coordinator with the default five-minute approval timeout.
     *  @param runId  Identifier of the run that owns setup requests.
     */
    def this(runId: String) = this(runId, 300L, TimeUnit.SECONDS)

    private val closed = new AtomicBoolean(false)

    /**
     *  Emits a generic setup request and waits for the user's decision.
     *  @param kind      Setup flow identifier.
     *  @param tool      Tool requesting setup.
     *  @param planJson  Serialized setup plan payload.
     *  @param onEvent   Event sink used to emit the setup request.
     *  @return          Request identifier and user decision, or `("", Cancel)` on timeout/closure.
     */
    def request(
        kind:     String,
        tool:     String,
        planJson: String,
        onEvent:  AgentEvent => Unit
    ): (String, SetupDecision) =
    {
        if (closed.get()) return ("", SetupDecision.Cancel)
        val requestId = UUID.randomUUID().toString
        val future = CompletableFuture[SetupDecision]()
        SetupCoordinator.register(runId, requestId, future)
        try
        {
            if (closed.get())
            {
                future.complete(SetupDecision.Cancel)
                return (requestId, SetupDecision.Cancel)
            }
            onEvent(AgentEvent.SetupRequired(requestId, kind, tool, planJson))
            (requestId, future.get(timeout, timeoutUnit))
        }
        catch
        {
            case _: TimeoutException | _: ExecutionException => (requestId, SetupDecision.Cancel)
            case _: InterruptedException =>
                Thread.currentThread().interrupt()
                (requestId, SetupDecision.Cancel)
        }
        finally SetupCoordinator.unregister(runId, requestId, future)
    }

    /**
     *  Resolves one setup request owned by this run.
     *  @param requestId  Setup request identifier.
     *  @param decision   User decision.
     *  @return           Resolution status.
     */
    def resolve(requestId: String, decision: SetupDecision): SetupCoordinator.ResolveResult =
        SetupCoordinator.resolve(runId, requestId, decision)

    /** Marks this coordinator closed and cancels every outstanding setup request. */
    def close(): Unit =
        if (closed.compareAndSet(false, true)) SetupCoordinator.close(runId)
}

object SetupCoordinator
{
    /** Resolution result for one setup approval request. */
    enum ResolveResult
    {
        case Completed, Unknown, AlreadyCompleted
    }

    private val pending = TrieMap.empty[(String, String), CompletableFuture[SetupDecision]]

    /**
     *  Registers a pending setup request.
     *  @param runId      Run identifier.
     *  @param requestId  Request identifier.
     *  @param future     Future completed by the UI decision.
     */
    private def register(runId: String, requestId: String, future: CompletableFuture[SetupDecision]): Unit =
        pending.put((runId, requestId), future)

    /**
     *  Removes a completed setup request.
     *  @param runId      Run identifier.
     *  @param requestId  Request identifier.
     *  @param future     Registered future.
     */
    private def unregister(runId: String, requestId: String, future: CompletableFuture[SetupDecision]): Unit =
        pending.remove((runId, requestId), future)

    /**
     *  Resolves a pending setup request with the user's decision.
     *  @param runId      Run identifier.
     *  @param requestId  Request identifier.
     *  @param decision   User decision.
     *  @return           Resolution status.
     */
    def resolve(runId: String, requestId: String, decision: SetupDecision): ResolveResult =
        pending.get((runId, requestId)) match
        {
            case None => ResolveResult.Unknown
            case Some(future) if future.complete(decision) => ResolveResult.Completed
            case Some(_) => ResolveResult.AlreadyCompleted
        }

    /**
     *  Closes all pending setup requests for a run.
     *  @param runId  Run identifier.
     */
    private[setup] def close(runId: String): Unit =
        pending.foreach { case (key @ (`runId`, _), future) =>
            future.complete(SetupDecision.Cancel)
            pending.remove(key, future)
        case _ => () }
}
