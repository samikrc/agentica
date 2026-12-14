package agentica.session

import agentica.dal.DBManager
import agentica.dal.ToolRun as ToolRunRow
import agentica.dal.TokenUsage as TokenUsageRow
import java.sql.Connection
import scalasql.core.SqlStr.SqlStringSyntax
import scalasql.dialects.SqliteDialect.*

/** Persistence layer for [[ToolRun]] and [[TokenUsage]] records.
 *  Uses ScalaSQL typed queries over a pooled connection; all operations are synchronous.
 *  @param dbm  Database access coordinator supplying per-operation connections.
 */
class RunStore(private val dbm: DBManager)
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

    /** Creates the `tool_runs` and `token_usage` tables if they do not already exist. */
    def init(): Unit =
    {
        dbm.withDb { db =>
            db.updateRaw("""
                CREATE TABLE IF NOT EXISTS tool_runs (
                    id          TEXT PRIMARY KEY,
                    session_id  TEXT NOT NULL,
                    tool        TEXT NOT NULL,
                    input       TEXT NOT NULL DEFAULT '{}',
                    output      TEXT NOT NULL DEFAULT '{}',
                    status      TEXT NOT NULL,
                    trace_id    TEXT NOT NULL,
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    iteration   INTEGER NOT NULL DEFAULT 0,
                    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                )
            """)
            db.updateRaw("""
                CREATE TABLE IF NOT EXISTS token_usage (
                    id                TEXT PRIMARY KEY,
                    trace_id          TEXT NOT NULL,
                    session_id        TEXT NOT NULL,
                    model             TEXT NOT NULL,
                    prompt_tokens     INTEGER,
                    completion_tokens INTEGER,
                    latency_ms        INTEGER NOT NULL DEFAULT 0,
                    created_at        TEXT NOT NULL,
                    kind              TEXT NOT NULL DEFAULT 'chat',
                    tool              TEXT NOT NULL DEFAULT '',
                    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                )
            """)
        }
    }

    /** Persists a [[ToolRun]] record.
     *  @param run  The completed tool run to store.
     */
    def insertRun(run: ToolRun): Unit =
        dbm.withDb { db =>
            db.run(ToolRunRow.insert.columns(
                _.id         := run.id,
                _.sessionId  := run.sessionId,
                _.tool       := run.tool,
                _.input      := run.input,
                _.output     := run.output,
                _.status     := run.status,
                _.traceId    := run.traceId,
                _.durationMs := run.durationMs,
                _.iteration  := run.iteration
            ))
        }

    /** Persists a [[TokenUsage]] record.
     *  @param u  The token accounting record to store.
     */
    def insertTokenUsage(u: TokenUsage): Unit =
        dbm.withDb { db =>
            db.run(TokenUsageRow.insert.columns(
                _.id               := u.id,
                _.traceId          := u.traceId,
                _.sessionId        := u.sessionId,
                _.model            := u.model,
                _.promptTokens     := u.promptTokens,
                _.completionTokens := u.completionTokens,
                _.latencyMs        := u.latencyMs,
                _.createdAt        := u.createdAt,
                _.kind             := u.kind,
                _.tool             := u.tool
            ))
        }

    /** Returns all tool runs for a session ordered by insertion order (rowid ASC).
     *  Uses raw SQL because `rowid` ordering is outside the typed DSL's scope.
     *  @param sessionId  Session identifier.
     *  @return           Ordered list of [[ToolRun]] records.
     */
    def listRunsForSession(sessionId: String): List[ToolRun] =
        dbm.withDb { db =>
            db.runSql[ToolRun](
                sql"""SELECT id, session_id, tool, input, output, status, trace_id, duration_ms, iteration
                      FROM tool_runs WHERE session_id = $sessionId ORDER BY rowid ASC"""
            ).toList
        }

    /** Returns all token-usage records for a session ordered by `created_at` ascending.
     *  @param sessionId  Session identifier.
     *  @return           Ordered list of [[TokenUsage]] records.
     */
    def tokenUsageForSession(sessionId: String): List[TokenUsage] =
        dbm.withDb { db =>
            db.run(TokenUsageRow.select.filter(_.sessionId === sessionId).sortBy(_.createdAt).asc).toList
        }

    /**
     *  Deletes all tool runs in a session that come after the specified message timestamp.
     *  This is used for the restart functionality to truncate conversation history.
     *  Uses raw SQL because the `rowid` correlated subquery is outside the typed DSL's scope.
     *  @param sessionId      Session identifier.
     *  @param fromMessageId  The message ID to delete after (runs after this message are deleted).
     */
    def deleteRunsAfter(sessionId: String, fromMessageId: String): Unit =
        dbm.withDb { db =>
            db.updateSql(
                sql"""DELETE FROM tool_runs
                      WHERE session_id = $sessionId
                      AND rowid > (SELECT rowid FROM messages WHERE id = $fromMessageId LIMIT 1)"""
            )
        }

    /**
     *  Deletes all token usage records in a session that come after the specified message timestamp.
     *  This is used for the restart functionality to truncate conversation history.
     *  Uses raw SQL because the `rowid` correlated subquery is outside the typed DSL's scope.
     *  @param sessionId      Session identifier.
     *  @param fromMessageId  The message ID to delete after (usage after this message is deleted).
     */
    def deleteTokenUsageAfter(sessionId: String, fromMessageId: String): Unit =
        dbm.withDb { db =>
            db.updateSql(
                sql"""DELETE FROM token_usage
                      WHERE session_id = $sessionId
                      AND rowid > (SELECT rowid FROM messages WHERE id = $fromMessageId LIMIT 1)"""
            )
        }
}
