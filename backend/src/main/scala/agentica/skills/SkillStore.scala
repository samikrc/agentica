package agentica.skills

import agentica.observability.TraceLogger

import java.nio.file.Path
import scala.collection.mutable

/**
 *  Discovers and reads Agent Skills from ordered sources.
 *  Earlier sources take precedence when two sources expose the same skill name.
 *  @param sources  Skill sources in precedence order.
 */
class SkillStore(sources: List[SkillSource])
{
    /** Maximum prompt-index characters before truncation. */
    private val MaxIndexChars: Int = 8000

    /**
     *  Returns all valid skills in deterministic name order.
     *  @return  Valid skill metadata.
     */
    def list(): List[SkillMetadata] =
    {
        val seen = mutable.LinkedHashMap.empty[String, SkillMetadata]
        sources.foreach { source =>
            source.list().foreach { skill =>
                if (seen.contains(skill.name)) {
                    TraceLogger.warn("-", "skills_duplicate_name", Map(
                        "name"   -> skill.name,
                        "source" -> source.id
                    ))
                }
                else seen.put(skill.name, skill)
            }
        }
        seen.values.toList
    }

    /**
     *  Finds one skill by name.
     *  @param name  Skill name.
     *  @return      Matching metadata.
     */
    def find(name: String): Option[SkillMetadata] =
        list().find(_.name == name)

    /**
     *  Reads one skill file.
     *  @param name  Skill name.
     *  @param path  Skill-relative path, defaulting to `SKILL.md`.
     *  @return      File content or a structured failure.
     */
    def read(name: String, path: String = "SKILL.md"): Either[SkillFailure, SkillContent] =
    {
        find(name) match
        {
            case None => Left(SkillFailure(SkillFailureKind.NotFound, s"Skill not found: $name"))
            case Some(skill) =>
                sources.find(_.id == skill.sourceId) match
                {
                    case None => Left(SkillFailure(SkillFailureKind.Io, s"Skill source not found: ${skill.sourceId}"))
                    case Some(source) => source.read(skill, path)
                }
        }
    }

    /**
     *  Builds the system-prompt skill index.
     *  @return  Index text, or a no-skills notice.
     */
    def index(): String =
    {
        val skills = list()
        if (skills.isEmpty) "No skills installed."
        else
        {
            val lines = skills.map(skill => s"- ${skill.name}: ${skill.description.replaceAll("\\s+", " ")}")
            val text  = lines.mkString("\n")
            if (text.length <= MaxIndexChars) text
            else text.take(MaxIndexChars) + "\n- More skills are available; use skills_list."
        }
    }
}

/** Factory helpers for [[SkillStore]]. */
object SkillStore
{
    /** Store with no skill sources. */
    val empty: SkillStore = new SkillStore(Nil)

    /**
     *  Creates a store over one filesystem root.
     *  @param root  Skills directory.
     *  @return      Store rooted at `root`.
     */
    def apply(root: Path): SkillStore =
        new SkillStore(List(new FilesystemSkillSource(root)))

    /**
     *  Creates a store over ordered sources.
     *  @param sources  Skill sources in precedence order.
     *  @return         Composite store.
     */
    def apply(sources: SkillSource*): SkillStore =
        new SkillStore(sources.toList)
}
