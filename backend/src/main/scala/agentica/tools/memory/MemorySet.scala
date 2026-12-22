package agentica.tools.memory

import agentica.permissions.PermissionTargetKind
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ErrorCode, ExecutionContext, PermissionTarget, ToolResult, ToolStatus}
import agentica.tools.Tool
import java.security.MessageDigest
import scala.collection.immutable.ListMap

/**
 *  Validated input for [[MemorySet]].
 *  @param key    Entry key to store under.
 *  @param value  String value to persist.
 */
case class MemorySetInput(key: String, value: String)

/**
 *  Raw output of [[MemorySet.execute]].
 *  @param key    Key that was stored.
 *  @param error  Non-empty if execution failed.
 */
case class MemorySetOutput(key: String, error: Option[String])

/**
 *  Implements the `memory_set` command.
 *  Upserts a session-scoped key-value entry into the SQLite `memory_entries` table.
 */
object MemorySet extends Tool[MemorySetInput, MemorySetOutput]
{

    /**
     *  Canonical tool name.
     */
    val name: String = "memory_set"

    /**
     *  Argument schema for help generation and system-prompt tool index.
     */
    val schema: CommandSchema = CommandSchema(
        fullName = "memory_set",
        summary  = "Persist a key-value pair in session memory",
        args     = List(
            ArgSpec("key",   "Unique key to store the value under",     required = true),
            ArgSpec("value", "String value to associate with the key",   required = true)
        ),
        example  = """memory_set key=user_name value="Alice"""
    )

    /**
     *  Validates the `key` and `value` arguments.
     *  @param args  Raw key-value argument map from the tokenizer.
     *  @return      Validated input or an [[ArgError]].
     */
    def validate(args: Map[String, String]): Either[ArgError, MemorySetInput] =
    {
        (args.get("key"), args.get("value")) match
        {
            case (None, _)          => Left(ArgError("Missing required argument: key",   Some("key")))
            case (_, None)          => Left(ArgError("Missing required argument: value", Some("value")))
            case (Some(k), Some(v)) => Right(MemorySetInput(k, v))
        }
    }

    /**
     *  Requires a per-key grant before persisting session memory.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Permission target for this memory key.
     */
    override def permissionTarget(input: MemorySetInput, ctx: ExecutionContext): Option[PermissionTarget] =
        val key = grantKey(input.key)
        Some(PermissionTarget(
            grantKey      = key,
            displayPath   = Some(s"session memory key '${input.key}'"),
            defaultPrefix = Some(key),
            kind          = PermissionTargetKind.MemoryKey
        ))

    /**
     *  Upserts the key-value entry via [[agentica.session.MemoryStore]].
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Raw set output.
     */
    def execute(input: MemorySetInput, ctx: ExecutionContext): MemorySetOutput =
    {
        try
        {
            ctx.data.memoryStore.set(ctx.session.id, input.key, input.value)
            ctx.permissions.scopeStore.consumeOnce(ctx.session.id, name, grantKey(input.key))
            MemorySetOutput(input.key, None)
        }
        catch
        {
            case ex: Exception => MemorySetOutput(input.key, Some(ex.getMessage))
        }
    }

    /**
     *  Builds a collision-resistant grant key for one memory key.
     *  @param key  Memory key.
     *  @return     Hash-based grant key.
     */
    private def grantKey(key: String): String =
    {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        "memory:" + digest.map(byte => "%02x".format(byte & 0xff)).mkString
    }

    /**
     *  Converts raw set output to a [[ToolResult]].
     *  @param output  Raw output from [[execute]].
     *  @param ctx     Runtime execution context for scratchpad storage.
     *  @return        Typed [[ToolResult]] ready for [[agentica.shell.Presentation]].
     */
    def render(output: MemorySetOutput, ctx: ExecutionContext): ToolResult =
    {
        output.error match
        {
            case Some(msg) =>
                ToolResult(status = ToolStatus.Err(code = ErrorCode.InternalError, message = msg))
            case None =>
                ToolResult(
                    status   = ToolStatus.Ok,
                    metadata = ListMap("key" -> output.key)
                )
        }
    }
}
