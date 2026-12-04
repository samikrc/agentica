package agentica.decisionModel

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.Duration
import scala.collection.immutable.ListMap

/**
 *  Hosted decision-model client: same [[Decider]] contract as the embedded
 *  [[DecisionModel]], but the request is scored by a remote endpoint (Valar).
 *
 *  ## Request contract (what we send)
 *
 *  {{{
 *    POST <endpoint>
 *    Authorization: Bearer <VALAR_API_KEY>
 *    Content-Type: application/json
 *
 *    {
 *      "model":  "<remote model id>",
 *      "kind":   "score" | "choice" | "noul",
 *      "state":  "<rendered decision state>",
 *      "question": "<typed question>",
 *      "options": [{"id": "...", "description": "..."}, ...]
 *    }
 *  }}}
 *
 *  This mirrors the local request structure one-for-one: the remote model gets the
 *  same state, question and options the local model would. Valar's actual field
 *  names may differ — the mapping lives in [[payloadFor]] and is a one-place change.
 *  Use the harness `--dry-run` flag to print this payload before spending calls.
 *
 *  ## Response contract (what we accept)
 *
 *  Parsing is deliberately liberal because the exact vendor schema is unconfirmed:
 *
 *    - `{"probabilities": {"<id>": p, ...}}` — preferred; used as-is
 *    - `{"scores": [...]}` or `{"logits": [...]}` — softmaxed over the request
 *      option order
 *    - `{"winner": "<id>"}` / `{"verdict": ...}` / `{"label": ...}` — treated as a
 *      one-hot distribution (loses the continuous signal, still usable)
 *    - `"truncated": true` — propagated when present
 *
 *  A response matching none of these throws with a body excerpt so the mismatch is
 *  visible rather than silent.
 *
 *  ## Configuration
 *
 *  The API key comes from `VALAR_API_KEY`; the endpoint and remote model id come
 *  from constructor arguments (the harness flags `--endpoint` / `--remote-model`
 *  default to `VALAR_DECISION_URL` and `valar-decision` respectively).
 *
 *  @param endpoint Remote decision endpoint URL.
 *  @param apiKey   Bearer token.
 *  @param modelId  Remote model identifier sent in the payload.
 *  @param timeoutMs Per-request timeout.
 */
