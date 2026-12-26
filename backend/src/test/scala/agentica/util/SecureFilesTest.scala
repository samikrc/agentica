package agentica.util

import org.scalatest.funsuite.AnyFunSuite
import java.nio.file.{Files, Path}

/** Unit tests for root-contained atomic writes. */
class SecureFilesTest extends AnyFunSuite
{
    test("writes text inside the trusted root") {
        withTempDir { root =>
            val target = root.resolve("nested").resolve("note.md")
            SecureFiles.writeStringWithin(root, target, "converted text")

            assert(Files.readString(target) == "converted text")
        }
    }

    test("rejects a symlink destination without modifying its target") {
        withTempDir { root =>
            val outside = Files.createTempFile("secure-files-outside", ".txt")
            try
            {
                Files.writeString(outside, "outside")
                val link = root.resolve("note.md")
                try Files.createSymbolicLink(link, outside)
                catch
                {
                    case _: Exception => cancel("symbolic links are unavailable on this platform")
                }

                val error = intercept[java.io.IOException] {
                    SecureFiles.writeStringWithin(root, link, "replacement")
                }
                assert(error.getMessage.contains("symbolic link"))
                assert(Files.readString(outside) == "outside")
                assert(Files.isSymbolicLink(link), "the pre-existing link entry must not be removed")
            }
            finally Files.deleteIfExists(outside)
        }
    }

    test("rejects a symlinked parent that escapes the trusted root") {
        withTempDir { root =>
            withTempDir { outsideRoot =>
                val link = root.resolve("downloads")
                try Files.createSymbolicLink(link, outsideRoot)
                catch
                {
                    case _: Exception => cancel("symbolic links are unavailable on this platform")
                }

                val error = intercept[java.io.IOException] {
                    SecureFiles.writeStringWithin(root, link.resolve("note.md"), "replacement")
                }
                assert(error.getMessage.contains("escapes trusted root"))
                assert(!Files.exists(outsideRoot.resolve("note.md")))
            }
        }
    }

    /** Runs `f` with a temporary directory that is recursively deleted. */
    private def withTempDir[A](f: Path => A): A =
    {
        val dir = Files.createTempDirectory("secure-files-test")
        try f(dir)
        finally
        {
            if (Files.exists(dir))
            {
                val stream = Files.walk(dir)
                try stream.sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))
                finally stream.close()
            }
        }
    }
}
