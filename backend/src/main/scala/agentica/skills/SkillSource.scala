package agentica.skills

import agentica.observability.TraceLogger

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

/**
 *  One discoverable source of Agent Skills.
 */
trait SkillSource
{
    /**
     *  Stable source identifier used in [[SkillMetadata]].
     *  @return  Source identifier.
     */
    def id: String

    /**
     *  Lists valid skills from this source.
     *  @return  Skill metadata.
     */
    def list(): List[SkillMetadata]

    /**
     *  Reads one resource from a skill owned by this source.
     *  @param skill  Skill metadata.
     *  @param path   Skill-relative resource path.
     *  @return       File content or a structured failure.
     */
    def read(skill: SkillMetadata, path: String): Either[SkillFailure, SkillContent]
}

/**
 *  Skills stored as directories on the filesystem.
 *  @param root  Skills root directory.
 *  @param id    Source identifier.
 */
class FilesystemSkillSource(root: Path, override val id: String = "filesystem") extends SkillSource
{
    /**
     *  Lists valid skills under [[root]].
     *  @return  Skill metadata.
     */
    override def list(): List[SkillMetadata] =
    {
        if (!Files.isDirectory(root)) Nil
        else
        {
            try
            {
                Using.resource(Files.newDirectoryStream(root)) { entries =>
                    entries.asScala.toList
                        .filter(path => Files.isDirectory(path) && !Files.isSymbolicLink(path))
                        .sortBy(path => path.getFileName.toString)
                        .flatMap(parseDirectory)
                }
            }
            catch
            {
                case NonFatal(error) =>
                    TraceLogger.warn("-", "skills_discovery_failed", Map(
                        "root"  -> root.toString,
                        "error" -> Option(error.getMessage).getOrElse(error.getClass.getSimpleName)
                    ))
                    Nil
            }
        }
    }

    /**
     *  Reads one resource from a filesystem skill.
     *  @param skill  Skill metadata.
     *  @param path   Skill-relative path.
     *  @return       File content or a structured failure.
     */
    override def read(skill: SkillMetadata, path: String): Either[SkillFailure, SkillContent] =
    {
        val relative = Option(path).map(_.trim).filter(_.nonEmpty).getOrElse("SKILL.md")
        val relativePath = Paths.get(relative)
        val skillRoot = root.resolve(skill.name).toAbsolutePath.normalize()
        if (relativePath.isAbsolute) {
            Left(SkillFailure(SkillFailureKind.PathEscaped, s"Skill path must be relative: $relative"))
        }
        else
        {
            val candidate = skillRoot.resolve(relativePath).normalize()
            if (!candidate.startsWith(skillRoot)) {
                Left(SkillFailure(SkillFailureKind.PathEscaped, s"Skill path escapes its root: $relative"))
            }
            else if (!Files.isRegularFile(candidate) || Files.isSymbolicLink(candidate)) {
                Left(SkillFailure(SkillFailureKind.NotFound, s"Skill resource not found: $relative"))
            }
            else
            {
                try
                {
                    val realRoot = skillRoot.toRealPath()
                    val realFile = candidate.toRealPath()
                    if (!realFile.startsWith(realRoot)) {
                        Left(SkillFailure(SkillFailureKind.PathEscaped, s"Skill path escapes its root: $relative"))
                    }
                    else
                    {
                        val size = Files.size(realFile)
                        if (size > SkillSource.MaxResourceBytes) {
                            Left(SkillFailure(SkillFailureKind.TooLarge, s"Skill resource exceeds ${SkillSource.MaxResourceBytes} bytes"))
                        }
                        else
                        {
                            Right(SkillContent(
                                skill     = skill,
                                path      = relative,
                                text      = Files.readString(realFile, StandardCharsets.UTF_8),
                                sizeBytes = size
                            ))
                        }
                    }
                }
                catch
                {
                    case NonFatal(error) =>
                        Left(SkillFailure(SkillFailureKind.Io, s"Could not read skill resource: ${error.getMessage}"))
                }
            }
        }
    }