class HostedDecisionModel(
    endpoint:  String,
    apiKey:    String,
    modelId:   String,
    timeoutMs: Long = 60000L
) extends Decider
{

    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    /**
     *  Renders the JSON request payload for a decision request. Public so harnesses
     *  can print it under `--dry-run` and users can verify it against the vendor docs.
     *  @param request The typed decision request.
     *  @return Pretty-printed JSON payload.
     */
    def payloadFor(request: DecisionRequest): String =
    {
        val json = ujson.Obj(
            "model"    -> modelId,
            "kind"     -> kindName(request.kind),
            "state"    -> request.state,
            "question" -> request.question,
            "options"  -> ujson.Arr(request.options.map(o => ujson.Obj("id" -> o.id, "description" -> o.description)): _*)
        )
        ujson.write(json, indent = 2)
    }

    /**
     *  Sends the decision request and maps the response to a [[DecisionResult]].
     *  @param request The typed decision request.
     *  @return Probabilities keyed by option id, winner, expected level, latency.
     *  @throws IllegalStateException on a non-2xx response or an unrecognised body shape.
     */
    override def decide(request: DecisionRequest): DecisionResult =
    {
        val start = System.nanoTime()
        val httpRequest = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(Duration.ofMillis(timeoutMs))
            .header("Content-Type", "application/json")
            .header("Authorization", s"Bearer $apiKey")
            .POST(HttpRequest.BodyPublishers.ofString(payloadFor(request), StandardCharsets.UTF_8))
            .build()
        val response = client.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() / 100 != 2)
        {
            throw new IllegalStateException(s"hosted decision endpoint returned HTTP ${response.statusCode()}: ${response.body().take(500)}")
        }
        parseResponse(request, response.body(), start)
    }

    /**
     *  Parses a vendor response body into a [[DecisionResult]]; see the class Scaladoc
     *  for the accepted shapes.
     *  @param request The request that produced the body.
     *  @param body    Raw response body.
     *  @param startNs Decision start timestamp for latency.
     *  @return The mapped decision result.
     *  @throws IllegalStateException when the body matches no accepted shape.
     */
    private[decisionModel] def parseResponse(request: DecisionRequest, body: String, startNs: Long): DecisionResult =
    {
        val json = ujson.read(body)
        def optStr(key: String): Option[String] = json.obj.get(key).filter(_ != ujson.Null).map(_.str)

        val probs: ListMap[String, Double] =
            json.obj.get("probabilities").filter(_ != ujson.Null).map { p =>
                ListMap.from(request.options.map(o => o.id -> p.obj.get(o.id).filter(_ != ujson.Null).map(_.num).getOrElse(0.0)))
            }
            .orElse {
                json.obj.get("scores").orElse(json.obj.get("logits")).filter(_ != ujson.Null).map { arr =>
                    val raw  = arr.arr.map(_.num).toVector
                    val max  = raw.max
                    val exps = raw.map(x => math.exp(x - max))
                    val sum  = exps.sum
                    ListMap.from(request.options.map(_.id).zip(exps.map(_ / sum)))
                }
            }
            .orElse {
                optStr("winner").orElse(optStr("verdict")).orElse(optStr("label")).map { w =>
                    val matchId = request.options.map(_.id).find(_ == w)
                        .orElse(request.options.find(_.description.equalsIgnoreCase(w)).map(_.id))
                        .getOrElse(throw new IllegalStateException(s"hosted response label '$w' matches no option id: ${request.options.map(_.id).mkString(", ")}"))
                    ListMap.from(request.options.map(o => o.id -> (if (o.id == matchId) 1.0 else 0.0)))
                }
            }
            .getOrElse(throw new IllegalStateException(s"unrecognised hosted decision response: ${body.take(500)}"))

        val winner   = probs.maxBy(_._2)._1
        val expected = if (request.kind == DecisionKind.Score)
        {
            Some(request.options.map(_.id).zipWithIndex.map { case (id, i) => probs.getOrElse(id, 0.0) * i }.sum)
        }
        else
        {
            None
        }
        DecisionResult(
            probabilities = probs,
            winner        = winner,
            expectedLevel = expected,
            truncated     = json.obj.get("truncated").exists(v => v != ujson.Null && v.bool),
            modelId       = optStr("model").getOrElse(modelId),
            latencyMs     = (System.nanoTime() - startNs) / 1000000
        )
    }

    /**
     *  Maps a decision kind to the wire name used in the request payload.
     *  @param kind Decision kind.
     *  @return Lower-case wire name.
     */
    private def kindName(kind: DecisionKind): String = kind match
    {
        case DecisionKind.Score  => "score"
        case DecisionKind.Choice => "choice"
        case DecisionKind.NoUl   => "noul"
    }

    /** Nothing to release: the JDK HTTP client owns its own resources. */
    override def close(): Unit = ()
}

/**
 *  Factory for [[HostedDecisionModel]] driven by environment variables.
 */
object HostedDecisionModel
{

    /** Environment variable holding the Valar API key. */
    val ApiKeyEnv = "VALAR_API_KEY"

    /** Environment variable overriding the decision endpoint URL. */
    val EndpointEnv = "VALAR_DECISION_URL"

    /**
     *  Builds a hosted client from the environment.
     *  @param endpointOverride Explicit endpoint from a CLI flag; falls back to [[EndpointEnv]].
     *  @param modelOverride    Explicit remote model id; defaults to `valar-decision`.
     *  @return A ready client.
     *  @throws IllegalArgumentException when no API key is configured.
     */
    def fromEnv(endpointOverride: Option[String], modelOverride: Option[String]): HostedDecisionModel =
    {
        val apiKey = sys.env.get(ApiKeyEnv).filter(_.nonEmpty)
            .getOrElse(throw new IllegalArgumentException(s"$ApiKeyEnv is not set — export the Valar API key before running with the hosted engine"))
        val endpoint = endpointOverride
            .orElse(sys.env.get(EndpointEnv).filter(_.nonEmpty))
            .getOrElse("https://api.valarhq.ai/v1/decision")
        new HostedDecisionModel(endpoint, apiKey, modelOverride.getOrElse("valar-decision"))
    }
}
