package agentica.shell

import agentica.tools.UntrustedContent
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** Tests for preserving provenance when hydrating marked workspace files. */
class ScratchHydrationUntrustedTest extends AnyFunSuite
{
    test("hydration marks remote Markdown as untrusted") {
        val root = Files.createTempDirectory("scratch-hydration-untrusted")
        try
        {
            val file = root.resolve("report.md")
            Files.writeString(file, "Revenue grew 12%.", StandardCharsets.UTF_8)
            agentica.doc.DocumentProvenance.markUntrusted(file, "https://example.com/report.pdf", root)
            val pad = SessionScratchpad()
            val entry = ScratchHydration.hydrate("$scratch/report.md", pad, root.toString).get
            assert(entry.provenance == ScratchProvenance.UntrustedWeb)
            assert(!UntrustedContent.isMarked(entry.content))
        }
        finally deleteRecursively(root)
    }

    /**
     *  Deletes a directory recursively.
     *  @param path  Directory to remove.
     */
    private def deleteRecursively(path: java.nio.file.Path): Unit =
    {
        if (Files.exists(path))
        {
            val stream = Files.walk(path)
            try stream.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
            finally stream.close()
        }
    }
}
