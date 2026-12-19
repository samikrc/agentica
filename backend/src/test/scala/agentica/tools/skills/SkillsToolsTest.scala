package agentica.tools.skills

import agentica.permissions.ScopeStore
import agentica.session.{MemoryStore, Session}
import agentica.shell.SessionScratchpad
import agentica.skills.SkillStore
import agentica.tools.{DataServices, ExecutionContext, ModelProviders, PermissionServices, ToolStatus}
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Path, Paths}

/** Unit tests for the `skills_list` and `skills_read` tools. */
class SkillsToolsTest extends AnyFunSuite
{
    private val validRoot: Path =
        Paths.get(getClass.getResource("/skills/valid").toURI)

    test("skills_list renders installed skills") {
        val ctx = context(SkillStore(validRoot))
        val output = SkillsList.execute((), ctx)
        val result = SkillsList.render(output, ctx)

        assert(result.status == ToolStatus.Ok)
        assert(result.body.exists(_.asInstanceOf[agentica.tools.ToolBody.Inline].text.contains("financial-analysis")))
    }

    test("skills_list rejects arguments") {
        assert(SkillsList.validate(Map("x" -> "y")).isLeft)
    }

    test("skills_read loads SKILL.md by default") {
        val ctx = context(SkillStore(validRoot))
        val input = SkillsRead.validate(Map("name" -> "meeting-notes")).toOption.get
        val result = SkillsRead.render(SkillsRead.execute(input, ctx), ctx)

        assert(result.status == ToolStatus.Ok)
        assert(result.metadata("skill") == "meeting-notes")
        assert(result.metadata("path") == "SKILL.md")
    }

    test("skills_read loads referenced files") {
        val ctx = context(SkillStore(validRoot))
        val input = SkillsRead.validate(Map("name" -> "financial-analysis", "path" -> "references/checklist.md")).toOption.get
        val result = SkillsRead.render(SkillsRead.execute(input, ctx), ctx)

        assert(result.status == ToolStatus.Ok)
        assert(result.metadata("path") == "references/checklist.md")
    }

    test("skills_read reports missing skills and path escapes") {
        val ctx = context(SkillStore(validRoot))
        val missing = SkillsRead.validate(Map("name" -> "missing")).toOption.get
        assert(SkillsRead.render(SkillsRead.execute(missing, ctx), ctx).status.isInstanceOf[ToolStatus.Err])

        val escaped = SkillsRead.validate(Map("name" -> "meeting-notes", "path" -> "../financial-analysis/SKILL.md")).toOption.get
        val escapedResult = SkillsRead.render(SkillsRead.execute(escaped, ctx), ctx)
        assert(escapedResult.status.isInstanceOf[ToolStatus.Err])
    }

    test("skills_read requires a name") {
        assert(SkillsRead.validate(Map.empty).isLeft)
    }

    /**
     *  Builds a minimal execution context for skill tools.
     *  @param store  Skill store.
     *  @return       Execution context.
     */
    private def context(store: SkillStore): ExecutionContext =
        ExecutionContext(
            session = Session("s1", "Test", "", "", "test-model", None),
            traceId = "trace-1",
            onEvent = _ => (),
            permissions = PermissionServices(ScopeStore.Empty, null),
            data = DataServices(
                scratchpad  = SessionScratchpad(),
                memoryStore = MemoryStore.Empty,
                skills      = store
            ),
            models = ModelProviders(null, None)
        )
}
