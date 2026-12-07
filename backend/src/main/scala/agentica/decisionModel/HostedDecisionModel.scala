package agentica.decisionModel

import ujson.*
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import scala.collection.immutable.ListMap

/**
 *  Hosted decision-model client for the Valar Decisions API: same [[Decider]]
 *  contract as the embedded [[InternalDecisionModel]], but decisions are answered
 *  by the `decisions` endpoint (see
 *  https://docs.valarhq.ai/api-reference/decisions-api/create-a-decision).
 *
 *  Structure mirrors the OpenAI-compatible providers in `agentica.llm`: a `baseURL`
 *  plus a path passed to a shared transport helper, JSON encoding and decoding split
 *  into small documented functions, and stderr request/response diagnostics.
 *
 *  Each decision type has its own entry point — [[decideChoice]], [[decideNoUl]] and
 *  [[decideScore]] — because the API shapes differ per type: `choice` sends criteria
 *  as an id-to-description map, `score` as an ordered level array, `noul` omits
 *  criteria; and the answers come back with different probability encodings.
 *  [[decide]] dispatches on [[DecisionRequest.kind]].
 *
 *  ## Request shape
 *
 *  {{{
 *    POST <baseURL>/v1/decisions
 *    Authorization: Bearer <VALAR_API_KEY>
 *    Content-Type: application/json
 *
 *    {
 *      "model": "elephant-1",
 *      "state": "<rendered decision state>",
 *      "questions": {"decision": {"type": ..., "instructions": ..., "criteria": ...}},
 *      "metadata": {"completion_window": "standard"}
 *    }
 *  }}}
 *
 *  ## Response shapes
 *
 *  {{{
 *    {"model": "elephant-1",
 *     "answers": {"decision": {"type": "choice", "choice": "billing",
 *                              "probabilities": {"billing": 0.999, ...}}},
 *     "usage": {"input_tokens": 231, "output_tokens": 3}}
 *  }}}
 *
 *    - `choice`: `probabilities` keyed by option id; `choice` alone is accepted
 *      as a one-hot fallback
 *    - `noul`:   `noul` is the probability of `true`; `false` receives `1 - p`
 *    - `score`:  `probabilities` keyed by level index `"0"`, `"1"`, … mapped back
 *      to our option ids by position; `score` is the expected level
 *
 *  The API refuses oversized prompts with HTTP 413 instead of truncating, so
 *  [[DecisionResult.truncated]] is always `false` here.
 *
 *  @param baseURL               Base URL of the Valar API, e.g. `https://api.valarhq.ai`.
 *  @param modelName             Decision model id, e.g. `elephant-1`.
 *  @param apiKey                Bearer token for the Authorization header.
 *  @param requestTimeoutSeconds Per-request timeout.
 *  @param completionWindow      Completion window sent in `metadata`: `asap`, `priority` or `standard`.
 */
