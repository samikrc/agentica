package agentica.decisionModel

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import org.scalatest.funsuite.AnyFunSuite

/**
 *  Contract tests for [[HostedDecisionModel]]: request payload shape, auth header,
 *  response-shape tolerance and error surfacing, exercised against a local stub server.
 */
class HostedDecisionModelTest extends AnyFunSuite
{

    /** A stub server bound to an ephemeral port. */
    private case class Stub(server: HttpServer, endpoint: String, received: () => (String, String))

    /**
     *  Starts a stub that answers every request with a fixed status and body, recording
     *  the last authorization header and request body.
     *  @param status HTTP status to return.
     *  @param body   Response body to return.
     *  @return Stub handle with endpoint URL and a getter for the recorded request.
     */
    private def startStub(status: Int, body: String): Stub =
    {
        var lastAuth = ""
        var lastBody = ""
        val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/decision", exchange =>
        {
            lastAuth = Option(exchange.getRequestHeaders.getFirst("Authorization")).getOrElse("")
            lastBody = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
            val bytes = body.getBytes(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(status, bytes.length)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        })
        server.start()
        Stub(server, s"http://127.0.0.1:${server.getAddress.getPort}/decision", () => (lastAuth, lastBody))
    }

    /** A score-3 request over a fixed triple. */
    private val scoreRequest = DecisionRequest(
        kind     = DecisionKind.Score,
        state    = "Question: q?\nReference answer: r\nCandidate answer: c",
        question = "Which verdict applies?",
        options  = List(
            DecisionOption("wrong", "Wrong: contradicted."),
            DecisionOption("partial", "Partial: incomplete."),
            DecisionOption("correct", "Correct: complete.")
        )
    )

    test("payload carries model, kind, state, question and options")
    {
        val stub  = startStub(200, """{"probabilities": {"wrong": 0.1, "partial": 0.2, "correct": 0.7}}""")
        val model = new HostedDecisionModel(stub.endpoint, "test-key", "valar-decision")
        try
        {
            model.decide(scoreRequest)
            val (auth, body) = stub.received()
            assert(auth == "Bearer test-key", s"unexpected auth header: $auth")
            val json = ujson.read(body)
            assert(json("model").str == "valar-decision")
            assert(json("kind").str == "score")
            assert(json("state").str.contains("Candidate answer: c"))
            assert(json("question").str == "Which verdict applies?")
            assert(json("options").arr.map(_("id").str).toList == List("wrong", "partial", "correct"))
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("probabilities response is keyed by option id with expected level")
    {
        val stub  = startStub(200, """{"probabilities": {"wrong": 0.1, "partial": 0.2, "correct": 0.7}, "model": "server-model"}""")
        val model = new HostedDecisionModel(stub.endpoint, "k", "configured-model")
        try
        {
            val result = model.decide(scoreRequest)
            assert(result.winner == "correct")
            assert(math.abs(result.probabilities("correct") - 0.7) < 1e-9)
            assert(math.abs(result.expectedLevel.getOrElse(-1.0) - (0.2 * 1 + 0.7 * 2)) < 1e-9)
            assert(result.modelId == "server-model")
            assert(!result.truncated)
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("raw scores are softmaxed over the request option order")
    {
        val stub  = startStub(200, """{"scores": [0.0, 0.0, 5.0]}""")
        val model = new HostedDecisionModel(stub.endpoint, "k", "m")
        try
        {
            val result = model.decide(scoreRequest)
            assert(result.winner == "correct")
            assert(math.abs(result.probabilities.values.sum - 1.0) < 1e-9)
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("a bare winner label becomes a one-hot distribution")
    {
        val stub  = startStub(200, """{"winner": "partial"}""")
        val model = new HostedDecisionModel(stub.endpoint, "k", "m")
        try
        {
            val result = model.decide(scoreRequest)
            assert(result.winner == "partial")
            assert(result.probabilities("partial") == 1.0)
            assert(result.probabilities("correct") == 0.0)
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("truncated flag is propagated when present")
    {
        val stub  = startStub(200, """{"probabilities": {"wrong": 0.1, "partial": 0.2, "correct": 0.7}, "truncated": true}""")
        val model = new HostedDecisionModel(stub.endpoint, "k", "m")
        try
        {
            assert(model.decide(scoreRequest).truncated)
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("non-2xx responses surface the status and a body excerpt")
    {
        val stub  = startStub(401, """{"error": "invalid key"}""")
        val model = new HostedDecisionModel(stub.endpoint, "k", "m")
        try
        {
            val ex = intercept[IllegalStateException](model.decide(scoreRequest))
            assert(ex.getMessage.contains("401"))
            assert(ex.getMessage.contains("invalid key"))
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("an unrecognised response shape fails loudly instead of guessing")
    {
        val stub  = startStub(200, """{"unexpected": true}""")
        val model = new HostedDecisionModel(stub.endpoint, "k", "m")
        try
        {
            val ex = intercept[IllegalStateException](model.decide(scoreRequest))
            assert(ex.getMessage.contains("unrecognised"))
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }
}
