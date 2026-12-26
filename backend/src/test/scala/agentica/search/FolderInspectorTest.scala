package agentica.search

import org.scalatest.funsuite.AnyFunSuite
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator

/** Unit tests for bounded large-folder inspection. */
class FolderInspectorTest extends AnyFunSuite
{
    test("missing and non-directory paths are reported without warnings") {
        withTempDir { dir =>
            val missing = FolderInspector.inspect(dir.resolve("missing"))
            assert(!missing.exists)
            assert(!missing.isDirectory)
            assert(!missing.warning)

            val file = dir.resolve("note.txt")
            Files.writeString(file, "hello", StandardCharsets.UTF_8)
            val result = FolderInspector.inspect(file)
            assert(result.exists)
            assert(!result.isDirectory)
            assert(!result.warning)
            assert(result.fileCount == 0L)
        }
    }

    test("counts indexable files recursively and applies indexer skip rules") {
        withTempDir { dir =>
            write(dir.resolve("a.txt"), "a")
            write(dir.resolve("sub/b.md"), "bb")
            write(dir.resolve(".hidden.txt"), "hidden")
            write(dir.resolve(".secret/c.txt"), "hidden dir")
            write(dir.resolve("node_modules/d.js"), "skip")
            write(dir.resolve("cache_debug/e.txt"), "debug")
            Files.write(dir.resolve("blob.bin"), Array[Byte](0, 1, 2))
            val target = dir.resolve("target.txt")
            Files.write(target, new Array[Byte]((TextExtractor.MaxFileBytes + 1L).toInt))
            val link = dir.resolve("link.txt")
            try Files.createSymbolicLink(link, dir.resolve("a.txt"))
            catch { case _: Exception => () }

            val result = FolderInspector.inspect(dir, threshold = 10)

            assert(!result.warning)
            assert(result.fileCount == 2L, s"expected only a.txt and sub/b.md, got ${result.fileCount}")
            assert(result.totalBytes == 3L)
            assert(!result.truncated)
        }
    }

    test("warning triggers above the threshold with exact display numbers") {
        withTempDir { dir =>
            write(dir.resolve("a.txt"), "a")
            write(dir.resolve("b.txt"), "bb")
            write(dir.resolve("c.txt"), "ccc")

            val below = FolderInspector.inspect(dir, threshold = 3)
            assert(!below.warning)
            assert(below.fileCount == 3L)
            assert(below.totalBytes == 6L)

            val above = FolderInspector.inspect(dir, threshold = 2)
            assert(above.warning)
            assert(above.fileCount == 3L)
            assert(above.totalBytes == 6L)
            assert(!above.truncated)
        }
    }

    test("display counting is bounded and marks truncated results") {
        withTempDir { dir =>
            write(dir.resolve("a.txt"), "a")
            write(dir.resolve("b.txt"), "bb")
            write(dir.resolve("c.txt"), "ccc")
            write(dir.resolve("d.txt"), "dddd")

            val result = FolderInspector.inspect(dir, threshold = 1, displayCap = 2, timeBudgetMs = 5000L)

            assert(result.warning)
            assert(result.fileCount == 2L)
            assert(result.truncated)
        }
    }

    /** Writes UTF-8 test content. */
    private def write(path: Path, content: String): Unit =
    {
        Files.createDirectories(path.getParent)
        Files.writeString(path, content, StandardCharsets.UTF_8)
    }

    /** Runs `f` with a temporary directory that is recursively deleted. */
    private def withTempDir[A](f: Path => A): A =
    {
        val dir = Files.createTempDirectory("folder-inspector-test")
        try f(dir)
        finally
        {
            val stream = Files.walk(dir)
            try stream.sorted(Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))
            finally stream.close()
        }
    }
}
