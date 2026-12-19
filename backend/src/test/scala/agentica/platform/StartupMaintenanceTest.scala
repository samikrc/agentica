package agentica.platform

import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*

/** Unit tests for ordered, failure-isolated startup maintenance. */
class StartupMaintenanceTest extends AnyFunSuite
{
    test("tasks run in registration order") {
        val events = ListBuffer.empty[String]
        val report = new StartupMaintenance(Seq(
            task("first", events),
            task("second", events),
            task("third", events)
        )).run()

        assert(events.toList == List("first", "second", "third"))
        assert(report.outcomes.map(_.name) == Seq("first", "second", "third"))
        assert(report.outcomes.forall(_.failure.isEmpty))
    }

    test("a failing task does not prevent later tasks") {
        val events = ListBuffer.empty[String]
        val report = new StartupMaintenance(Seq(
            task("fails", events, () => throw new IllegalStateException("boom")),
            task("continues", events)
        )).run()

        assert(events.toList == List("fails", "continues"))
        assert(report.outcomes.head.failure.exists(_.contains("boom")))
        assert(report.outcomes(1).result.nonEmpty)
    }

    test("a timed-out task does not prevent later tasks") {
        val events = ListBuffer.empty[String]
        val report = new StartupMaintenance(
            Seq(
                task("slow", events, () => {
                    Thread.sleep(300)
                    StartupTaskResult(processed = 1)
                }),
                task("after", events)
            ),
            perTaskTimeout = 20.millis
        ).run()

        assert(events.toList == List("slow", "after"))
        assert(report.outcomes.head.timedOut)
        assert(report.outcomes(1).result.nonEmpty)
    }

    test("no tasks is a no-op") {
        val report = new StartupMaintenance(Nil).run()
        assert(report.outcomes.isEmpty)
    }

    test("task counts are preserved in the report") {
        val events = ListBuffer.empty[String]
        val report = new StartupMaintenance(Seq(
            task("counts", events, () => StartupTaskResult(processed = 4, deleted = 2, skipped = 1, failed = 1))
        )).run()

        assert(report.outcomes.head.result.contains(StartupTaskResult(4, 2, 1, 1)))
    }

    /**
     *  Builds a recording task.
     *  @param name    Task name.
     *  @param events  Event log.
     *  @param action  Task body.
     *  @return        Recording task.
     */
    private def task(
        name: String,
        events: ListBuffer[String],
        action: () => StartupTaskResult = () => StartupTaskResult()
    ): StartupTask =
    {
        val taskName = name
        new StartupTask
        {
            override def name: String = taskName

            override def run(): StartupTaskResult =
            {
                events += taskName
                action()
            }
        }
    }
}
