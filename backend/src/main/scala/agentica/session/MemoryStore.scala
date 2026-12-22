package agentica.session

import agentica.dal.MemoryEntry as MemoryEntryRow
import java.time.Instant
import scalasql.dialects.SqliteDialect.*

/**
 *  Persistence contract for session-scoped key-value memory entries.
 *  Backed by the SQLite `memory_entries` table.
 *  Phase 2: session-scoped only (`sessionId` is always `Some`).
 *  Phase 6 adds global scope via `sessionId = None`.
 */
trait MemoryStore
{
    /**
     *  Creates the `memory_entries` table if it does not already exist.
     */
    def init(): Unit

    /**
     *  Upserts a key-value pair for the given session.
     *  If the key already exists its value and `updated_at` are overwritten.
     *  @param sessionId  Owning session identifier.
     *  @param key        Entry key, unique within the session.
     *  @param value      String value to store.
     *  @return           The persisted [[MemoryEntry]].
     */
    def set(sessionId: String, key: String, value: String): MemoryEntry

    /**
     *  Retrieves a single entry by session and key.
     *  @param sessionId  Owning session identifier.
     *  @param key        Entry key.
     *  @return           [[Some]] if the key exists, [[None]] otherwise.
     */
    def get(sessionId: String, key: String): Option[MemoryEntry]

    /**
     *  Lists all entries for the given session, ordered by key ascending.
     *  @param sessionId  Owning session identifier.
     *  @return           All [[MemoryEntry]] records for the session.
     */
    def list(sessionId: String): List[MemoryEntry]

    /**
     *  Removes all memory entries owned by the given session.
     *  Called on session delete.
     *  @param sessionId  Session whose entries should be purged.
     */
    def deleteForSession(sessionId: String): Unit
}

/**
 *  Test-support instances of [[MemoryStore]].
 */
object MemoryStore
{
    /**
     *  Fail-fast [[MemoryStore]] placeholder for tests that never exercise memory.
     *  Every operation throws immediately so accidental use surfaces as a clear
     *  error rather than a null-pointer failure deep inside the code under test.
     */
    object Empty extends MemoryStore
    {
        /** Throws the fail-fast placeholder error used by every empty-store operation. */
        private def fail(): Nothing = throw new IllegalStateException(
            "MemoryStore.Empty is a test placeholder; provide a real or stub store")

        override def init(): Unit = fail()
        override def set(sessionId: String, key: String, value: String): MemoryEntry = fail()
        override def get(sessionId: String, key: String): Option[MemoryEntry] = fail()
        override def list(sessionId: String): List[MemoryEntry] = fail()
        override def deleteForSession(sessionId: String): Unit = fail()
    }
}

/**
 *  ScalaSQL-backed implementation of [[MemoryStore]].
 *  Uses typed queries over a pooled connection; all operations are synchronous.
 *  @param dbm  Database access coordinator supplying per-operation connections.
 */
class MemoryStoreImpl(private val dbm: agentica.dal.DBManager) extends MemoryStore
{
    /**
     *  Compatibility constructor adapting a legacy connection factory.
     *  Test stubs that override every method may pass `() => null`; the factory
     *  is only invoked lazily when a real database operation runs.
     *  @param conn  Factory function that returns a pooled JDBC connection.
     */
    def this(conn: () => java.sql.Connection) = this(agentica.dal.DBManager.forConnectionFactory(conn))

    /**
     *  Creates the `memory_entries` table if it does not already exist.
     */
    def init(): Unit =
    {
        dbm.withDb { db =>
            db.updateRaw("""
                CREATE TABLE IF NOT EXISTS memory_entries (
                    session_id  TEXT NOT NULL,
                    key         TEXT NOT NULL,
                    value       TEXT NOT NULL,
                    updated_at  TEXT NOT NULL,
                    PRIMARY KEY (session_id, key),
                    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                )
            """)
        }
    }

    /**
     *  Upserts a key-value pair for the given session.
     *  @param sessionId  Owning session identifier.
     *  @param key        Entry key, unique within the session.
     *  @param value      String value to store.
     *  @return           The persisted [[MemoryEntry]].
     */
    def set(sessionId: String, key: String, value: String): MemoryEntry =
    {
        val entry = MemoryEntry(sessionId = sessionId, key = key, value = value, updatedAt = Instant.now().toString)
        dbm.withDb { db =>
            db.run(
                MemoryEntryRow.insert.columns(
                    _.sessionId := entry.sessionId,
                    _.key       := entry.key,
                    _.value     := entry.value,
                    _.updatedAt := entry.updatedAt
                ).onConflictUpdate(_.sessionId, _.key)(
                    _.value     := entry.value,
                    _.updatedAt := entry.updatedAt
                )
            )
        }
        entry
    }

    /**
     *  Retrieves a single entry by session and key.
     *  @param sessionId  Owning session identifier.
     *  @param key        Entry key.
     *  @return           [[Some]] if the key exists, [[None]] otherwise.
     */
    def get(sessionId: String, key: String): Option[MemoryEntry] =
        dbm.withDb { db =>
            db.run(MemoryEntryRow.select.filter(e => e.sessionId === sessionId && e.key === key)).headOption
        }

    /**
     *  Lists all entries for the given session, ordered by key ascending.
     *  @param sessionId  Owning session identifier.
     *  @return           All [[MemoryEntry]] records for the session.
     */
    def list(sessionId: String): List[MemoryEntry] =
        dbm.withDb { db =>
            db.run(MemoryEntryRow.select.filter(_.sessionId === sessionId).sortBy(_.key).asc).toList
        }

    /**
     *  Removes all memory entries owned by the given session.
     *  @param sessionId  Session whose entries should be purged.
     */
    def deleteForSession(sessionId: String): Unit =
        dbm.withDb { db =>
            db.run(MemoryEntryRow.delete(_.sessionId === sessionId))
        }
}