class HostedDecisionModel(
    baseURL:                String = HostedDecisionModel.DefaultBaseURL,
    val modelName:          String = HostedDecisionModel.DefaultModel,
    apiKey:                 String = "",
    requestTimeoutSeconds:  Int    = 60,
    completionWindow:       String = "standard"
) extends Decider
{

    /**
     *  Dispatches to the decision-type entry point matching the request kind.
     *  @param request The typed decision request.
     *  @return The decision result.
     *  @throws IllegalStateException on a non-2xx response or an unrecognised body shape.
     */
    override def decide(request: DecisionRequest): DecisionResult = request.kind match
    {
        case DecisionKind.Choice => decideChoice(request)
        case DecisionKind.NoUl   => decideNoUl(request)
        case DecisionKind.Score  => decideScore(request)
    }

    /**
     *  Answers a `choice` decision: criteria sent as an id-to-description map, the
     *  answer read from `probabilities` (or a bare `choice` label as a one-hot fallback).
     *  @param request A request whose kind is [[DecisionKind.Choice]].
     *  @return The decision result.
     *  @throws IllegalArgumentException when the request kind is not `choice`.
     *  @throws IllegalStateException on a non-2xx response or an unrecognised answer.
     */
    def decideChoice(request: DecisionRequest): DecisionResult =
    {
        require(request.kind == DecisionKind.Choice, s"decideChoice received a ${kindName(request.kind)} request")
        val start = System.currentTimeMillis()
        val json  = send(toChoiceRequestJSON(request))
        logUsage(json)
        val answer = answerOf(json)
        val probs  = answer.obj.get("probabilities").filter(_ != Null) match
        {
            case Some(p) =>
                ListMap.from(request.options.map(o => o.id -> p.obj.get(o.id).filter(_ != Null).map(_.num).getOrElse(0.0)))
            case None =>
                val chosen = answer.obj.get("choice").filter(_ != Null).map(_.str)
                    .getOrElse(throw new IllegalStateException(s"choice answer has neither probabilities nor choice: ${ujson.write(answer).take(500)}"))
                ListMap.from(request.options.map(o => o.id -> (if (o.id == chosen) 1.0 else 0.0)))
        }
        resultOf(json, probs, expectedLevel = None, start)
    }

    /**
     *  Answers a `noul` decision: no criteria are sent, and the `noul` field is read
     *  as the probability of `true` with `false` receiving the complement.
     *  @param request A request whose kind is [[DecisionKind.NoUl]].
     *  @return The decision result, with `false`/`true` option ids.
     *  @throws IllegalArgumentException when the request kind is not `noul`.
     *  @throws IllegalStateException on a non-2xx response or a missing `noul` field.
     */
    def decideNoUl(request: DecisionRequest): DecisionResult =
    {
        require(request.kind == DecisionKind.NoUl, s"decideNoUl received a ${kindName(request.kind)} request")
        val start = System.currentTimeMillis()
        val json  = send(toNoUlRequestJSON(request))
        logUsage(json)
        val answer = answerOf(json)
        val p = answer.obj.get("noul").filter(_ != Null) match
        {
            case Some(v) if v.isInstanceOf[Bool] => if (v.bool) 1.0 else 0.0
            case Some(v)                         => v.num
            case None => throw new IllegalStateException(s"noul answer missing 'noul' field: ${ujson.write(answer).take(500)}")
        }
        val probs = ListMap("false" -> (1.0 - p), "true" -> p)
        resultOf(json, probs, expectedLevel = None, start)
    }

    /**
     *  Answers a `score` decision: criteria sent as an ordered level array, the answer
     *  read from `probabilities` keyed by level index and mapped back to our option
     *  ids, with the API's `score` field as the expected level.
     *  @param request A request whose kind is [[DecisionKind.Score]].
     *  @return The decision result, with `expectedLevel` populated.
     *  @throws IllegalArgumentException when the request kind is not `score`.
     *  @throws IllegalStateException on a non-2xx response or missing level probabilities.
     */
    def decideScore(request: DecisionRequest): DecisionResult =
    {
        require(request.kind == DecisionKind.Score, s"decideScore received a ${kindName(request.kind)} request")
        val start = System.currentTimeMillis()
        val json  = send(toScoreRequestJSON(request))
        logUsage(json)
        val answer = answerOf(json)
        val probs = answer.obj.get("probabilities").filter(_ != Null) match
        {
            case Some(p) =>
                ListMap.from(request.options.zipWithIndex.map { case (o, i) =>
                    o.id -> p.obj.get(i.toString).filter(_ != Null).map(_.num).getOrElse(0.0)
                })
            case None =>
                throw new IllegalStateException(s"score answer missing 'probabilities': ${ujson.write(answer).take(500)}")
        }
        val expected = answer.obj.get("score").filter(_ != Null).map(_.num).orElse(
            Some(request.options.map(_.id).zipWithIndex.map { case (id, i) => probs.getOrElse(id, 0.0) * i }.sum))
        resultOf(json, probs, expected, start)
    }

    /**
     *  Sends a decision request body and returns the parsed response root.
     *  @param body The request body.
     *  @return Parsed JSON response.
     *  @throws IllegalStateException on a non-2xx response.
     */
    private def send(body: ujson.Obj): ujson.Value =
        ujson.read(doRequest(HostedDecisionModel.DecisionsPath, body))

    /**
     *  Extracts the `answers.decision` object from a response.
     *  @param json Parsed response root.
     *  @return The answer object.
     *  @throws IllegalStateException when `answers` or the `decision` answer is missing.
     */
    private def answerOf(json: ujson.Value): ujson.Value =
    {
        val answers = json.obj.get("answers").filter(_ != Null)
            .getOrElse(throw new IllegalStateException(s"decision response has no answers: ${ujson.write(json).take(500)}"))
            .obj
        answers.get("decision").orElse(if (answers.size == 1) answers.values.headOption else None)
            .getOrElse(throw new IllegalStateException(s"decision response has no 'decision' answer: ${ujson.write(json).take(500)}"))
    }

    /**
     *  Assembles a [[DecisionResult]] from a response and its decoded probabilities.
     *  @param json          Parsed response root.
     *  @param probs         Probabilities keyed by our option ids.
     *  @param expectedLevel Expected rubric level, for `score` decisions only.
     *  @param startMs       Request start timestamp for latency.
     *  @return The decision result.
     */
    private def resultOf(json: ujson.Value, probs: ListMap[String, Double], expectedLevel: Option[Double], startMs: Long): DecisionResult =
        DecisionResult(
            probabilities = probs,
            winner        = probs.maxBy(_._2)._1,
            expectedLevel = expectedLevel,
            // the API refuses oversized prompts (413) rather than truncating
            truncated     = false,
            modelId       = json.obj.get("model").filter(_ != Null).map(_.str).getOrElse(modelName),
            latencyMs     = System.currentTimeMillis() - startMs
        )

    /**
     *  Renders a `choice` request: criteria as an id-to-description map.
     *  @param request A `choice` request.
     *  @return The request body.
     */
    private def toChoiceRequestJSON(request: DecisionRequest): ujson.Obj =
        requestBody(request, Obj(
            "type"         -> "choice",
            "instructions" -> request.question,
            "criteria"     -> Obj.from(request.options.map(o => o.id -> Str(o.description)))
        ))

    /**
     *  Renders a `noul` request: no criteria, since the two options are implicit.
     *  @param request A `noul` request.
     *  @return The request body.
     */
    private def toNoUlRequestJSON(request: DecisionRequest): ujson.Obj =
        requestBody(request, Obj(
            "type"         -> "noul",
            "instructions" -> request.question
        ))

    /**
     *  Renders a `score` request: criteria as an ordered level array.
     *  @param request A `score` request.
     *  @return The request body.
     */
    private def toScoreRequestJSON(request: DecisionRequest): ujson.Obj =
        requestBody(request, Obj(
            "type"         -> "score",
            "instructions" -> request.question,
            "criteria"     -> Arr(request.options.map(o => Str(o.description))*)
        ))

    /**
     *  Wraps a typed question definition in the request envelope.
     *  @param request  The decision request.
     *  @param question The typed question object.
     *  @return The full request body.
     */
    private def requestBody(request: DecisionRequest, question: ujson.Obj): ujson.Obj =
        Obj(
            "model"     -> modelName,
            "state"     -> request.state,
            "questions" -> Obj("decision" -> question),
            "metadata"  -> Obj("completion_window" -> completionWindow)
        )

    /**
     *  Maps a decision kind to the API `type` name, used in diagnostics.
     *  @param kind Decision kind.
     *  @return Wire name: `choice`, `noul` or `score`.
     */
    private def kindName(kind: DecisionKind): String = kind match
    {
        case DecisionKind.Score  => "score"
        case DecisionKind.Choice => "choice"
        case DecisionKind.NoUl   => "noul"
    }

    /**
     *  Logs token usage from a decision response.
     *  @param json Parsed response root.
     */
    private def logUsage(json: ujson.Value): Unit =
    {
        val (in, out) = HostedDecisionModel.extractUsage(json)
        System.err.println(s"[${now()}] HostedDecisionModel <- usage input=$in output=$out")
    }

    /**
     *  Builds an HTTP client for each request.
     *  @return Configured [[HttpClient]].
     */
    private def buildClient(): HttpClient =
    {
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build()
    }

    /**
     *  Returns the current timestamp used in provider diagnostics.
     *  @return Current instant in ISO-8601 format.
     */
    private def now(): String =
        java.time.Instant.now().toString

    /**
     *  Sends a POST request to the given path and returns the raw response body,
     *  logging request and response to stderr.
     *  @param path URL path relative to `baseURL`, e.g. `/v1/decisions`.
     *  @param body JSON request body to send.
     *  @return Raw response body string.
     *  @throws IllegalStateException on a non-2xx response, with a body excerpt.
     */
    private def doRequest(path: String, body: ujson.Obj): String =
    {
        val req = HttpRequest.newBuilder()
            .uri(URI.create(s"$baseURL$path"))
            .header("Content-Type", "application/json")
            .header("Authorization", s"Bearer $apiKey")
            .timeout(Duration.ofSeconds(requestTimeoutSeconds))
            .POST(HttpRequest.BodyPublishers.ofString(ujson.write(body)))
            .build()

        val t0 = System.currentTimeMillis()
        System.err.println(s"[${now()}] HostedDecisionModel -> POST $baseURL$path model=$modelName timeout=${requestTimeoutSeconds}s")
        val resp    = buildClient().send(req, HttpResponse.BodyHandlers.ofString())
        val elapsed = System.currentTimeMillis() - t0
        val bodyStr = resp.body()
        System.err.println(s"[${now()}] HostedDecisionModel <- status=${resp.statusCode()} len=${bodyStr.length} elapsed=${elapsed}ms")
        if (resp.statusCode() < 200 || resp.statusCode() >= 300)
        {
            throw IllegalStateException(
                s"Valar decisions endpoint returned HTTP ${resp.statusCode()}: ${bodyStr.take(2000)}")
        }
        bodyStr
    }

    /**
     *  Renders the JSON request payload for a decision request. Public so harnesses
     *  can print it under `--dry-run` for comparison against the vendor docs.
     *  @param request The typed decision request.
     *  @return Pretty-printed JSON payload.
     */
    def payloadFor(request: DecisionRequest): String =
    {
        val body = request.kind match
        {
            case DecisionKind.Choice => toChoiceRequestJSON(request)
            case DecisionKind.NoUl   => toNoUlRequestJSON(request)
            case DecisionKind.Score  => toScoreRequestJSON(request)
        }
        ujson.write(body, indent = 2)
    }

    /** Nothing to release: the JDK HTTP client owns its own resources. */
    override def close(): Unit = ()
}

