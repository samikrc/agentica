package agentica.session

import agentica.dal.DBManager
import com.zaxxer.hikari.HikariDataSource
import java.nio.file.Files
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.BeforeAndAfterEach
import scala.compiletime.uninitialized

/**
 *  Unit tests for [[MemoryStoreImpl]] against a real temporary SQLite database.
 *  Uses the production [[DBManager]] wiring (Hikari pool, foreign keys enforced)
 *  so the upsert, key scoping, and FK interaction with `sessions` are exercised
 *  exactly as in production.
 */
class MemoryStoreImplTest extends AnyFunSuite with BeforeAndAfterEach
{

    private var dbFile:    java.nio.file.Path = uninitialized
    private var dbm:       DBManager          = uninitialized
    private var store:     MemoryStoreImpl    = uninitialized
    private var sessionId: String             = uninitialized

    /**
     *  Creates a fresh temporary database before each test with the `sessions`
     *  and `memory_entries` tables initialised through the production stores,
     *  plus one owning session row to satisfy the foreign key.
     */
    override def beforeEach(): Unit =
    {
        dbFile = Files.createTempFile("agentica-memory-test", ".db")
        dbm    = DBManager.forSqliteFile(dbFile.toString)
        val sessions = SessionStore(dbm)
        sessions.init()
        sessionId = sessions.create("memory-test", "test-model", None).id
        store = MemoryStoreImpl(dbm)
        store.init()
    }

    /**
     *  Shuts the connection pool down and removes the temporary database file.
     */
    override def afterEach(): Unit =
    {
        dbm.dataSource.asInstanceOf[HikariDataSource].close()
        Files.deleteIfExists(dbFile)
    }

    // ── tests ─────────────────────────────────────────────────────────────────

    test("set then get returns the stored value") {
        store.set(sessionId, "favourite-color", "blue")
        val entry = store.get(sessionId, "favourite-color")
        assert(entry.isDefined)
        assert(entry.get.value == "blue")
        assert(entry.get.sessionId == sessionId)
        assert(entry.get.key == "favourite-color")
        assert(entry.get.updatedAt.nonEmpty)
    }

    test("set on an existing key upserts instead of duplicating") {
        store.set(sessionId, "k", "v1")
        store.set(sessionId, "k", "v2")
        assert(store.get(sessionId, "k").map(_.value) == Some("v2"))
        assert(store.list(sessionId).count(_.key == "k") == 1)
    }

    test("get returns None for a missing key") {
        assert(store.get(sessionId, "never-written").isEmpty)
    }

    test("list returns entries ordered by key ascending") {
        store.set(sessionId, "zeta", "1")
        store.set(sessionId, "alpha", "2")
        store.set(sessionId, "mid", "3")
        assert(store.list(sessionId).map(_.key) == List("alpha", "mid", "zeta"))
    }

    test("list is empty for a session with no entries") {
        assert(store.list("no-such-session") == Nil)
    }

    test("entries are isolated between sessions") {
        store.set(sessionId, "shared-key", "mine")
        assert(store.get("other-session", "shared-key").isEmpty)
        assert(store.list("other-session") == Nil)
    }

    test("deleteForSession removes only the owning session's entries") {
        store.set(sessionId, "a", "1")
        store.set(sessionId, "b", "2")
        store.deleteForSession(sessionId)
        assert(store.list(sessionId) == Nil)
    }

    test("values round-trip unicode, quotes and newlines verbatim") {
        val tricky = "unicode-é-\nnewline 'single' \"double\""
        store.set(sessionId, "tricky", tricky)
        assert(store.get(sessionId, "tricky").map(_.value) == Some(tricky))
    }

    test("init is idempotent") {
        store.init()
        store.set(sessionId, "k", "v")
        assert(store.get(sessionId, "k").map(_.value) == Some("v"))
    }
}
