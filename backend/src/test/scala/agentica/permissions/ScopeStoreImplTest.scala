package agentica.permissions

import agentica.dal.DBManager
import com.zaxxer.hikari.HikariDataSource
import java.nio.file.Files
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.BeforeAndAfterEach
import scala.compiletime.uninitialized

/**
 *  Unit tests for [[ScopeStoreImpl]] against a real temporary SQLite database.
 *  Covers exact and wildcard family matching, path-prefix restriction, session
 *  scoping, cross-session visibility of `Always` grants, `Once` consumption,
 *  and per-session deletion.
 */
class ScopeStoreImplTest extends AnyFunSuite with BeforeAndAfterEach
{

    private var dbFile: java.nio.file.Path = uninitialized
    private var dbm:    DBManager          = uninitialized
    private var store:  ScopeStoreImpl     = uninitialized

    /**
     *  Creates a fresh temporary database before each test with the
     *  `permission_grants` table initialised through the production store.
     */
    override def beforeEach(): Unit =
    {
        dbFile = Files.createTempFile("agentica-scope-test", ".db")
        dbm    = DBManager.forSqliteFile(dbFile.toString)
        store  = ScopeStoreImpl(dbm)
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

    /**
     *  Records a grant through the store under test.
     *  @param sessionId  Owning session identifier.
     *  @param tool       Canonical tool or wildcard family name.
     *  @param ttl        Expiry policy for the grant.
     *  @param prefix     Optional path-prefix restriction.
     */
    private def grant(sessionId: String, tool: String, ttl: GrantTTL, prefix: Option[String]): Unit =
        store.addGrant(sessionId, tool, GrantDecision.Granted(ttl, prefix))

    // ── tests ─────────────────────────────────────────────────────────────────

    test("hasGrant is false when no grants exist") {
        assert(!store.hasGrant("s1", "files_write", "/tmp/x"))
    }

    test("exact tool grant covers paths under the prefix") {
        grant("s1", "files_write", GrantTTL.ForSession, Some("/tmp"))
        assert(store.hasGrant("s1", "files_write", "/tmp/x"))
        assert(store.hasGrant("s1", "files_write", "/tmp"))
    }

    test("exact tool grant does not cover paths outside the prefix") {
        grant("s1", "files_write", GrantTTL.ForSession, Some("/tmp"))
        assert(!store.hasGrant("s1", "files_write", "/etc/x"))
        assert(!store.hasGrant("s1", "files_write", "/tm"))
    }

    test("domain grant covers only its scheme and host boundary") {
        grant("s1", "web_fetch", GrantTTL.ForSession, Some("https://example.com/"))
        assert(store.hasGrant("s1", "web_fetch", "https://example.com/"))
        assert(!store.hasGrant("s1", "web_fetch", "https://example.com.evil/"))
        assert(!store.hasGrant("s1", "web_fetch", "https://other.example.com/"))
    }

    test("grant without a path prefix covers any path") {
        grant("s1", "files_write", GrantTTL.ForSession, None)
        assert(store.hasGrant("s1", "files_write", "/anywhere/at/all"))
    }

    test("grant for one tool does not cover a differently named tool") {
        grant("s1", "files_write", GrantTTL.ForSession, None)
        assert(!store.hasGrant("s1", "shell_run", "/tmp/x"))
    }

    test("wildcard family grant covers every tool in the family") {
        grant("s1", "files_*", GrantTTL.ForSession, None)
        assert(store.hasGrant("s1", "files_write", "/tmp/x"))
        assert(store.hasGrant("s1", "files_read", "/tmp/x"))
        assert(!store.hasGrant("s1", "shell_run", "/tmp/x"))
    }

    test("session-scoped grants are invisible to other sessions") {
        grant("s1", "files_write", GrantTTL.ForSession, None)
        assert(!store.hasGrant("s2", "files_write", "/tmp/x"))
    }

    test("Always grants are global and visible across sessions") {
        grant("s1", "files_write", GrantTTL.Always, Some("/tmp"))
        assert(store.hasGrant("s2", "files_write", "/tmp/x"))
        assert(!store.hasGrant("s2", "files_write", "/etc/x"))
    }

    test("consumeOnce removes a Once grant after first use") {
        grant("s1", "shell_run", GrantTTL.Once, None)
        assert(store.hasGrant("s1", "shell_run", "/anything"))
        store.consumeOnce("s1", "shell_run", "/anything")
        assert(!store.hasGrant("s1", "shell_run", "/anything"))
    }

    test("consumeOnce does not remove Once grants whose prefix does not match the path") {
        grant("s1", "shell_run", GrantTTL.Once, Some("/tmp"))
        store.consumeOnce("s1", "shell_run", "/etc/x")
        assert(store.hasGrant("s1", "shell_run", "/tmp/x"))
    }

    test("consumeOnce leaves ForSession grants intact") {
        grant("s1", "shell_run", GrantTTL.ForSession, None)
        store.consumeOnce("s1", "shell_run", "/anything")
        assert(store.hasGrant("s1", "shell_run", "/anything"))
    }

    test("consumeOnce is scoped to the owning session") {
        grant("s1", "shell_run", GrantTTL.Once, None)
        store.consumeOnce("s2", "shell_run", "/anything")
        assert(store.hasGrant("s1", "shell_run", "/anything"))
    }

    test("deleteForSession removes session grants but keeps global Always grants") {
        grant("s1", "files_write", GrantTTL.ForSession, None)
        grant("s1", "files_read", GrantTTL.Always, None)
        store.deleteForSession("s1")
        assert(!store.hasGrant("s1", "files_write", "/tmp/x"))
        assert(store.hasGrant("s2", "files_read", "/tmp/x"))
    }

    test("init is idempotent") {
        store.init()
        grant("s1", "files_write", GrantTTL.ForSession, None)
        assert(store.hasGrant("s1", "files_write", "/tmp/x"))
    }
}