/**
 *  Constants and shared helpers for [[HostedDecisionModel]].
 */
object HostedDecisionModel
{

    /** Environment variable holding the Valar API key. */
    val ApiKeyEnv = "VALAR_API_KEY"

    /** Environment variable overriding the Valar API base URL. */
    val BaseUrlEnv = "VALAR_BASE_URL"

    /** Default Valar API base URL. */
    val DefaultBaseURL = "https://api.valarhq.ai"

    /** Path of the decisions endpoint relative to the base URL. */
    val DecisionsPath = "/v1/decisions"

    /** Default decision model id. */
    val DefaultModel = "elephant-1"

    /**
     *  Extracts token usage counts from the `usage` object of a decision response.
     *  @param json Parsed JSON response root.
     *  @return Tuple of (inputTokens, outputTokens).
     */
    private[decisionModel] def extractUsage(json: ujson.Value): (Int, Int) =
        json.obj.get("usage") match
        {
            case None    => (0, 0)
            case Some(u) =>
                val input  = u.obj.get("input_tokens").filter(_ != Null).map(_.num.toInt).getOrElse(0)
                val output = u.obj.get("output_tokens").filter(_ != Null).map(_.num.toInt).getOrElse(0)
                (input, output)
        }

    /**
     *  Builds a hosted client from the environment.
     *  @param baseUrlOverride Explicit base URL from a CLI flag; falls back to [[BaseUrlEnv]].
     *  @param modelOverride   Explicit model id; defaults to [[DefaultModel]].
     *  @return A ready client.
     *  @throws IllegalArgumentException when no API key is configured.
     */
    def fromEnv(baseUrlOverride: Option[String], modelOverride: Option[String]): HostedDecisionModel =
    {
        val apiKey = sys.env.get(ApiKeyEnv).filter(_.nonEmpty)
            .getOrElse(throw new IllegalArgumentException(s"$ApiKeyEnv is not set — export the Valar API key before running with the hosted engine"))
        val baseURL = baseUrlOverride
            .orElse(sys.env.get(BaseUrlEnv).filter(_.nonEmpty))
            .getOrElse(DefaultBaseURL)
        new HostedDecisionModel(baseURL, modelOverride.getOrElse(DefaultModel), apiKey)
    }
}
