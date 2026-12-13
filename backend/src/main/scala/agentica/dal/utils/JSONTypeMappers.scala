package agentica.dal.utils

import agentica.session.AgentTurnStep
import java.sql.{JDBCType, PreparedStatement, ResultSet}
import scalasql.core.TypeMapper
import upickle.default.*

/**
 *  ScalaSQL [[TypeMapper]] instances for columns that persist structured values
 *  as JSON text via upickle.
 *  These givens are intentionally specific rather than generic: a fully generic
 *  `TypeMapper[T]` would compete with the dialect's primitive mappers during
 *  table derivation. Import `JSONTypeMappers.given` wherever JSON-mapped columns
 *  are defined or written.
 */
object JSONTypeMappers
{
    /**
     *  Builds a [[TypeMapper]] that stores values as JSON text using upickle.
     *  @tparam T  The value type, requiring an upickle [[ReadWriter]].
     *  @return    A [[TypeMapper]] serialising `T` to and from JSON strings.
     */
    private def jsonTypeMapper[T: ReadWriter]: TypeMapper[T] = new TypeMapper[T]
    {
        override def jdbcType: JDBCType = JDBCType.NVARCHAR

        override def get(r: ResultSet, idx: Int): T = read[T](r.getString(idx))

        override def put(r: PreparedStatement, idx: Int, v: T): Unit = r.setString(idx, write(v))
    }

    /** Maps a string-list column (e.g. `messages.attachments`) as JSON text. */
    given stringListTypeMapper: TypeMapper[List[String]] = jsonTypeMapper[List[String]]

    /** Maps the `agent_turns.steps` column as a JSON array of [[AgentTurnStep]]. */
    given turnStepsTypeMapper: TypeMapper[List[AgentTurnStep]] = jsonTypeMapper[List[AgentTurnStep]]

    /** Maps the `agent_turns.metadata` column as a JSON object of string pairs. */
    given stringMapTypeMapper: TypeMapper[Map[String, String]] = jsonTypeMapper[Map[String, String]]
}
