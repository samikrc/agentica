package agentica.platform

import agentica.observability.TraceLogger

import java.util.concurrent.{ExecutionException, Executors, Future, TimeUnit, TimeoutException}
import scala.concurrent.duration.*
import scala.util.control.NonFatal

/**
 *  One local housekeeping task executed during backend startup.
 */
trait StartupTask
{
    /**
     *  Stable task name used in logs.
     *  @return  Human-readable task identifier.
     */
    def name: String

    /**
     *  Runs the task.
     *  @return  Counts describing what the task processed.
     */
    def run(): StartupTaskResult
}

/**
 *  Counts returned by one [[StartupTask]].
 *  @param processed  Items examined by the task.
 *  @param deleted    Items removed by the task.
 *  @param skipped    Items intentionally left alone.
 *  @param failed     Items that could not be processed.
 */
case class StartupTaskResult(
    processed: Int = 0,
    deleted: Int = 0,
    skipped: Int = 0,
    failed: Int = 0
)

/**
 *  Result of one task after timeout and failure handling.
 *  @param name       Task name.
 *  @param result     Task counts when it completed.
 *  @param failure    Failure summary when it failed.
 *  @param timedOut   Whether the task exceeded its timeout.
 *  @param durationMs Wall-clock duration in milliseconds.
 */
case class StartupTaskOutcome(
    name: String,
    result: Option[StartupTaskResult],
    failure: Option[String],
    timedOut: Boolean,
    durationMs: Long
)

/**
 *  Result of one startup-maintenance pass.
 *  @param outcomes  Per-task outcomes in execution order.
 */
case class StartupMaintenanceReport(outcomes: Seq[StartupTaskOutcome])

/**
 *  Runs ordered local maintenance tasks at startup.
 *  Each task is isolated: a failure or timeout is logged and does not prevent
 *  later tasks or backend startup.
 *  @param tasks          Tasks in execution order.
 *  @param perTaskTimeout Maximum time allowed for one task.
 */
class StartupMaintenance(
    tasks: Seq[StartupTask],
    perTaskTimeout: FiniteDuration = 5.seconds
)
{
    /**
     *  Executes all tasks in order and returns their outcomes.
     *  @return  Per-task outcomes in execution order.
     */
    def run(): StartupMaintenanceReport =
    {
        val started = System.nanoTime()
        TraceLogger.info("-", "startup_maintenance_start", Map("tasks" -> tasks.size.toString))
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val outcomes = scala.collection.mutable.ListBuffer.empty[StartupTaskOutcome]
        try
        {
            val iterator = tasks.iterator
            var interrupted = false
            while (iterator.hasNext && !interrupted)
            {
                val task = iterator.next()
                val taskStarted = System.nanoTime()
                var future: Option[Future[StartupTaskResult]] = None
                try
                {
                    TraceLogger.info("-", "startup_task_start", Map("task" -> task.name))
                    val submitted = executor.submit(() => task.run())
                    future = Some(submitted)
                    val result = submitted.get(perTaskTimeout.toMillis, TimeUnit.MILLISECONDS)
                    val durationMs = elapsedMs(taskStarted)
                    TraceLogger.info("-", "startup_task_complete", Map(
                        "task"      -> task.name,
                        "durationMs" -> durationMs.toString,
                        "processed" -> result.processed.toString,
                        "deleted"   -> result.deleted.toString,
                        "skipped"   -> result.skipped.toString,
                        "failed"    -> result.failed.toString
                    ))
                    outcomes += StartupTaskOutcome(task.name, Some(result), None, timedOut = false, durationMs)
                }
                catch
                {
                    case _: TimeoutException =>
                        future.foreach(_.cancel(true))
                        val durationMs = elapsedMs(taskStarted)
                        TraceLogger.warn("-", "startup_task_timeout", Map(
                            "task"       -> task.name,
                            "durationMs" -> durationMs.toString,
                            "timeoutMs"  -> perTaskTimeout.toMillis.toString
                        ))
                        outcomes += StartupTaskOutcome(
                            task.name,
                            result    = None,
                            failure   = Some(s"timeout after ${perTaskTimeout.toMillis}ms"),
                            timedOut  = true,
                            durationMs = durationMs
                        )
                    case error: ExecutionException =>
                        val cause = Option(error.getCause).getOrElse(error)
                        val durationMs = elapsedMs(taskStarted)
                        val message = failureMessage(cause)
                        TraceLogger.warn("-", "startup_task_failed", Map(
                            "task"       -> task.name,
                            "durationMs" -> durationMs.toString,
                            "error"      -> message
                        ))
                        outcomes += StartupTaskOutcome(
                            task.name,
                            result    = None,
                            failure   = Some(message),
                            timedOut  = false,
                            durationMs = durationMs
                        )
                    case _: InterruptedException =>
                        Thread.currentThread().interrupt()
                        interrupted = true
                        val durationMs = elapsedMs(taskStarted)
                        TraceLogger.warn("-", "startup_task_interrupted", Map(
                            "task"       -> task.name,
                            "durationMs" -> durationMs.toString
                        ))
                        outcomes += StartupTaskOutcome(
                            task.name,
                            result    = None,
                            failure   = Some("interrupted"),
                            timedOut  = false,
                            durationMs = durationMs
                        )
                    case NonFatal(error) =>
                        val durationMs = elapsedMs(taskStarted)
                        val message = failureMessage(error)
                        TraceLogger.warn("-", "startup_task_failed", Map(
                            "task"       -> task.name,
                            "durationMs" -> durationMs.toString,
                            "error"      -> message
                        ))
                        outcomes += StartupTaskOutcome(
                            task.name,
                            result    = None,
                            failure   = Some(message),
                            timedOut  = false,
                            durationMs = durationMs
                        )
                }
            }
        }
        finally
        {
            executor.shutdownNow()
            TraceLogger.info("-", "startup_maintenance_complete", Map(
                "tasks"       -> tasks.size.toString,
                "durationMs"  -> elapsedMs(started).toString,
                "failures"    -> outcomes.count(outcome => outcome.failure.nonEmpty || outcome.timedOut).toString
            ))
        }
        StartupMaintenanceReport(outcomes.toList)
    }

    /**
     *  Returns elapsed milliseconds since a `System.nanoTime` sample.
     *  @param started  Start sample.
     *  @return         Elapsed milliseconds.
     */
    private def elapsedMs(started: Long): Long =
        (System.nanoTime() - started) / 1000000L

    /**
     *  Builds a compact failure message.
     *  @param error  Failure cause.
     *  @return       Exception type and message.
     */
    private def failureMessage(error: Throwable): String =
    {
        val message = Option(error.getMessage).filter(_.nonEmpty).getOrElse("no message")
        s"${error.getClass.getSimpleName}: $message"
    }
}
