package agentica.dal

import scalasql.Table
import scalasql.core.Sc
import upickle.default.*

/**
 *  Row entity for the `memory_entries` table, keyed by `(session_id, key)`.
 *  @param sessionId  Owning session identifier.
 *  @param key        Unique key within the session.
 *  @param value      Stored string value.
 *  @param updatedAt  ISO-8601 timestamp of the last write.
 *  @tparam T  Column type constructor: [[scalasql.core.Sc]] for rows, `Expr` for queries.
 */
case class MemoryEntry[T[_]](
    sessionId: T[String],
    key:       T[String],
    value:     T[String],
    updatedAt: T[String]
)

/**
 *  ScalaSQL table mapping and JSON codecs for [[MemoryEntry]].
 */
object MemoryEntry extends Table[MemoryEntry]
{
    override def tableName = "memory_entries"

    /**
     *  Constructs a memory-entry row; present so call sites never rely on the
     *  higher-kinded generated constructor, whose type parameter does not infer.
     *  @param sessionId  Owning session identifier.
     *  @param key        Unique key within the session.
     *  @param value      Stored string value.
     *  @param updatedAt  ISO-8601 timestamp of the last write.
     *  @return           The constructed [[MemoryEntry]] row.
     */
    def apply(sessionId: String, key: String, value: String, updatedAt: String): MemoryEntry[Sc] =
        new MemoryEntry[Sc](sessionId, key, value, updatedAt)

    /**
     *  upickle codec preserving the historical camelCase JSON field names.
     *  Hand-written because upickle macros misread the higher-kinded `Sc` type
     *  constructor as a collection constructor during derivation.
     */
    given ReadWriter[MemoryEntry[Sc]] = readwriter[ujson.Value].bimap(
        e => ujson.Obj(
            "sessionId" -> e.sessionId,
            "key"       -> e.key,
            "value"     -> e.value,
            "updatedAt" -> e.updatedAt
        ),
        json => MemoryEntry(
            sessionId = json("sessionId").str,
            key       = json("key").str,
            value     = json("value").str,
            updatedAt = json("updatedAt").str
        )
    )
}
