package agentica.dal

import scalasql.Table
import scalasql.core.Sc
import upickle.default.*

/**
 *  Row entity for the `projects` table.
 *  A project is a named grouping of sessions; it owns no workspace, memory,
 *  or instructions.
 *  @param id         Unique project identifier (UUID).
 *  @param name       Human-readable project name.
 *  @param createdAt  ISO-8601 creation timestamp.
 *  @param updatedAt  ISO-8601 last-updated timestamp.
 *  @tparam T  Column type constructor: [[scalasql.core.Sc]] for rows, `Expr` for queries.
 */
case class Project[T[_]](
    id:        T[String],
    name:      T[String],
    createdAt: T[String],
    updatedAt: T[String]
)

/**
 *  ScalaSQL table mapping and JSON codecs for [[Project]].
 */
object Project extends Table[Project]
{
    override def tableName = "projects"

    /**
     *  Constructs a project row at the materialized ScalaSQL row type.
     *  @param id         Unique project identifier.
     *  @param name       Human-readable project name.
     *  @param createdAt  ISO-8601 creation timestamp.
     *  @param updatedAt  ISO-8601 last-updated timestamp.
     *  @return           The constructed [[Project]] row.
     */
    def apply(
        id:        String,
        name:      String,
        createdAt: String,
        updatedAt: String
    ): Project[Sc] = new Project[Sc](id, name, createdAt, updatedAt)

    /**
     *  upickle codec preserving the historical camelCase JSON field names.
     *  Hand-written because upickle macros misread the higher-kinded `Sc` type
     *  constructor as a collection constructor during derivation.
     */
    given ReadWriter[Project[Sc]] = readwriter[ujson.Value].bimap(
        p => ujson.Obj(
            "id"        -> p.id,
            "name"      -> p.name,
            "createdAt" -> p.createdAt,
            "updatedAt" -> p.updatedAt
        ),
        json => Project(
            id        = json("id").str,
            name      = json("name").str,
            createdAt = json("createdAt").str,
            updatedAt = json("updatedAt").str
        )
    )
}
