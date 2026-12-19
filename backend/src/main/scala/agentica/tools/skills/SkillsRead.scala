package agentica.tools.skills

import agentica.skills.{SkillContent, SkillFailure, SkillFailureKind}
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ErrorCode, ExecutionContext, ToolBody, ToolResult, ToolStatus}
import agentica.tools.Tool
import scala.collection.immutable.ListMap

/**
 *  Validated input for [[SkillsRead]].
 *  @param name  Skill name.
 *  @param path  Skill-relative resource path.
 */
case class SkillsReadInput(name: String, path: String)

/**
 *  Raw output of [[SkillsRead.execute]].
 *  @param content  Loaded skill resource.
 *  @param failure  Structured failure when the resource could not be loaded.
 */
case class SkillsReadOutput(content: Option[SkillContent], failure: Option[SkillFailure])

/**
 *  Implements `skills_read`.
 */
object SkillsRead extends Tool[SkillsReadInput, SkillsReadOutput]
{
    /** Canonical tool name. */
    val name: String = "skills_read"

    /** Argument schema for help generation and system-prompt tool index. */
    val schema: CommandSchema = CommandSchema(
        fullName = "skills_read",
        summary  = "Read a skill's SKILL.md or one of its referenced files",
        args     = List(
            ArgSpec("name", "Skill name from the skill index", required = true),
            ArgSpec("path", "Skill-relative file path", required = false, default = Some("SKILL.md"))
        ),
        example  = """skills_read name="meeting-notes""""
    )

    /**
     *  Validates the skill name and optional path.
     *  @param args  Raw key-value argument map.
     *  @return      Validated input or an [[ArgError]].
     */
    def validate(args: Map[String, String]): Either[ArgError, SkillsReadInput] =
        args.get("name").map(_.trim).filter(_.nonEmpty) match
        {
            case None => Left(ArgError("Missing required argument: name", Some("name")))
            case Some(name) =>
                val path = args.get("path").map(_.trim).filter(_.nonEmpty).getOrElse("SKILL.md")
                Right(SkillsReadInput(name, path))
        }

    /**
     *  Reads the requested skill resource.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Skill content or a structured failure.
     */
    def execute(input: SkillsReadInput, ctx: ExecutionContext): SkillsReadOutput =
        ctx.data.skills.read(input.name, input.path) match
        {
            case Right(content) => SkillsReadOutput(Some(content), None)
            case Left(failure)  => SkillsReadOutput(None, Some(failure))
        }

    /**
     *  Renders the skill resource.
     *  @param output  Raw output.
     *  @param ctx     Runtime execution context.
     *  @return        Inline content or a structured error.
     */
    def render(output: SkillsReadOutput, ctx: ExecutionContext): ToolResult =
        output.failure match
        {
            case Some(failure) =>
                ToolResult(status = ToolStatus.Err(
                    code    = errorCode(failure.kind),
                    message = failure.message
                ))
            case None =>
                output.content match
                {
                    case None =>
                        ToolResult(status = ToolStatus.Err(ErrorCode.NotFound, "Skill content was not returned"))
                    case Some(content) =>
                        ToolResult(
                            status = ToolStatus.Ok,
                            metadata = ListMap(
                                "skill" -> content.skill.name,
                                "path"  -> content.path,
                                "chars" -> content.text.length.toString
                            ),
                            body = Some(ToolBody.Inline(content.text))
                        )
                }
        }

    /**
     *  Maps a skill failure to a tool error code.
     *  @param kind  Skill failure kind.
     *  @return      Corresponding [[ErrorCode]].
     */
    private def errorCode(kind: SkillFailureKind): ErrorCode =
        kind match
        {
            case SkillFailureKind.NotFound    => ErrorCode.NotFound
            case SkillFailureKind.PathEscaped => ErrorCode.PathEscaped
            case SkillFailureKind.Invalid     => ErrorCode.InvalidArgs
            case SkillFailureKind.TooLarge    => ErrorCode.InvalidArgs
            case SkillFailureKind.Io          => ErrorCode.InternalError
        }
}
