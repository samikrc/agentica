package agentica.dal

import agentica.observability.LLMCallKind
import scalasql.Table
import scalasql.core.Sc
import upickle.default.*

/**
 *  Row entity for the `token_usage` table recording one LLM call's accounting.
 *  @param id                Unique record identifier (UUID).
 *  @param traceId           Trace identifier of the agent turn that triggered the call.
 *  @param sessionId         Parent session identifier.
 *  @param model             LLM model name used for the call.
 *  @param promptTokens      Tokens in the prompt sent to the model, or `None` when the
 *                           provider did not report usage (e.g. a vision server that omits
 *                           the usage block).
 *  @param completionTokens  Tokens in the model's response, or `None` when not reported.
 *  @param latencyMs         End-to-end latency of the call in milliseconds.
 *  @param createdAt         ISO-8601 timestamp of when the record was created.
 *  @param kind              What produced the call: `"chat"` or `"vision"`.
 *  @param tool              Tool that made the call, empty for agent-loop calls.
 *  @tparam T  Column type constructor: [[scalasql.core.Sc]] for rows, `Expr` for queries.
 */
case class TokenUsage[T[_]](
    id:               T[String],
    traceId:          T[String],
    sessionId:        T[String],
    model:            T[String],
    promptTokens:     T[Option[Int]],
    completionTokens: T[Option[Int]],
    latencyMs:        T[Long],
    createdAt:        T[String],
    kind:             T[String],
    tool:             T[String]
)

/**
 *  ScalaSQL table mapping and JSON codecs for [[TokenUsage]].
 */
object TokenUsage extends Table[TokenUsage]
{
    override def tableName = "token_usage"

    /**
     *  Constructs a token-usage row; present so call sites never rely on the
     *  higher-kinded generated constructor, whose type parameter does not infer.
     *  @param id                Unique record identifier.
     *  @param traceId           Trace identifier of the triggering agent turn.
     *  @param sessionId         Parent session identifier.
     *  @param model             LLM model name used for the call.
     *  @param promptTokens      Prompt token count, or `None` when the provider reported none.
     *  @param completionTokens  Completion token count, or `None` when the provider reported none.
     *  @param latencyMs         End-to-end latency in milliseconds.
     *  @param createdAt         ISO-8601 creation timestamp.
     *  @param kind              What produced the call: `"chat"` or `"vision"`.
     *  @param tool              Tool that made the call, empty for agent-loop calls.
     *  @return                  The constructed [[TokenUsage]] row.
     */
    def apply(
        id:               String,
        traceId:          String,
        sessionId:        String,
        model:            String,
        promptTokens:     Option[Int],
        completionTokens: Option[Int],
        latencyMs:        Long,
        createdAt:        String,
        kind:             String = LLMCallKind.Chat.value,
        tool:             String = ""
    ): TokenUsage[Sc] = new TokenUsage[Sc](id, traceId, sessionId, model, promptTokens, completionTokens,
        latencyMs, createdAt, kind, tool)

    /**
     *  Reads a JSON token count, mapping `null` to `None`.
     *  @param value  JSON value holding a number or `null`.
     *  @return       The token count, or `None` when the provider reported no usage.
     */
    private def optionalInt(value: ujson.Value): Option[Int] =
        if (value == ujson.Null) None else Some(value.num.toInt)

    /**
     *  upickle codec preserving the historical camelCase JSON field names.
     *  Hand-written because upickle macros misread the higher-kinded `Sc` type
     *  constructor as a collection constructor during derivation.
     */
    given ReadWriter[TokenUsage[Sc]] = readwriter[ujson.Value].bimap(
        u => ujson.Obj(
            "id"               -> u.id,
            "traceId"          -> u.traceId,
            "sessionId"        -> u.sessionId,
            "model"            -> u.model,
            "promptTokens"     -> u.promptTokens.map(n => ujson.Num(n.toDouble)).getOrElse(ujson.Null),
            "completionTokens" -> u.completionTokens.map(n => ujson.Num(n.toDouble)).getOrElse(ujson.Null),
            "latencyMs"        -> ujson.Num(u.latencyMs.toDouble),
            "createdAt"        -> u.createdAt,
            "kind"             -> u.kind,
            "tool"             -> u.tool
        ),
        json => TokenUsage(
            id               = json("id").str,
            traceId          = json("traceId").str,
            sessionId        = json("sessionId").str,
            model            = json("model").str,
            promptTokens     = optionalInt(json("promptTokens")),
            completionTokens = optionalInt(json("completionTokens")),
            latencyMs        = json("latencyMs").num.toLong,
            createdAt        = json("createdAt").str,
            kind             = json.obj.get("kind").map(_.str).getOrElse(LLMCallKind.Chat.value),
            tool             = json.obj.get("tool").map(_.str).getOrElse("")
        )
    )
}
