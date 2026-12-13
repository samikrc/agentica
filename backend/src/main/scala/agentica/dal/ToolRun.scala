package agentica.dal

import agentica.session.RunStatus
import scalasql.Table
import scalasql.core.Sc
import upickle.default.*

/**
 *  Row entity for the `tool_runs` table recording a single tool invocation.
 *  @param id          Unique run identifier (UUID).
 *  @param sessionId   Parent session identifier.
 *  @param tool        Canonical name of the invoked tool.
 *  @param input       JSON-serialised input payload passed to the tool.
 *  @param output      JSON-serialised output returned by the tool.
 *  @param status      Outcome of the invocation.
 *  @param traceId     Trace identifier linking the run to its agent turn.
 *  @param durationMs  Wall-clock duration of the tool invocation in milliseconds.
 *  @param iteration   1-based agent-loop iteration in which the call was dispatched.
 *  @tparam T  Column type constructor: [[scalasql.core.Sc]] for rows, `Expr` for queries.
 */
case class ToolRun[T[_]](
    id:         T[String],
    sessionId:  T[String],
    tool:       T[String],
    input:      T[String],
    output:     T[String],
    status:     T[RunStatus],
    traceId:    T[String],
    durationMs: T[Long],
    iteration:  T[Int]
)

/**
 *  ScalaSQL table mapping and JSON codecs for [[ToolRun]].
 */
object ToolRun extends Table[ToolRun]
{
    override def tableName = "tool_runs"

    /**
     *  Constructs a tool-run row, defaulting the iteration for legacy callers.
     *  @param id          Unique run identifier.
     *  @param sessionId   Parent session identifier.
     *  @param tool        Canonical name of the invoked tool.
     *  @param input       JSON-serialised input payload.
     *  @param output      JSON-serialised output payload.
     *  @param status      Outcome of the invocation.
     *  @param traceId     Trace identifier linking the run to its agent turn.
     *  @param durationMs  Wall-clock duration in milliseconds.
     *  @param iteration   1-based agent-loop iteration number.
     *  @return            The constructed [[ToolRun]] row.
     */
    def apply(
        id:         String,
        sessionId:  String,
        tool:       String,
        input:      String,
        output:     String,
        status:     RunStatus,
        traceId:    String,
        durationMs: Long,
        iteration:  Int = 0
    ): ToolRun[Sc] = new ToolRun[Sc](id, sessionId, tool, input, output, status, traceId, durationMs, iteration)

    /**
     *  upickle codec preserving the historical camelCase JSON field names.
     *  Hand-written because upickle macros misread the higher-kinded `Sc` type
     *  constructor as a collection constructor during derivation.
     */
    given ReadWriter[ToolRun[Sc]] = readwriter[ujson.Value].bimap(
        r => ujson.Obj(
            "id"         -> r.id,
            "sessionId"  -> r.sessionId,
            "tool"       -> r.tool,
            "input"      -> r.input,
            "output"     -> r.output,
            "status"     -> r.status.value,
            "traceId"    -> r.traceId,
            "durationMs" -> ujson.Num(r.durationMs.toDouble),
            "iteration"  -> ujson.Num(r.iteration.toDouble)
        ),
        json => ToolRun(
            id         = json("id").str,
            sessionId  = json("sessionId").str,
            tool       = json("tool").str,
            input      = json("input").str,
            output     = json("output").str,
            status     = RunStatus.unsafe(json("status").str),
            traceId    = json("traceId").str,
            durationMs = json("durationMs").num.toLong,
            iteration  = json("iteration").num.toInt
        )
    )
}
