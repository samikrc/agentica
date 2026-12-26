package agentica.session

import agentica.dal.DBManager
import agentica.dal.Session as SessionRow
import agentica.workspace.WorkspaceKind
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import scalasql.dialects.SqliteDialect.*

/** Persistence layer for [[Session]] records.
 *  Uses ScalaSQL typed queries over a pooled connection; all operations are synchronous.
 *  @param dbm  Database access coordinator supplying per-operation connections.
 */
class SessionStore(private val dbm: DBManager)
{
    /**
     *  Compatibility constructor adapting a legacy connection factory.
     *  Test stubs that override every method may pass `() => null`; the factory
     *  is only invoked lazily when a real database operation runs.
     *  @param conn  Factory function that returns a pooled JDBC connection.
     */
    def this(conn: () => Connection) = this(DBManager.forConnectionFactory(conn))

    /**
     *  No-database constructor for test stubs that override every method they use.
     *  Any real database operation attempted on such an instance fails fast.
     */
    def this() = this(() => throw new IllegalStateException(
        "test-stub store has no database; override the methods under test"))

    /** Creates the `projects` and `sessions` tables if they do not already exist. */
    def init(): Unit =
    {
        new ProjectStore(dbm).init()
        dbm.withDb { db =>
            db.updateRaw("""
                CREATE TABLE IF NOT EXISTS sessions (
                    id               TEXT PRIMARY KEY,
                    title            TEXT NOT NULL,
                    created_at       TEXT NOT NULL,
                    updated_at       TEXT NOT NULL,
                    model            TEXT NOT NULL,
                    root_path        TEXT,
                    last_response_id TEXT,
                    workspace_kind   TEXT NOT NULL DEFAULT 'user',
                    research_mode    INTEGER NOT NULL DEFAULT 0,
                    project_id       TEXT REFERENCES projects(id) ON DELETE SET NULL
                )
            """)
        }
    }

    /** Inserts a new session row and returns the created [[Session]].
     *  @param title         Display title for the session.
     *  @param model         LLM model name to associate with the session.
     *  @param rootPath      Optional working-directory path for the session.
     *  @param workspaceKind Workspace ownership kind.
     *  @param projectId     Optional project grouping identifier.
     *  @return              The persisted [[Session]] with its generated UUID and timestamps.
     */
    def create(
        title: String,
        model: String,
        rootPath: Option[String],
        workspaceKind: String = WorkspaceKind.User.value,
        projectId: Option[String] = None
    ): Session =
    {
        val session = Session(
            id            = UUID.randomUUID().toString,
            title         = title,
            createdAt     = Instant.now().toString,
            updatedAt     = Instant.now().toString,
            model         = model,
            rootPath      = rootPath,
            workspaceKind = WorkspaceKind.normalize(workspaceKind),
            projectId     = projectId
        )
        dbm.withDb { db =>
            db.run(SessionRow.insert.columns(
                _.id             := session.id,
                _.title          := session.title,
                _.createdAt      := session.createdAt,
                _.updatedAt      := session.updatedAt,
                _.model          := session.model,
                _.rootPath       := session.rootPath,
                _.lastResponseId := session.lastResponseId,
                _.workspaceKind  := session.workspaceKind,
                _.researchMode   := session.researchMode,
                _.projectId      := session.projectId
            ))
        }
        session
    }

    /**
     *  Updates the workspace path and ownership kind for a session.
     *  @param id            Session identifier.
     *  @param rootPath      New workspace root path.
     *  @param workspaceKind New workspace ownership kind.
     */
    def updateWorkspace(id: String, rootPath: Option[String], workspaceKind: String): Unit =
        dbm.withDb { db =>
            db.run(SessionRow.update(_.id === id).set(
                _.rootPath      := rootPath,
                _.workspaceKind := WorkspaceKind.normalize(workspaceKind),
                _.updatedAt     := Instant.now().toString
            ))
        }

    /**
     *  Updates the per-session research-mode flag.
     *  @param id      Session identifier.
     *  @param enabled Whether all public web domains are allowed without domain prompts.
     */
    def updateResearchMode(id: String, enabled: Boolean): Unit =
        dbm.withDb { db =>
            db.run(SessionRow.update(_.id === id).set(
                _.researchMode := (if (enabled) 1 else 0),
                _.updatedAt    := Instant.now().toString
            ))
        }

    /**
     *  Moves a session into a project or to Ungrouped without changing its ordering timestamp.
     *  @param id         Session identifier.
     *  @param projectId  Target project identifier, or `None` for Ungrouped.
     */
    def updateProject(id: String, projectId: Option[String]): Unit =
        dbm.withDb { db =>
            db.run(SessionRow.update(_.id === id).set(
                _.projectId := projectId
            ))
        }

    /** Returns all sessions ordered by `updated_at` descending (most recent first).
     *  @return  All [[Session]] records, most recently updated first.
     */
    def list(): List[Session] =
        dbm.withDb { db =>
            db.run(SessionRow.select.sortBy(_.updatedAt).desc).toList
        }

    /** Looks up a single session by its UUID.
     *  @param id  Session identifier.
     *  @return    [[Some]] if found, [[None]] otherwise.
     */
    def get(id: String): Option[Session] =
        dbm.withDb { db =>
            db.run(SessionRow.select.filter(_.id === id)).headOption
        }

    /** Updates the title of a session and refreshes its `updated_at` timestamp.
     *  @param id     Session identifier.
     *  @param title  New display title.
     */
    def updateTitle(id: String, title: String): Unit =
        dbm.withDb { db =>
            db.run(SessionRow.update(_.id === id).set(
                _.title     := title,
                _.updatedAt := Instant.now().toString
            ))
        }

    /** Updates the last Responses API response ID for a session.
     *  Called after every successful [[agentica.llm.LLMProvider.streamResponses]] call
     *  so the next agent run can continue the stateful conversation thread.
     *  @param id          Session identifier.
     *  @param responseId  Response ID returned by the Responses API.
     */
    def updateLastResponseID(id: String, responseId: String): Unit =
        dbm.withDb { db =>
            db.run(SessionRow.update(_.id === id).set(
                _.lastResponseId := Some(responseId),
                _.updatedAt      := Instant.now().toString
            ))
        }

    /** Clears the stored Responses API response ID for a session.
     *  Called when the server reports that the conversation chain no longer exists
     *  (restart, model unload, eviction), so the next call starts cold instead of
     *  repeating the failure on every turn.
     *  @param id  Session identifier.
     */
    def clearLastResponseID(id: String): Unit =
        dbm.withDb { db =>
            db.run(SessionRow.update(_.id === id).set(
                _.lastResponseId := Option.empty[String],
                _.updatedAt      := Instant.now().toString
            ))
        }

    /** Deletes a session row by its UUID.
     *  @param id  Session identifier.
     */
    def delete(id: String): Unit =
        dbm.withDb { db =>
            db.run(SessionRow.delete(_.id === id))
        }
}
