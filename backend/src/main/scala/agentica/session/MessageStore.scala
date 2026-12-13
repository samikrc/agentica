package agentica.session

import agentica.dal.DBManager
import agentica.dal.Message as MessageRow
import agentica.dal.utils.JSONTypeMappers.given
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import scalasql.core.SqlStr.SqlStringSyntax
import scalasql.dialects.SqliteDialect.*

/** Persistence layer for [[Message]] records.
 *  Uses ScalaSQL typed queries over a pooled connection; all operations are synchronous.
 *  @param dbm  Database access coordinator supplying per-operation connections.
 */
class MessageStore(private val dbm: DBManager)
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

    /** Creates the `messages` table if it does not already exist. */
    def init(): Unit =
    {
        dbm.withDb { db =>
            db.updateRaw("""
                CREATE TABLE IF NOT EXISTS messages (
                    id            TEXT PRIMARY KEY,
                    session_id    TEXT NOT NULL,
                    role          TEXT NOT NULL,
                    content       TEXT NOT NULL,
                    timestamp     TEXT NOT NULL,
                    attachments   TEXT NOT NULL DEFAULT '[]',
                    tool_call_id  TEXT,
                    tool_calls    TEXT,
                    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                )
            """)
        }
    }

    /**
     *  Appends a new message to a session's history and returns the persisted [[Message]].
     *  @param sessionId  Parent session identifier.
     *  @param role       Speaker role: [[MessageRole.User]], [[MessageRole.Assistant]], or [[MessageRole.System]].
     *  @param content    Text content of the message.
     *  @return           The persisted [[Message]] with its generated UUID and timestamp.
     */
    def append(sessionId: String, role: MessageRole, content: String): Message =
        appendMessage(Message(
            id          = "",
            sessionId   = sessionId,
            role        = role,
            content     = content,
            timestamp   = "",
            attachments = Nil
        ))

    /**
     *  Persists a complete message, including native tool-call correlation metadata.
     *  Generates a UUID and timestamp when the incoming message does not carry them.
     *  @param message  The message to persist.
     *  @return         The persisted [[Message]] with its final id and timestamp.
     */
    def appendMessage(message: Message): Message =
    {
        val msg = message.copy[scalasql.core.Sc](
            id        = if (message.id.nonEmpty) message.id else UUID.randomUUID().toString,
            timestamp = if (message.timestamp.nonEmpty) message.timestamp else Instant.now().toString
        )
        dbm.withDb { db =>
            db.run(MessageRow.insert.columns(
                _.id            := msg.id,
                _.sessionId     := msg.sessionId,
                _.role          := msg.role,
                _.content       := msg.content,
                _.timestamp     := msg.timestamp,
                _.attachments   := msg.attachments,
                _.toolCallId    := msg.toolCallId,
                _.toolCallsJson := msg.toolCallsJson
            ))
        }
        msg
    }

    /** Returns all messages for a session ordered by `timestamp` ascending.
     *  @param sessionId  Session identifier.
     *  @return           Ordered list of [[Message]] records.
     */
    def listForSession(sessionId: String): List[Message] =
        dbm.withDb { db =>
            db.run(MessageRow.select.filter(_.sessionId === sessionId).sortBy(_.timestamp).asc).toList
        }

    /** Overwrites the text content of a message in place (used for streaming accumulation).
     *  @param id       Message identifier.
     *  @param content  New full text content.
     */
    def updateContent(id: String, content: String): Unit =
        dbm.withDb { db =>
            db.run(MessageRow.update(_.id === id).set(_.content := content))
        }

    /** Deletes all messages belonging to the given session.
     *  @param sessionId  Session identifier.
     */
    def deleteForSession(sessionId: String): Unit =
        dbm.withDb { db =>
            db.run(MessageRow.delete(_.sessionId === sessionId))
        }

    /** Deletes all messages in a session that come after the specified message ID.
     *  This is used for the restart functionality to truncate conversation history.
     *  Uses raw SQL because the correlated subquery is outside the typed DSL's scope.
     *  @param sessionId      Session identifier.
     *  @param fromMessageId  The message ID to delete after (this message is kept).
     */
    def deleteAfter(sessionId: String, fromMessageId: String): Unit =
        dbm.withDb { db =>
            db.updateSql(
                sql"DELETE FROM messages WHERE session_id = $sessionId AND timestamp > (SELECT timestamp FROM messages WHERE id = $fromMessageId)"
            )
        }

    /**
     *  Deletes the specified message and all messages after it (inclusive).
     *  Used by restart: the frontend re-submits the message as a fresh turn,
     *  so the original DB entry must be removed to avoid duplicates.
     *  Uses raw SQL because the correlated subquery is outside the typed DSL's scope.
     *  @param sessionId      Session identifier.
     *  @param fromMessageId  The message ID to delete from (inclusive).
     */
    def deleteFrom(sessionId: String, fromMessageId: String): Unit =
        dbm.withDb { db =>
            db.updateSql(
                sql"DELETE FROM messages WHERE session_id = $sessionId AND timestamp >= (SELECT timestamp FROM messages WHERE id = $fromMessageId)"
            )
        }
}
