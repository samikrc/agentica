package agentica.workspace

import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

/** Unit tests for Agentica-owned temporary session workspaces. */
class EphemeralWorkspaceStoreTest extends AnyFunSuite
{
    test("ensure creates the workspace root and marker without downloads") {
        withRoot { root =>
            val store = new EphemeralWorkspaceStore(root)
            val path  = store.ensure("session-1")
            assert(Files.isDirectory(path))
            assert(Files.exists(path.resolve("workspace.json")))
            assert(!Files.exists(path.resolve("downloads")))
            val marker = ujson.read(Files.readString(path.resolve("workspace.json"), StandardCharsets.UTF_8))
            assert(marker("sessionId").str == "session-1")
            assert(marker("createdAt").str.nonEmpty)
            assert(marker("lastUsedAt").str.nonEmpty)
        }
    }

    test("ensure is idempotent and touch refreshes lastUsedAt") {
        withRoot { root =>
            val store = new EphemeralWorkspaceStore(root)
            val path  = store.ensure("session-1")
            val first = ujson.read(Files.readString(path.resolve("workspace.json")))("lastUsedAt").str
            Thread.sleep(5)
            store.touch("session-1")
            val second = ujson.read(Files.readString(path.resolve("workspace.json")))("lastUsedAt").str
            assert(second >= first)
            assert(store.ensure("session-1") == path)
        }
    }

    test("delete removes the workspace and tolerates missing directories") {
        withRoot { root =>
            val store = new EphemeralWorkspaceStore(root)
            val path  = store.ensure("session-1")
            Files.createDirectories(path.resolve("downloads"))
            Files.writeString(path.resolve("downloads/report.pdf"), "pdf")
            assert(store.delete("session-1"))
            assert(!Files.exists(path))
            assert(!store.delete("session-1"))
        }
    }

    test("isEphemeral distinguishes workspace paths from outside paths") {
        withRoot { root =>
            val store = new EphemeralWorkspaceStore(root)
            assert(store.isEphemeral(store.workspacePath("session-1")))
            assert(!store.isEphemeral(root.getParent.resolve("elsewhere")))
        }
    }

    /**
     *  Runs a test with a fresh temporary workspace root.
     *  @param f  Test body.
     */
    private def withRoot(f: Path => Unit): Unit =
    {
        val root = Files.createTempDirectory("agentica-ephemeral-test")
        try f(root)
        finally
        {
            if (Files.exists(root))
            {
                val stream = Files.walk(root)
                try stream.sorted(java.util.Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
                finally stream.close()
            }
        }
    }
}
