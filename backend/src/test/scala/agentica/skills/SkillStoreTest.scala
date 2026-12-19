package agentica.skills

import org.scalatest.funsuite.AnyFunSuite

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

/** Unit tests for Agent Skills parsing, discovery, and resource reads. */
class SkillStoreTest extends AnyFunSuite
{
    private val validRoot: Path =
        Paths.get(getClass.getResource("/skills/valid").toURI)

    private val invalidRoot: Path =
        Paths.get(getClass.getResource("/skills/invalid").toURI)

    test("discovers valid skills in deterministic order") {
        val store = SkillStore(validRoot)
        val names = store.list().map(_.name)
        assert(names == List("financial-analysis", "meeting-notes", "report-writer", "with-script"))
    }

    test("parses optional metadata and allowed tools") {
        val store = SkillStore(validRoot)
        val financial = store.find("financial-analysis").get
        assert(financial.license.contains("Apache-2.0"))
        assert(financial.metadata("author") == "agentica-tests")
        assert(financial.metadata("version") == "1.0")

        val scripted = store.find("with-script").get
        assert(scripted.allowedTools == List("files_read", "files_search"))
    }

    test("builds a prompt index") {
        val index = SkillStore(validRoot).index()
        assert(index.contains("financial-analysis:"))
        assert(index.contains("meeting-notes:"))
        assert(index.contains("report-writer:"))
    }

    test("reads SKILL.md and referenced resources") {
        val store = SkillStore(validRoot)
        val body = store.read("financial-analysis").toOption.get
        assert(body.path == "SKILL.md")
        assert(body.text.contains("Financial Analysis"))

        val checklist = store.read("financial-analysis", "references/checklist.md").toOption.get
        assert(checklist.text.contains("Revenue growth"))

        val template = store.read("report-writer", "assets/template.md").toOption.get
        assert(template.text.contains("Executive summary"))

        val script = store.read("with-script", "scripts/check.sh").toOption.get
        assert(script.text.contains("never be executed"))
    }

    test("rejects missing skills and resources") {
        val store = SkillStore(validRoot)
        assert(store.read("missing").left.toOption.exists(_.kind == SkillFailureKind.NotFound))
        assert(store.read("meeting-notes", "references/missing.md").left.toOption.exists(_.kind == SkillFailureKind.NotFound))
    }

    test("rejects absolute and escaping paths") {
        val store = SkillStore(validRoot)
        assert(store.read("financial-analysis", "/etc/passwd").left.toOption.exists(_.kind == SkillFailureKind.PathEscaped))
        assert(store.read("financial-analysis", "../meeting-notes/SKILL.md").left.toOption.exists(_.kind == SkillFailureKind.PathEscaped))
    }

    test("skips invalid skills without failing discovery") {
        val store = SkillStore(invalidRoot)
        assert(store.list().isEmpty)
    }

    test("discovers and reads bundled classpath skills") {
        val store = SkillStore(new ClasspathSkillSource())
        assert(store.list().map(_.name) == List("skill-creator", "meeting-notes"))
        assert(store.read("meeting-notes").toOption.get.text.contains("Meeting Notes"))
        assert(store.read("skill-creator", "LICENSE.txt").toOption.get.text.contains("Apache License"))
        assert(store.read("meeting-notes", "../skill-creator/SKILL.md").left.toOption.exists(_.kind == SkillFailureKind.PathEscaped))
    }

    test("user skills take precedence over bundled skills") {
        val userRoot = Files.createTempDirectory("agentica-user-skills")
        try
        {
            val skillDir = userRoot.resolve("meeting-notes")
            Files.createDirectories(skillDir)
            Files.writeString(
                skillDir.resolve("SKILL.md"),
                """---
                  |name: meeting-notes
                  |description: User override for the bundled meeting notes skill.
                  |---
                  |
                  |# User Override
                  |""".stripMargin,
                StandardCharsets.UTF_8
            )
            val store = SkillStore(
                new FilesystemSkillSource(userRoot, "user"),
                new ClasspathSkillSource()
            )
            assert(store.find("meeting-notes").exists(_.description == "User override for the bundled meeting notes skill."))
        }
        finally deleteRecursively(userRoot)
    }

    test("empty store has no skills") {
        assert(SkillStore.empty.list().isEmpty)
        assert(SkillStore.empty.index() == "No skills installed.")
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
