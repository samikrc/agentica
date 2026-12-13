package agentica.dal.utils

import java.sql.{JDBCType, PreparedStatement, ResultSet}
import scalasql.core.TypeMapper
import upickle.default.*
import scala.reflect.Enum

/**
 *  Helper base class that provides database and JSON typeclass instances for enums
 *  persisted as their case-name strings.
 *  Enum companions extend this class with a `valueOf`-style lookup so the instances
 *  participate in implicit scope automatically wherever the enum is used.
 *  @tparam T        The enum type.
 *  @param enumValueOf  Lookup converting a stored string back to the enum case.
 */
class EnumTypeHelper[T <: Enum](enumValueOf: String => T)
{
    /** ScalaSQL [[TypeMapper]] that stores the enum case name as a plain string. */
    given typeMapper: TypeMapper[T] = new TypeMapper[T]
    {
        override def jdbcType: JDBCType = JDBCType.NVARCHAR

        override def get(r: ResultSet, idx: Int): T = enumValueOf(r.getString(idx))

        override def put(r: PreparedStatement, idx: Int, v: T): Unit = r.setString(idx, v.toString)
    }

    /** upickle [[ReadWriter]] that serialises the enum case name as a JSON string. */
    given ReadWriter[T] = upickle.default.readwriter[ujson.Value].bimap[T](
        v    => ujson.Str(v.toString),
        json => enumValueOf(json.str)
    )

    /** Permits equality comparisons between two values of the same enum type. */
    given CanEqual[T, T] = CanEqual.derived
}
