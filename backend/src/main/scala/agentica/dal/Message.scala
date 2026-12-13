package agentica.dal

import agentica.dal.utils.JSONTypeMappers.given
import agentica.session.MessageRole
import scalasql.Table
import scalasql.core.Sc
import upickle.default.*

/**
 *  Row entity for the `messages` table.
 *  Instantiated at [[scalasql.core.Sc]] the row doubles as the domain model exposed
 *  through the `agentica.session` type alias.
 *  @param id             Unique message identifier (UUID).
 *  @param sessionId      Parent session identifier.
 *  @param role           Speaker role.
 *  @param content        Text content of the message.
 *  @param timestamp      ISO-8601 timestamp of when the message was recorded.
 *  @param attachments    Attachment references stored as a JSON array of strings.
 *  @param toolCallId     For tool-result messages: the provider call id this result answers.
 *  @param toolCallsJson  For assistant messages carrying native tool calls: the raw
 *                        `tool_calls` JSON array echoed verbatim on resend. Maps to the
 *                        `tool_calls` column, not `tool_calls_json`.
 *  @tparam T  Column type constructor: [[scalasql.core.Sc]] for rows, `Expr` for queries.
 */
case class Message[T[_]](
    id:            T[String],
    sessionId:     T[String],
    role:          T[MessageRole],
    content:       T[String],
    timestamp:     T[String],
    attachments:   T[List[String]],
    toolCallId:    T[Option[String]],
    toolCallsJson: T[Option[String]]
)

/**
 *  ScalaSQL table mapping and JSON codecs for [[Message]].
 */
object Message extends Table[Message]
{
    override def tableName = "messages"

    /**
     *  Maps `toolCallsJson` to the pre-existing `tool_calls` column;
     *  all other columns use the default camel-to-snake translation.
     *  @param s  Scala field name.
     *  @return   Physical column stem before the global name mapping.
     */
    override def tableColumnNameOverride(s: String): String = s match
    {
        case "toolCallsJson" => "tool_calls"
        case other           => other
    }

    /**
     *  Constructs a message row with optional tool-call metadata defaulting to empty.
     *  @param id             Unique message identifier.
     *  @param sessionId      Parent session identifier.
     *  @param role           Speaker role.
     *  @param content        Text content of the message.
     *  @param timestamp      ISO-8601 recording timestamp.
     *  @param attachments    Attachment references.
     *  @param toolCallId     Optional provider tool-call id this result answers.
     *  @param toolCallsJson  Optional raw `tool_calls` JSON for assistant messages.
     *  @return               The constructed [[Message]] row.
     */
    def apply(
        id:            String,
        sessionId:     String,
        role:          MessageRole,
        content:       String,
        timestamp:     String,
        attachments:   List[String]   = Nil,
        toolCallId:    Option[String] = None,
        toolCallsJson: Option[String] = None
    ): Message[Sc] = new Message[Sc](id, sessionId, role, content, timestamp, attachments, toolCallId, toolCallsJson)

    /**
     *  upickle codec preserving the historical camelCase JSON field names.
     *  Hand-written because upickle macros misread the higher-kinded `Sc` type
     *  constructor as a collection constructor during derivation.
     */
    given ReadWriter[Message[Sc]] = readwriter[ujson.Value].bimap(
        m => ujson.Obj(
            "id"            -> m.id,
            "sessionId"     -> m.sessionId,
            "role"          -> m.role.value,
            "content"       -> m.content,
            "timestamp"     -> m.timestamp,
            "attachments"   -> ujson.Arr(m.attachments.map(ujson.Str(_))*),
            "toolCallId"    -> m.toolCallId.map(ujson.Str(_)).getOrElse(ujson.Null),
            "toolCallsJson" -> m.toolCallsJson.map(ujson.Str(_)).getOrElse(ujson.Null)
        ),
        json => Message(
            id            = json("id").str,
            sessionId     = json("sessionId").str,
            role          = MessageRole.unsafe(json("role").str),
            content       = json("content").str,
            timestamp     = json("timestamp").str,
            attachments   = json("attachments").arr.map(_.str).toList,
            toolCallId    = json.obj.get("toolCallId").flatMap(_.strOpt),
            toolCallsJson = json.obj.get("toolCallsJson").flatMap(_.strOpt)
        )
    )
}
