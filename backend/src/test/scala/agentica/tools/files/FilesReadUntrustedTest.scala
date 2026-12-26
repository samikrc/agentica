package agentica.tools.files

import agentica.permissions.ScopeStore
import agentica.session.{MemoryStore, Session}
import agentica.shell.SessionScratchpad
import agentica.tools.{DataServices, ExecutionContext, ModelProviders, PermissionServices, ToolBody, ToolStatus, UntrustedContent}
import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** Tests for untrusted remote-document Markdown reads. */
class FilesReadUntrustedTest extends AnyFunSuite
{
    test("reads marked remote Markdown as untrusted") {
        val workspace = Files.createTempDirectory("files-read-untrusted")
        try
        {
            val downloads = Files.createDirectories(workspace.resolve("downloads"))
            val report = downloads.resolve("report.md")
            Files.writeString(report, "<!-- page 1 -->\n\nRevenue grew 12%.", StandardCharsets.UTF_8)
            agentica.doc.DocumentProvenance.markUntrusted(report, "https://example.com/report.pdf", workspace)

            val ctx = context(workspace.toString)
            val input = FilesRead.validate(Map("path" -> "downloads/report.md")).toOption.get
            val output = FilesRead.execute(input, ctx)
            val result = FilesRead.render(output, ctx)

            assert(output.untrusted)
            assert(result.status == ToolStatus.Ok)
            assert(result.metadata.get(UntrustedContent.MetadataKey).contains("true"))
            result.body match
            {
                case Some(ToolBody.Inline(text)) => assert(text.startsWith(UntrustedContent.Marker))
                case other => fail(s"expected inline content, got $other")
            }
        }
        finally deleteRecursively(workspace)
    }

    /**
     *  Builds a minimal execution context for a workspace.
     *  @param root  Workspace root.
     *  @return      Execution context.
     */
    private def context(root: String): ExecutionContext =
        ExecutionContext(
            session = Session("s1", "Test", "", "", "test-model", Some(root)),
            traceId = "files-read-untrusted",
            onEvent = _ => (),
            permissions = PermissionServices(ScopeStore.Empty, null),
            data = DataServices(
                scratchpad  = SessionScratchpad(),
                memoryStore = MemoryStore.Empty
            ),
            models = ModelProviders(null, None)
        )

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
