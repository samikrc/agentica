package agentica.skills

import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.{LoaderOptions, Yaml}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 *  Parses Agent Skills `SKILL.md` files.
 */
object SkillParser
{
    /** Maximum accepted `SKILL.md` size. */
    val MaxSkillBytes: Long = 256L * 1024L

    private val NamePattern = "^[a-z0-9]+(?:-[a-z0-9]+)*$".r

    /**
     *  Reads and parses one skill directory.
     *  @param skillDir  Directory containing `SKILL.md`.
     *  @param sourceId  Identifier of the owning skill source.
     *  @return          Parsed document or a structured failure.
     */
    def parse(skillDir: Path, sourceId: String): Either[SkillFailure, SkillDocument] =
    {
        val path = skillDir.resolve("SKILL.md")
        if (!Files.isRegularFile(path)) {
            Left(SkillFailure(SkillFailureKind.NotFound, s"Missing SKILL.md in ${skillDir.getFileName}"))
        }
        else
        {
            try
            {
                val size = Files.size(path)
                if (size > MaxSkillBytes) {
                    Left(SkillFailure(SkillFailureKind.TooLarge, s"SKILL.md exceeds $MaxSkillBytes bytes"))
                }
                else parseText(skillDir.getFileName.toString, Files.readString(path, StandardCharsets.UTF_8), sourceId)
            }
            catch
            {
                case NonFatal(error) =>
                    Left(SkillFailure(SkillFailureKind.Io, s"Could not read SKILL.md: ${error.getMessage}"))
            }
        }
    }

    /**
     *  Parses skill text for a known directory.
     *  @param expectedName  Expected skill name.
     *  @param text          Full `SKILL.md` content.
     *  @param sourceId      Identifier of the owning skill source.
     *  @return              Parsed document or a structured failure.
     */
    def parseText(expectedName: String, text: String, sourceId: String): Either[SkillFailure, SkillDocument] =
    {
        val normalized = text.replace("\r\n", "\n")
        if (!normalized.startsWith("---\n")) {
            return Left(SkillFailure(SkillFailureKind.Invalid, "SKILL.md must start with YAML frontmatter"))
        }
        val end = normalized.indexOf("\n---\n", 4)
        if (end < 0) {
            return Left(SkillFailure(SkillFailureKind.Invalid, "SKILL.md frontmatter is not closed"))
        }
        val frontmatter = normalized.substring(4, end)
        val body        = normalized.substring(end + 5)
        try
        {
            val options = new LoaderOptions()
            options.setAllowDuplicateKeys(false)
            val yaml = new Yaml(new SafeConstructor(options))
            yaml.load[Any](frontmatter) match
            {
                case map: java.util.Map[?, ?] =>
                    val values = map.asScala.map { case (key, value) => key.toString -> value }.toMap
                    for
                    {
                        name        <- requiredString(values, "name")
                        description <- requiredString(values, "description")
                        _           <- validateName(name, expectedName)
                        _           <- validateDescription(description)
                        license     <- optionalString(values, "license")
                        compatibility <- optionalString(values, "compatibility")
                        _           <- validateCompatibility(compatibility)
                        metadata    <- stringMap(values.get("metadata"))
                        allowed     <- allowedTools(values.get("allowed-tools"))
                    }
                    yield SkillDocument(
                        metadata = SkillMetadata(
                            name          = name,
                            description   = description,
                            license       = license,
                            compatibility = compatibility,
                            metadata      = metadata,
                            allowedTools  = allowed,
                            sourceId      = sourceId
                        ),
                        body = body
                    )
                case _ =>
                    Left(SkillFailure(SkillFailureKind.Invalid, "SKILL.md frontmatter must be a YAML map"))
            }
        }
        catch
        {
            case NonFatal(error) =>
                Left(SkillFailure(SkillFailureKind.Invalid, s"Invalid SKILL.md frontmatter: ${error.getMessage}"))
        }
    }

    /**
     *  Reads one required string field.
     *  @param values  Parsed frontmatter map.
     *  @param key     Field name.
     *  @return        Trimmed value or a structured failure.
     */
    private def requiredString(values: Map[String, Any], key: String): Either[SkillFailure, String] =
        values.get(key) match
        {
            case Some(value) if value != null && value.toString.trim.nonEmpty => Right(value.toString.trim)
            case _ => Left(SkillFailure(SkillFailureKind.Invalid, s"Missing required field: $key"))
        }

    /**
     *  Reads one optional string field.
     *  @param values  Parsed frontmatter map.
     *  @param key     Field name.
     *  @return        Optional trimmed value.
     */
    private def optionalString(values: Map[String, Any], key: String): Either[SkillFailure, Option[String]] =
        values.get(key) match
        {
            case None | Some(null) => Right(None)
            case Some(value)       => Right(Option(value.toString.trim).filter(_.nonEmpty))
        }

    /**
     *  Validates the skill identifier and directory-name match.
     *  @param name          Skill name.
     *  @param expectedName  Expected name from the directory or index.
     *  @return              Unit or a structured failure.
     */
    private def validateName(name: String, expectedName: String): Either[SkillFailure, Unit] =
    {
        if (name.length > 64) {
            Left(SkillFailure(SkillFailureKind.Invalid, "Skill name exceeds 64 characters"))
        }
        else if (NamePattern.findFirstIn(name).isEmpty) {
            Left(SkillFailure(SkillFailureKind.Invalid, s"Invalid skill name: $name"))
        }
        else if (expectedName != name) {
            Left(SkillFailure(SkillFailureKind.Invalid, s"Skill name '$name' does not match expected name '$expectedName'"))
        }
        else Right(())
    }

    /**
     *  Validates the description length.
     *  @param description  Skill description.
     *  @return             Unit or a structured failure.
     */
    private def validateDescription(description: String): Either[SkillFailure, Unit] =
        if (description.length > 1024) {
            Left(SkillFailure(SkillFailureKind.Invalid, "Skill description exceeds 1024 characters"))
        }
        else Right(())

    /**
     *  Validates the optional compatibility length.
     *  @param compatibility  Optional compatibility text.
     *  @return               Unit or a structured failure.
     */
    private def validateCompatibility(compatibility: Option[String]): Either[SkillFailure, Unit] =
        compatibility match
        {
            case Some(value) if value.length > 500 =>
                Left(SkillFailure(SkillFailureKind.Invalid, "Skill compatibility exceeds 500 characters"))
            case _ => Right(())
        }

    /**
     *  Parses the optional metadata map.
     *  @param value  Raw metadata value.
     *  @return       String map or a structured failure.
     */
    private def stringMap(value: Option[Any]): Either[SkillFailure, Map[String, String]] =
        value match
        {
            case None | Some(null) => Right(Map.empty)
            case Some(map: java.util.Map[?, ?]) =>
                Right(map.asScala.map { case (key, item) => key.toString -> Option(item).map(_.toString).getOrElse("") }.toMap)
            case Some(_) => Left(SkillFailure(SkillFailureKind.Invalid, "Skill metadata must be a map"))
        }

    /**
     *  Parses the optional `allowed-tools` field.
     *  @param value  Raw field value.
     *  @return       Tool names or a structured failure.
     */
    private def allowedTools(value: Option[Any]): Either[SkillFailure, List[String]] =
        value match
        {
            case None | Some(null) => Right(Nil)
            case Some(text: String) => Right(text.split("\\s+").toList.filter(_.nonEmpty))
            case Some(list: java.util.List[?]) => Right(list.asScala.toList.map(_.toString))
            case Some(_) => Left(SkillFailure(SkillFailureKind.Invalid, "allowed-tools must be a string or list"))
        }
}
