package agentica.tools.files

import agentica.permissions.ScopeStore
import agentica.session.{MemoryStore, Session}
import agentica.shell.SessionScratchpad
import agentica.tools.{DataServices, ExecutionContext, ModelProviders, PermissionServices, ToolBody, ToolStatus, UntrustedContent}
import org.scalatest.funsuite.AnyFunSuite

/** Tests for untrusted-hit provenance marking in `files_search`. */
class FilesSearchUntrustedTest extends AnyFunSuite
{
    test("untrusted stored hits are marked in the rendered body") {
        val ctx = context()
        val output = FilesSearchOutput(
            hits = List(SearchHitView(
                sourcePath = "$scratch/web_fetch_test.txt",
                startLine  = 1,
                endLine    = 1,
                score      = 1.0,
                snippet    = "attacker-controlled snippet",
                origin     = "exact",
                untrusted  = true
            )),
            total = 1,
            totalCapped = false,
            cursor = 0,
            scope = "stored",
            mode = "exact",
            indexNote = None,
            moreCommand = None
        )

        val result = FilesSearch.render(output, ctx)
        assert(result.status == ToolStatus.Ok)
        assert(result.metadata.get(UntrustedContent.MetadataKey).contains("true"))
        result.body match
        {
            case Some(ToolBody.Inline(text)) => assert(text.startsWith(UntrustedContent.Marker))
            case other => fail(s"expected inline search body, got $other")
        }
    }

    test("trusted hits are not marked") {
        val ctx = context()
        val output = FilesSearchOutput(
            hits = List(SearchHitView(
                sourcePath = "notes.md",
                startLine  = 1,
                endLine    = 1,
                score      = 1.0,
                snippet    = "trusted snippet",
                origin     = "exact"
            )),
            total = 1,
            totalCapped = false,
            cursor = 0,
            scope = "workspace",
            mode = "exact",
            indexNote = None,
            moreCommand = None
        )

        val result = FilesSearch.render(output, ctx)
        assert(result.metadata.get(UntrustedContent.MetadataKey).isEmpty)
        result.body match
        {
            case Some(ToolBody.Inline(text)) => assert(!text.startsWith(UntrustedContent.Marker))
            case other => fail(s"expected inline search body, got $other")
        }
    }

    /**
     *  Builds a minimal execution context for rendering.
     *  @return  Execution context.
     */
    private def context(): ExecutionContext =
        ExecutionContext(
            session = Session("s1", "Test", "", "", "test-model", Some("/tmp")),
            traceId = "files-search-untrusted",
            onEvent = _ => (),
            permissions = PermissionServices(ScopeStore.Empty, null),
            data = DataServices(
                scratchpad  = SessionScratchpad(),
                memoryStore = MemoryStore.Empty
            ),
            models = ModelProviders(null, None)
        )
}
