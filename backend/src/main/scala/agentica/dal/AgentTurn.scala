package agentica.dal

import agentica.dal.utils.JSONTypeMappers.given
import agentica.session.AgentTurnStep
import scalasql.Table
import scalasql.core.Sc
import upickle.default.*

/**
 *  Row entity for the `agent_turns` table recording one complete agent invocation.
 *  @param id             Unique identifier (UUID).
 *  @param sessionId      Parent session identifier.
 *  @param userMsgId      Message id of the triggering user message.
 *  @param assistantMsgId Message id of the final assistant answer; empty if cancelled.
 *  @param steps          Ordered trajectory steps stored as a JSON array.
 *  @param traceId        Trace identifier linking this turn to its log entries.
 *  @param timestamp      ISO-8601 completion timestamp.
 *  @param metadata       Deterministic turn-verification metadata stored as a JSON object.
 *  @tparam T  Column type constructor: [[scalasql.core.Sc]] for rows, `Expr` for queries.
 */
case class AgentTurn[T[_]](
    id:             T[String],
    sessionId:      T[String],
    userMsgId:      T[String],
    assistantMsgId: T[String],
    steps:          T[List[AgentTurnStep]],
    traceId:        T[String],
    timestamp:      T[String],
    metadata:       T[Map[String, String]]
)

/**
 *  ScalaSQL table mapping and JSON codecs for [[AgentTurn]].
 */
object AgentTurn extends Table[AgentTurn]
{
    override def tableName = "agent_turns"

    /**
     *  Constructs an agent-turn row, defaulting verification metadata to empty.
     *  @param id             Unique identifier.
     *  @param sessionId      Parent session identifier.
     *  @param userMsgId      Message id of the triggering user message.
     *  @param assistantMsgId Message id of the final assistant answer.
     *  @param steps          Ordered trajectory steps.
     *  @param traceId        Trace identifier linking this turn to its log entries.
     *  @param timestamp      ISO-8601 completion timestamp.
     *  @param metadata       Turn-verification metadata.
     *  @return               The constructed [[AgentTurn]] row.
     */
    def apply(
        id:             String,
        sessionId:      String,
        userMsgId:      String,
        assistantMsgId: String,
        steps:          List[AgentTurnStep],
        traceId:        String,
        timestamp:      String,
        metadata:       Map[String, String] = Map.empty
    ): AgentTurn[Sc] = new AgentTurn[Sc](id, sessionId, userMsgId, assistantMsgId, steps, traceId, timestamp, metadata)

    /**
     *  upickle codec preserving the historical camelCase JSON field names.
     *  Hand-written because upickle macros misread the higher-kinded `Sc` type
     *  constructor as a collection constructor during derivation.
     */
    given ReadWriter[AgentTurn[Sc]] = readwriter[ujson.Value].bimap(
        t => ujson.Obj(
            "id"             -> t.id,
            "sessionId"      -> t.sessionId,
            "userMsgId"      -> t.userMsgId,
            "assistantMsgId" -> t.assistantMsgId,
            "steps"          -> ujson.Arr(t.steps.map(writeJs(_))*),
            "traceId"        -> t.traceId,
            "timestamp"      -> t.timestamp,
            "metadata"       -> ujson.Obj.from(t.metadata.toSeq.map((k, v) => k -> ujson.Str(v)))
        ),
        json => AgentTurn(
            id             = json("id").str,
            sessionId      = json("sessionId").str,
            userMsgId      = json("userMsgId").str,
            assistantMsgId = json("assistantMsgId").str,
            steps          = json("steps").arr.map(s => read[AgentTurnStep](s)).toList,
            traceId        = json("traceId").str,
            timestamp      = json("timestamp").str,
            metadata       = json.obj.get("metadata").map(_.obj.map((k, v) => k -> v.str).toMap).getOrElse(Map.empty)
        )
    )
}
