package agentica.workspace

import agentica.dal.DBManager
import agentica.session.SessionStore
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.{Clock, Instant, ZoneOffset}

/** Unit tests for ephemeral workspace expiry and orphan cleanup. */
class EphemeralWorkspaceCleanupTaskTest extends AnyFunSuite
{
    private val now = Instant.parse("2026-01-10T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val recent = Instant.parse("2026-01-09T00:00:00Z")
    private val expired = Instant.parse("2025-12-30T00:00:00Z")

    test("keeps recent workspaces and deletes expired and orphaned ones") {
        withStores { (sessions, dbm, workspaces, _) =>
            val recentSession = sessions.create("recent", "m", None, WorkspaceKind.Ephemeral.value)
            val expiredSession = sessions.create("expired", "m", None, WorkspaceKind.Ephemeral.value)
            val userSession = sessions.create("user", "m", Some("/tmp/user"), WorkspaceKind.User.value)
            setUpdatedAt(dbm, recentSession.id, recent)
            setUpdatedAt(dbm, expiredSession.id, expired)
            setUpdatedAt(dbm, userSession.id, recent)

            val recentPath = workspaces.ensure(recentSession.id)
            val expiredPath = workspaces.ensure(expiredSession.id)
            val userPath = workspaces.ensure(userSession.id)
            val orphanPath = workspaces.ensure("orphan")
            setMarker(recentPath, recentSession.id, recent)
            setMarker(expiredPath, expiredSession.id, expired)
            setMarker(userPath, userSession.id, recent)
            setMarker(orphanPath, "orphan", recent)

            val result = new EphemeralWorkspaceCleanupTask(sessions, workspaces, clock = clock).run()

            assert(result.processed == 4)
            assert(result.deleted == 3)
            assert(result.skipped == 1)
            assert(Files.exists(recentPath))
            assert(!Files.exists(expiredPath))
            assert(!Files.exists(userPath))
            assert(!Files.exists(orphanPath))
        }
    }

    test("missing marker falls back to the session timestamp") {
        withStores { (sessions, dbm, workspaces, _) =>
            val expiredSession = sessions.create("expired", "m", None, WorkspaceKind.Ephemeral.value)
            setUpdatedAt(dbm, expiredSession.id, expired)
            val path = workspaces.ensure(expiredSession.id)
            Files.delete(path.resolve("workspace.json"))

            val result = new EphemeralWorkspaceCleanupTask(sessions, workspaces, clock = clock).run()

            assert(result.deleted == 1)
            assert(!Files.exists(path))
        }
    }

    test("missing downloads directory is tolerated") {
        withStores { (sessions, dbm, workspaces, _) =>
            val session = sessions.create("recent", "m", None, WorkspaceKind.Ephemeral.value)
            setUpdatedAt(dbm, session.id, recent)
            val path = workspaces.ensure(session.id)
            assert(!Files.exists(path.resolve("downloads")))

            val result = new EphemeralWorkspaceCleanupTask(sessions, workspaces, clock = clock).run()

            assert(result.skipped == 1)
            assert(Files.exists(path))
        }
    }

    /**
     *  Runs a test with temporary sessions and workspaces.
     *  @param f  Test body receiving session store, workspace store, and workspace root.
     */
    private def withStores(
        f: (SessionStore, DBManager, EphemeralWorkspaceStore, Path) => Unit
    ): Unit =
    {
        val root = Files.createTempDirectory("agentica-cleanup-workspaces")
        val dbDir = Files.createTempDirectory("agentica-cleanup-db")
        val dbPath = dbDir.resolve("agentica.db")
        val dbm = DBManager.forSqliteFile(dbPath.toString)
        val sessions = SessionStore(dbm)
        sessions.init()
        try f(sessions, dbm, new EphemeralWorkspaceStore(root), root)
        finally
        {
            deleteRecursively(root)
            deleteRecursively(dbDir)
        }
    }

    /**
     *  Overrides a session's updated_at timestamp.
     *  @param dbm       Database access coordinator.
     *  @param sessionId Session identifier.
     *  @param timestamp New timestamp.
     */
    private def setUpdatedAt(dbm: DBManager, sessionId: String, timestamp: Instant): Unit =
    {
        dbm.withDb { db =>
            db.updateRaw(s"UPDATE sessions SET updated_at = '${timestamp.toString}' WHERE id = '$sessionId'")
        }
    }

    /**
     *  Writes a workspace marker with a chosen last-used timestamp.
     *  @param workspacePath Workspace directory.
     *  @param sessionId     Session identifier.
     *  @param lastUsedAt    Last-used timestamp.
     */
    private def setMarker(workspacePath: Path, sessionId: String, lastUsedAt: Instant): Unit =
    {
        val json = ujson.Obj(
            "sessionId"  -> sessionId,
            "createdAt"  -> lastUsedAt.toString,
            "lastUsedAt" -> lastUsedAt.toString
        )
        Files.writeString(
            workspacePath.resolve("workspace.json"),
            ujson.write(json, 2),
            StandardCharsets.UTF_8
        )
    }

    /**
     *  Deletes a directory recursively.
     *  @param path  Directory to remove.
     */
    private def deleteRecursively(path: Path): Unit =
    {
        if (Files.exists(path))
        {
            val stream = Files.walk(path)
            try stream.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
            finally stream.close()
        }
    }
}
