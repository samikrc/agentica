package agentica.dal.utils

import java.sql.{JDBCType, PreparedStatement, ResultSet}
import scalasql.core.TypeMapper
import upickle.default.*

/**
 *  Helper base class that provides database and JSON typeclass instances for
 *  string-backed opaque types.
 *  Opaque type companions extend this class so the instances participate in
 *  implicit scope automatically wherever the opaque type is used.
 *  @tparam T  The opaque type whose runtime representation is a plain [[String]].
 */
class OpaqueStringTypeHelper[T]
{
    /**
     *  ScalaSQL [[TypeMapper]] that reads and writes the opaque value as a plain string.
     *  Safe because opaque types erase to their representation type at runtime.
     */
    given typeMapper: TypeMapper[T] = new TypeMapper[T]
    {
        override def jdbcType: JDBCType = JDBCType.NVARCHAR

        override def get(r: ResultSet, idx: Int): T = r.getString(idx).asInstanceOf[T]

        override def put(r: PreparedStatement, idx: Int, v: T): Unit = r.setString(idx, v.toString)
    }

    /** upickle [[ReadWriter]] that serialises the opaque value as a plain JSON string. */
    given ReadWriter[T] = upickle.default.readwriter[ujson.Value].bimap[T](
        v    => ujson.Str(v.toString),
        json => json.str.asInstanceOf[T]
    )

    /** Permits equality comparisons between two values of the same opaque type. */
    given CanEqual[T, T] = CanEqual.derived
}
