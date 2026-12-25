package agentica.setup

import agentica.agent.AgentEvent
import org.scalatest.funsuite.AnyFunSuite
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

class SetupCoordinatorTest extends AnyFunSuite
{
    test("setup decision completes and duplicate resolution is rejected") {
        val coordinator = new SetupCoordinator("setup-one-shot")
        var first = SetupCoordinator.ResolveResult.Unknown
        var second = SetupCoordinator.ResolveResult.Unknown
        val (requestId, decision) = coordinator.request("audio-transcription", "docs_transcribe_audio", "{}", {
            case AgentEvent.SetupRequired(id, _, _, _) =>
                first = coordinator.resolve(id, SetupDecision.Approve)
                second = coordinator.resolve(id, SetupDecision.Cancel)
            case _ => ()
        })
        assert(requestId.nonEmpty)
        assert(decision == SetupDecision.Approve)
        assert(first == SetupCoordinator.ResolveResult.Completed)
        assert(second == SetupCoordinator.ResolveResult.AlreadyCompleted)
        assert(coordinator.resolve(requestId, SetupDecision.Cancel) == SetupCoordinator.ResolveResult.Unknown)
    }

    test("setup timeout safely cancels") {
        val coordinator = new SetupCoordinator("setup-timeout", 1L, TimeUnit.MILLISECONDS)
        val (_, decision) = coordinator.request("audio-transcription", "docs_transcribe_audio", "{}", _ => ())
        assert(decision == SetupDecision.Cancel)
    }

    test("closing setup coordinator cancels pending request") {
        val coordinator = new SetupCoordinator("setup-close")
        val emitted = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try
        {
            val future = executor.submit(() => coordinator.request("audio-transcription", "docs_transcribe_audio", "{}", _ => emitted.countDown()))
            assert(emitted.await(5, TimeUnit.SECONDS))
            coordinator.close()
            val (_, decision) = future.get(5, TimeUnit.SECONDS)
            assert(decision == SetupDecision.Cancel)
        }
        finally executor.shutdownNow()
    }

    test("wire decisions parse expected values") {
        assert(SetupDecision.fromWire("download").contains(SetupDecision.Approve))
        assert(SetupDecision.fromWire("approve").contains(SetupDecision.Approve))
        assert(SetupDecision.fromWire("manual").contains(SetupDecision.Manual))
        assert(SetupDecision.fromWire("cancel").contains(SetupDecision.Cancel))
        assert(SetupDecision.fromWire("other").isEmpty)
    }
}
