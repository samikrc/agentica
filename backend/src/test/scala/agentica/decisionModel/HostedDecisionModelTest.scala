package agentica.decisionModel

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import org.scalatest.funsuite.AnyFunSuite

/**
 *  Contract tests for [[HostedDecisionModel]] against the Valar Decisions API shape:
 *  request payload per decision kind, auth header, per-kind response mapping and
 *  error surfacing, exercised against a local stub server.
 */
class HostedDecisionModelTest extends AnyFunSuite
{

    /** A stub server bound to an ephemeral port. */
    private case class Stub(server: HttpServer, baseURL: String, received: () => (String, String))

    /**
     *  Starts a stub that answers every request with a fixed status and body, recording
     *  the last authorization header and request body.
     *  @param status HTTP status to return.
     *  @param body   Response body to return.
     *  @return Stub handle with base URL and a getter for the recorded request.
     */
    private def startStub(status: Int, body: String): Stub =
    {
        var lastAuth = ""
        var lastBody = ""
        val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/decisions", exchange =>
        {
            lastAuth = Option(exchange.getRequestHeaders.getFirst("Authorization")).getOrElse("")
            lastBody = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
            val bytes = body.getBytes(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(status, bytes.length)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        })
        server.start()
        Stub(server, s"http://127.0.0.1:${server.getAddress.getPort}", () => (lastAuth, lastBody))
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

    /** A choice request over the same triple. */
    private val choiceRequest = DecisionRequest(
        kind     = DecisionKind.Choice,
        state    = "state",
        question = "Which team?",
        options  = List(DecisionOption("billing", "Payments"), DecisionOption("support", "Technical"))
    )

    /** A noul request over the same triple. */
    private val noulRequest = DecisionRequest(
        kind     = DecisionKind.NoUl,
        state    = "state",
        question = "Is the customer asking for a refund?",
        options  = List(DecisionOption("false", "No"), DecisionOption("true", "Yes"))
    )

    test("score payload carries an ordered criteria array, model and completion window")
    {
        val stub  = startStub(200, """{"answers": {"decision": {"type": "score", "probabilities": {"0": 0.1, "1": 0.2, "2": 0.7}}}}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "test-key")
        try
        {
            model.decide(scoreRequest)
            val (auth, body) = stub.received()
            assert(auth == "Bearer test-key", s"unexpected auth header: $auth")
            val json    = ujson.read(body)
            val question = json("questions")("decision")
            assert(json("model").str == "elephant-1")
            assert(json("state").str.contains("Candidate answer: c"))
            assert(question("type").str == "score")
            assert(question("instructions").str == "Which verdict applies?")
            assert(question("criteria").arr.map(_.str).toList == List("Wrong: contradicted.", "Partial: incomplete.", "Correct: complete."))
            assert(json("metadata")("completion_window").str == "standard")
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("choice payload carries criteria as an id-to-description map")
    {
        val stub  = startStub(200, """{"answers": {"decision": {"type": "choice", "choice": "billing", "probabilities": {"billing": 0.9, "support": 0.1}}}}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "k")
        try
        {
            model.decide(choiceRequest)
            val criteria = ujson.read(stub.received()._2)("questions")("decision")("criteria")
            assert(criteria("billing").str == "Payments")
            assert(criteria("support").str == "Technical")
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("noul payload omits criteria")
    {
        val stub  = startStub(200, """{"answers": {"decision": {"type": "noul", "noul": 0.9}}}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "k")
        try
        {
            model.decide(noulRequest)
            val question = ujson.read(stub.received()._2)("questions")("decision")
            assert(question("type").str == "noul")
            assert(!question.obj.contains("criteria"))
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("choice probabilities are keyed by option id")
    {
        val stub  = startStub(200, """{"model": "elephant-1", "answers": {"decision": {"type": "choice", "choice": "support", "confidence": 0.8, "probabilities": {"billing": 0.2, "support": 0.8}}}}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "k")
        try
        {
            val result = model.decide(choiceRequest)
            assert(result.winner == "support")
            assert(math.abs(result.probabilities("support") - 0.8) < 1e-9)
            assert(result.expectedLevel.isEmpty)
            assert(!result.truncated)
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("a bare choice label becomes a one-hot distribution")
    {
        val stub  = startStub(200, """{"answers": {"decision": {"type": "choice", "choice": "billing"}}}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "k")
        try
        {
            val result = model.decide(choiceRequest)
            assert(result.winner == "billing")
            assert(result.probabilities("billing") == 1.0)
            assert(result.probabilities("support") == 0.0)
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("noul is the probability of true and false receives the complement")
    {
        val stub  = startStub(200, """{"answers": {"decision": {"type": "noul", "noul": 0.9}}}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "k")
        try
        {
            val result = model.decide(noulRequest)
            assert(result.winner == "true")
            assert(math.abs(result.probabilities("true") - 0.9) < 1e-9)
            assert(math.abs(result.probabilities("false") - 0.1) < 1e-9)
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("score probabilities keyed by level index map back to option ids")
    {
        val stub  = startStub(200, """{"answers": {"decision": {"type": "score", "score": 1.2, "confidence": 0.23, "probabilities": {"0": 0.1, "1": 0.5, "2": 0.4}}}}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "k")
        try
        {
            val result = model.decide(scoreRequest)
            assert(result.winner == "partial")
            assert(math.abs(result.probabilities("partial") - 0.5) < 1e-9)
            assert(math.abs(result.expectedLevel.getOrElse(-1.0) - 1.2) < 1e-9)
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("non-2xx responses surface the status and a body excerpt")
    {
        val stub  = startStub(401, """{"error": {"message": "invalid key"}}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "k")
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

    test("typed entry points reject mismatched kinds without calling the network")
    {
        val model = new HostedDecisionModel("http://127.0.0.1:1", "elephant-1", "k")
        try
        {
            intercept[IllegalArgumentException](model.decideChoice(noulRequest))
            intercept[IllegalArgumentException](model.decideNoUl(scoreRequest))
            intercept[IllegalArgumentException](model.decideScore(choiceRequest))
        }
        finally model.close()
    }

    test("decide dispatches each kind through its own entry point")
    {
        val stub  = startStub(200, """{"answers": {"decision": {"type": "noul", "noul": 0.7}}}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "k")
        try
        {
            val result = model.decide(noulRequest)
            assert(result.winner == "true")
            assert(math.abs(result.probabilities("true") - 0.7) < 1e-9)
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }

    test("a response without answers fails loudly instead of guessing")
    {
        val stub  = startStub(200, """{"unexpected": true}""")
        val model = new HostedDecisionModel(stub.baseURL, "elephant-1", "k")
        try
        {
            val ex = intercept[IllegalStateException](model.decide(scoreRequest))
            assert(ex.getMessage.contains("no answers"))
        }
        finally
        {
            model.close()
            stub.server.stop(0)
        }
    }
}
