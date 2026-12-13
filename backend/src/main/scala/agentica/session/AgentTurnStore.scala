package agentica.session

import agentica.dal.DBManager
import agentica.dal.AgentTurn as AgentTurnRow
import agentica.dal.utils.JSONTypeMappers.given
import java.sql.Connection
import scalasql.core.SqlStr.SqlStringSyntax
import scalasql.dialects.SqliteDialect.*

/**
 *  Persistence layer for [[AgentTurn]] records.
 *  Each row represents one complete agent invocation, with its ordered trajectory of
 *  intermediate LLM responses and tool dispatches serialised as a JSON array in `steps`.
 *  @param dbm  Database access coordinator supplying per-operation connections.
 */
class AgentTurnStore(private val dbm: DBManager)
{
    /**
     *  Compatibility constructor adapting a legacy connection factory.
     *  Test stubs that override every method may pass `() => null`; the factory
     *  is only invoked lazily when a real database operation runs.
     *  @param conn  Factory function returning a pooled JDBC connection.
     */
    def this(conn: () => Connection) = this(DBManager.forConnectionFactory(conn))

    /**
     *  No-database constructor for test stubs that override every method they use.
     *  Any real database operation attempted on such an instance fails fast.
     */
    def this() = this(() => throw new IllegalStateException(
        "test-stub store has no database; override the methods under test"))

    /**
     *  Creates the `agent_turns` table if it does not already exist.
     *  The `steps` column stores a JSON array of [[AgentTurnStep]] objects.
     */
    def init(): Unit =
    {
        dbm.withDb { db =>
            db.updateRaw("""
                CREATE TABLE IF NOT EXISTS agent_turns (
                    id                TEXT PRIMARY KEY,
                    session_id        TEXT NOT NULL,
                    user_msg_id       TEXT NOT NULL,
                    assistant_msg_id  TEXT NOT NULL,
                    steps             TEXT NOT NULL DEFAULT '[]',
                    trace_id          TEXT NOT NULL,
                    timestamp         TEXT NOT NULL,
                    metadata          TEXT NOT NULL DEFAULT '{}',
                    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                )
            """)
        }
    }

    /**
     *  Persists a completed [[AgentTurn]].
     *  Steps and metadata are serialised to JSON transparently by their type mappings.
     *  @param turn  The completed agent turn to store.
     */
    def insert(turn: AgentTurn): Unit =
        dbm.withDb { db =>
            db.run(AgentTurnRow.insert.columns(
                _.id             := turn.id,
                _.sessionId      := turn.sessionId,
                _.userMsgId      := turn.userMsgId,
                _.assistantMsgId := turn.assistantMsgId,
                _.steps          := turn.steps,
                _.traceId        := turn.traceId,
                _.timestamp      := turn.timestamp,
                _.metadata       := turn.metadata
            ))
        }

    /**
     *  Returns all agent turns for a session ordered by `timestamp` ascending.
     *  @param sessionId  Session identifier.
     *  @return           Ordered list of [[AgentTurn]] records.
     */
    def listForSession(sessionId: String): List[AgentTurn] =
        dbm.withDb { db =>
            db.run(AgentTurnRow.select.filter(_.sessionId === sessionId).sortBy(_.timestamp).asc).toList
        }

    /**
     *  Deletes all agent turns that belong to messages strictly after `fromMessageId`.
     *  Turns whose timestamps fall between `fromMessageId` and the next message are kept,
     *  because they were produced as part of `fromMessageId`'s exchange.
     *  If `fromMessageId` is the last message in the session nothing is deleted.
     *  This is used for the restart functionality to truncate conversation history.
     *  Uses raw SQL because the correlated subqueries are outside the typed DSL's scope.
     *  @param sessionId      Session identifier.
     *  @param fromMessageId  Anchor message; turns up to and including this window are kept.
     */
    def deleteAfter(sessionId: String, fromMessageId: String): Unit =
        dbm.withDb { db =>
            db.updateSql(
                sql"""DELETE FROM agent_turns
                      WHERE session_id = $sessionId
                      AND timestamp >= (
                          SELECT MIN(timestamp) FROM messages
                          WHERE session_id = $sessionId
                          AND timestamp > (SELECT timestamp FROM messages WHERE id = $fromMessageId)
                      )"""
            )
        }
}