    /**
     *  Parses one candidate skill directory, logging invalid entries.
     *  @param directory  Candidate directory.
     *  @return           Parsed metadata when valid.
     */
    private def parseDirectory(directory: Path): Option[SkillMetadata] =
        SkillParser.parse(directory, id) match
        {
            case Right(document) => Some(document.metadata)
            case Left(error) =>
                TraceLogger.warn("-", "skill_skipped", Map(
                    "path"  -> directory.toString,
                    "error" -> error.message
                ))
                None
        }
}

/**
 *  Skills packaged as classpath resources.
 *  The index file lists one skill name per line.
 *  @param resourceRoot  Classpath root containing skill directories.
 *  @param indexResource Classpath index file.
 *  @param id            Source identifier.
 */
class ClasspathSkillSource(
    resourceRoot: String = "skills",
    indexResource: String = "skills/index.txt",
    override val id: String = "bundled"
) extends SkillSource
{
    /**
     *  Lists skills named by the classpath index.
     *  @return  Skill metadata.
     */
    override def list(): List[SkillMetadata] =
    {
        readResource(indexResource) match
        {
            case None =>
                TraceLogger.warn("-", "bundled_skills_index_missing", Map("resource" -> indexResource))
                Nil
            case Some(index) =>
                index.replace("\r\n", "\n").linesIterator
                    .map(_.trim)
                    .filter(line => line.nonEmpty && !line.startsWith("#"))
                    .toList
                    .flatMap(loadSkill)
        }
    }

    /**
     *  Reads one resource from a classpath skill.
     *  @param skill  Skill metadata.
     *  @param path   Skill-relative path.
     *  @return       File content or a structured failure.
     */
    override def read(skill: SkillMetadata, path: String): Either[SkillFailure, SkillContent] =
    {
        val relative = Option(path).map(_.trim).filter(_.nonEmpty).getOrElse("SKILL.md")
        val relativePath = Paths.get(relative)
        val normalized = relative.replace('\\', '/')
        if (relativePath.isAbsolute || normalized.startsWith("/") || normalized.split('/').contains("..")) {
            Left(SkillFailure(SkillFailureKind.PathEscaped, s"Skill path escapes its root: $relative"))
        }
        else
        {
            val resource = s"$resourceRoot/${skill.name}/$normalized"
            readResource(resource) match
            {
                case None => Left(SkillFailure(SkillFailureKind.NotFound, s"Skill resource not found: $relative"))
                case Some(text) =>
                    val size = text.getBytes(StandardCharsets.UTF_8).length.toLong
                    if (size > SkillSource.MaxResourceBytes) {
                        Left(SkillFailure(SkillFailureKind.TooLarge, s"Skill resource exceeds ${SkillSource.MaxResourceBytes} bytes"))
                    }
                    else Right(SkillContent(skill, relative, text, size))
            }
        }
    }

    /**
     *  Loads one indexed classpath skill.
     *  @param name  Skill name.
     *  @return      Parsed metadata when valid.
     */
    private def loadSkill(name: String): Option[SkillMetadata] =
        readResource(s"$resourceRoot/$name/SKILL.md") match
        {
            case None =>
                TraceLogger.warn("-", "bundled_skill_missing", Map("name" -> name))
                None
            case Some(text) =>
                SkillParser.parseText(name, text, id) match
                {
                    case Right(document) => Some(document.metadata)
                    case Left(error) =>
                        TraceLogger.warn("-", "bundled_skill_skipped", Map(
                            "name"  -> name,
                            "error" -> error.message
                        ))
                        None
                }
        }

    /**
     *  Reads a classpath resource as UTF-8 text.
     *  @param resource  Absolute classpath resource path.
     *  @return          Resource text, or `None` when absent.
     */
    private def readResource(resource: String): Option[String] =
    {
        val stream = Option(getClass.getClassLoader.getResourceAsStream(resource))
        stream.map { input =>
            try new String(input.readAllBytes(), StandardCharsets.UTF_8)
            finally input.close()
        }
    }
}

/** Shared skill-source limits. */
object SkillSource
{
    /** Maximum accepted size for one skill resource. */
    val MaxResourceBytes: Long = 1024L * 1024L
}
