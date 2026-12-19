package agentica.tools.skills

import agentica.skills.SkillMetadata
import agentica.tools.{ArgError, CommandSchema, ErrorCode, ExecutionContext, ToolBody, ToolResult, ToolStatus}
import agentica.tools.Tool
import scala.collection.immutable.ListMap

/**
 *  Raw output of [[SkillsList.execute]].
 *  @param skills  Installed skills.
 *  @param error   Non-empty when discovery failed unexpectedly.
 */
case class SkillsListOutput(skills: List[SkillMetadata], error: Option[String])

/**
 *  Implements `skills_list`.
 */
object SkillsList extends Tool[Unit, SkillsListOutput]
{
    /** Canonical tool name. */
    val name: String = "skills_list"

    /** Argument schema for help generation and system-prompt tool index. */
    val schema: CommandSchema = CommandSchema(
        fullName = "skills_list",
        summary  = "List installed Agent Skills and their descriptions",
        args     = Nil,
        example  = "skills_list"
    )

    /**
     *  Validates the empty argument map.
     *  @param args  Raw key-value argument map.
     *  @return      Unit or an [[ArgError]].
     */
    def validate(args: Map[String, String]): Either[ArgError, Unit] =
        if (args.isEmpty) Right(())
        else Left(ArgError("skills_list accepts no arguments", hints = List("Call skills_list with no arguments.")))

    /**
     *  Lists installed skills.
     *  @param input  Unit input.
     *  @param ctx    Runtime execution context.
     *  @return       Skill list output.
     */
    def execute(input: Unit, ctx: ExecutionContext): SkillsListOutput =
        try SkillsListOutput(ctx.data.skills.list(), None)
        catch
        {
            case error: Exception => SkillsListOutput(Nil, Some(error.getMessage))
        }

    /**
     *  Renders the skill list.
     *  @param output  Raw output.
     *  @param ctx     Runtime execution context.
     *  @return        Inline list or a structured error.
     */
    def render(output: SkillsListOutput, ctx: ExecutionContext): ToolResult =
        output.error match
        {
            case Some(message) =>
                ToolResult(status = ToolStatus.Err(ErrorCode.InternalError, message))
            case None if output.skills.isEmpty =>
                ToolResult(
                    status   = ToolStatus.Ok,
                    metadata = ListMap("skills" -> "0"),
                    body     = Some(ToolBody.Inline("No skills installed."))
                )
            case None =>
                val text = output.skills
                    .map(skill => s"${skill.name} — ${skill.description}")
                    .mkString("\n")
                ToolResult(
                    status   = ToolStatus.Ok,
                    metadata = ListMap("skills" -> output.skills.size.toString),
                    body     = Some(ToolBody.Inline(text))
                )
        }
}
