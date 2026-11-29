package agentica.observability

import org.scalatest.funsuite.AnyFunSuite

/** Tests for [[TraceLogger.throwableSummary]] cause-chain and frame formatting. */
class TraceLoggerTest extends AnyFunSuite
{
    test("throwableSummary includes every element of the cause chain") {
        val root   = new IllegalStateException("root cause")
        val middle = new RuntimeException("middle layer", root)
        val outer  = new ExceptionInInitializerError(middle)

        val summary = TraceLogger.throwableSummary(outer)

        assert(summary.contains("ExceptionInInitializerError"))
        assert(summary.contains("middle layer"))
        assert(summary.contains("IllegalStateException"))
        assert(summary.contains("root cause"))
    }

    test("throwableSummary includes leading stack frames of the outermost throwable") {
        val t = new RuntimeException("boom")
        val summary = TraceLogger.throwableSummary(t)

        assert(summary.contains("TraceLoggerTest"))
        assert(summary.contains(" |"))
    }

    test("throwableSummary handles a null message and respects the frame cap") {
        val t = new RuntimeException()
        val summary = TraceLogger.throwableSummary(t, maxFrames = 2)

        assert(summary.contains("RuntimeException"))
        assert((summary.split("<-").length - 1) <= 3) // one chain element + at most two frames
    }
}
