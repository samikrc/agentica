package agentica.session

import agentica.dal.{DBManager, Project as ProjectRow, Session as SessionRow}
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import scalasql.dialects.SqliteDialect.*

/**
 *  Persistence layer for [[Project]] records and session-to-project membership.
 *  All operations are synchronous and use pooled connections supplied by the
 *  shared [[DBManager]].
 *  @param dbm  Database access coordinator supplying per-operation connections.
 */
class ProjectStore(private val dbm: DBManager)
{
    /**
     *  Compatibility constructor adapting a legacy connection factory.
     *  @param conn  Factory function that returns a pooled JDBC connection.
     */
    def this(conn: () => Connection) = this(DBManager.forConnectionFactory(conn))

    /**
     *  No-database constructor for test stubs that override every method they use.
     */
    def this() = this(() => throw new IllegalStateException(
        "test-stub store has no database; override the methods under test"))

    /** Creates the `projects` table if it does not already exist. */
    def init(): Unit =
    {
        dbm.withDb { db =>
            db.updateRaw("""
                CREATE TABLE IF NOT EXISTS projects (
                    id         TEXT PRIMARY KEY,
                    name       TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
            """)
        }
    }

    /**
     *  Lists projects ordered by creation time, then name.
     *  @return  All persisted projects.
     */
    def list(): List[Project] =
        dbm.withDb { db =>
            db.run(ProjectRow.select.sortBy(_.createdAt).asc).toList
        }

    /**
     *  Creates a project row and returns it.
     *  @param name  Project display name.
     *  @return      Persisted project with generated UUID and timestamps.
     */
    def create(name: String): Project =
    {
        val now = Instant.now().toString
        val project = Project(
            id        = UUID.randomUUID().toString,
            name      = name,
            createdAt = now,
            updatedAt = now
        )
        dbm.withDb { db =>
            db.run(ProjectRow.insert.columns(
                _.id        := project.id,
                _.name      := project.name,
                _.createdAt := project.createdAt,
                _.updatedAt := project.updatedAt
            ))
        }
        project
    }

    /**
     *  Looks up a project by identifier.
     *  @param id  Project identifier.
     *  @return    `Some(project)` when present, otherwise `None`.
     */
    def get(id: String): Option[Project] =
        dbm.withDb { db =>
            db.run(ProjectRow.select.filter(_.id === id)).headOption
        }

    /**
     *  Updates a project's display name and refreshes its updated timestamp.
     *  @param id    Project identifier.
     *  @param name  New display name.
     */
    def updateName(id: String, name: String): Unit =
        dbm.withDb { db =>
            db.run(ProjectRow.update(_.id === id).set(
                _.name      := name,
                _.updatedAt := Instant.now().toString
            ))
        }

    /**
     *  Deletes a project and moves all of its sessions to Ungrouped.
     *  Sessions themselves are preserved.
     *  @param id  Project identifier.
     */
    def delete(id: String): Unit =
        dbm.inTransaction { db =>
            db.run(SessionRow.update(_.projectId === Some(id)).set(
                _.projectId := Option.empty[String]
            ))
            db.run(ProjectRow.delete(_.id === id))
        }
}
