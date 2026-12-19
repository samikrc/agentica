package agentica.skills

/**
 *  Failure kinds returned by skill parsing and lookup.
 */
enum SkillFailureKind
{
    /** The requested skill or resource does not exist. */
    case NotFound

    /** The skill or resource is malformed or violates the specification. */
    case Invalid

    /** A resource path escaped the skill root. */
    case PathEscaped

    /** The skill or resource exceeds a size limit. */
    case TooLarge

    /** An unexpected I/O error occurred. */
    case Io
}

/**
 *  Structured skill failure.
 *  @param kind     Failure category.
 *  @param message  Human-readable description.
 */
case class SkillFailure(kind: SkillFailureKind, message: String)

/**
 *  Metadata parsed from one `SKILL.md` frontmatter block.
 *  @param name           Skill identifier.
 *  @param description    What the skill does and when to use it.
 *  @param license        Optional license name or reference.
 *  @param compatibility  Optional environment requirements.
 *  @param metadata       Optional string metadata.
 *  @param allowedTools   Optional experimental pre-approved tool names.
 *  @param sourceId       Identifier of the skill source that owns this skill.
 */
case class SkillMetadata(
    name:          String,
    description:   String,
    license:       Option[String],
    compatibility: Option[String],
    metadata:      Map[String, String],
    allowedTools:  List[String],
    sourceId:      String
)

/**
 *  Parsed skill document.
 *  @param metadata  Skill frontmatter.
 *  @param body      Markdown instructions.
 */
case class SkillDocument(metadata: SkillMetadata, body: String)

/**
 *  One readable skill file.
 *  @param skill      Owning skill metadata.
 *  @param path       Skill-relative path.
 *  @param text       File content.
 *  @param sizeBytes  File size.
 */
case class SkillContent(skill: SkillMetadata, path: String, text: String, sizeBytes: Long)
