package agentica.dal

import scalasql.Table
import scalasql.core.Sc
import upickle.default.*

/**
 *  Row entity for the `token_usage` table recording one LLM call's accounting.
 *  @param id                Unique record identifier (UUID).
 *  @param traceId           Trace identifier of the agent turn that triggered the call.
 *  @param sessionId         Parent session identifier.
 *  @param model             LLM model name used for the call.
 *  @param promptTokens      Number of tokens in the prompt sent to the model.
 *  @param completionTokens  Number of tokens in the model's response.
 *  @param latencyMs         End-to-end latency of the call in milliseconds.
 *  @param createdAt         ISO-8601 timestamp of when the record was created.
 *  @tparam T  Column type constructor: [[scalasql.core.Sc]] for rows, `Expr` for queries.
 */
case class TokenUsage[T[_]](
    id:               T[String],
    traceId:          T[String],
    sessionId:        T[String],
    model:            T[String],
    promptTokens:     T[Int],
    completionTokens: T[Int],
    latencyMs:        T[Long],
    createdAt:        T[String]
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
     *  @param promptTokens      Prompt token count.
     *  @param completionTokens  Completion token count.
     *  @param latencyMs         End-to-end latency in milliseconds.
     *  @param createdAt         ISO-8601 creation timestamp.
     *  @return                  The constructed [[TokenUsage]] row.
     */
    def apply(
        id:               String,
        traceId:          String,
        sessionId:        String,
        model:            String,
        promptTokens:     Int,
        completionTokens: Int,
        latencyMs:        Long,
        createdAt:        String
    ): TokenUsage[Sc] = new TokenUsage[Sc](id, traceId, sessionId, model, promptTokens, completionTokens, latencyMs, createdAt)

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
            "promptTokens"     -> ujson.Num(u.promptTokens.toDouble),
            "completionTokens" -> ujson.Num(u.completionTokens.toDouble),
            "latencyMs"        -> ujson.Num(u.latencyMs.toDouble),
            "createdAt"        -> u.createdAt
        ),
        json => TokenUsage(
            id               = json("id").str,
            traceId          = json("traceId").str,
            sessionId        = json("sessionId").str,
            model            = json("model").str,
            promptTokens     = json("promptTokens").num.toInt,
            completionTokens = json("completionTokens").num.toInt,
            latencyMs        = json("latencyMs").num.toLong,
            createdAt        = json("createdAt").str
        )
    )
}
