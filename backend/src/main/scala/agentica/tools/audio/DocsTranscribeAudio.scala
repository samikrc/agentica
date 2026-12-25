package agentica.tools.audio

import agentica.agent.AgentEvent
import agentica.audio.{AudioDependencyManager, AudioFailure, AudioSetupJobManager, AudioTranscribeOptions, AudioTranscriptionService, ResolvedAudioTools}
import agentica.shell.PathSandbox
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ExecutionContext, Tool}
import java.nio.file.{Files, Path, Paths}
import scala.util.Try

/**
 *  Validated input for `docs_transcribe_audio`.
 *  @param path       Workspace-relative audio/video path.
 *  @param language   Whisper language code or `auto`.
 *  @param translate  Whether to translate to English.
 *  @param cleanup    Whether to run LLM cleanup/translation.
 *  @param timestamps Whether to include timestamps in formatted output.
 */
case class DocsTranscribeAudioInput(
    path:       String,
    language:   String,
    translate:  Boolean,
    cleanup:    Boolean,
    timestamps: Boolean
)

/**
 *  Implements `docs_transcribe_audio` for local workspace audio/video files.
 *  @param service  Transcription service; injectable for tests.
 *  @param setup    Dependency setup resolver; injectable for tests.
 */
class DocsTranscribeAudio(
    service: AudioTranscriptionService = new AudioTranscriptionService(),
    setup:   (String, Set[String], ExecutionContext) => Either[AudioFailure, ResolvedAudioTools] =
        (toolName, needs, ctx) => AudioSetupJobManager.ensureReady(toolName, needs, ctx)
) extends Tool[DocsTranscribeAudioInput, AudioToolOutput]
{
    val name: String = "docs_transcribe_audio"

    val schema: CommandSchema = CommandSchema(
        fullName = name,
        summary = "Transcribe a workspace audio/video file to text; supports English and Hinglish-to-English translation",
        args = List(
            ArgSpec("path", "Workspace-relative audio or video file", required = true),
            ArgSpec("language", "Whisper language code or auto (use hi + translate=true for Hinglish)", required = false, default = Some("auto")),
            ArgSpec("translate", "Translate the transcript to English (maps to whisper-cli -tr)", required = false, default = Some("false")),
            ArgSpec("cleanup", "Run optional LLM cleanup/translation after transcription", required = false, default = Some("false")),
            ArgSpec("timestamps", "Include [mm:ss] timestamps in formatted output", required = false, default = Some("false"))
        ),
        example = "docs_transcribe_audio path=audio/interview.mp3 language=hi translate=true cleanup=true"
    )

    /**
     *  Validates audio transcription arguments.
     *  @param args  Raw native-call arguments.
     *  @return      Validated input or an argument error.
     */
    def validate(args: Map[String, String]): Either[ArgError, DocsTranscribeAudioInput] =
    {
        val rawPath = args.get("path").map(_.trim).filter(_.nonEmpty)
        if (rawPath.isEmpty) return Left(ArgError("Missing required argument: path", Some("path")))
        val language = args.get("language").map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("auto")
        if (!language.matches("[a-z]{2,3}(-[a-z0-9]+)?") && language != "auto")
            return Left(ArgError("language must be a Whisper language code or auto", Some("language")))
        for
            translate <- parseBool(args, "translate")
            cleanup <- parseBool(args, "cleanup")
            timestamps <- parseBool(args, "timestamps")
        yield DocsTranscribeAudioInput(rawPath.get, language, translate, cleanup, timestamps)
    }

    /**
     *  Transcribes a workspace audio/video file.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Transcript output or structured failure.
     */
    def execute(input: DocsTranscribeAudioInput, ctx: ExecutionContext): AudioToolOutput =
    {
        val root = ctx.session.rootPath.getOrElse("")
        PathSandbox.resolve(root, input.path) match
        {
            case Left(_) => AudioToolOutput(input.path, "", error = Some(AudioFailure("path_escaped", s"Path escapes workspace: ${input.path}")))
            case Right(resolved) if !Files.isRegularFile(resolved) =>
                AudioToolOutput(input.path, "", error = Some(AudioFailure("not_found", s"File not found: ${input.path}")))
            case Right(resolved) =>
                setup(name, Set("whisper-cli", "ffmpeg", "model"), ctx) match
                {
                    case Left(error) => AudioToolOutput(input.path, "", error = Some(error))
                    case Right(tools) =>
                        val options = AudioTranscribeOptions(input.language, input.translate, input.cleanup, input.timestamps)
                        val settings = ctx.runtimeSettings.audio
                        service.transcribe(
                            resolved,
                            tools,
                            options,
                            useGPU = settings.useGPU,
                            threads = settings.threads,
                            maxContext = settings.maxContext,
                            onProgress = (message, current, total) =>
                                ctx.onEvent(AgentEvent.ToolProgress(name, message, current, total)),
                            cancelFlag = ctx.cancelFlag
                        ) match
                        {
                            case Left(error) => AudioToolOutput(input.path, "", error = Some(error))
                            case Right(transcript) =>
                                AudioToolRenderer.finalizeTranscript(transcript, options, ctx, name, input.path, untrusted = false)
                        }
                }
        }
    }

    /**
     *  Renders audio transcription output.
     *  @param output  Raw tool output.
     *  @param ctx     Runtime execution context.
     *  @return        Rendered tool result.
     */
    def render(output: AudioToolOutput, ctx: ExecutionContext): agentica.tools.ToolResult =
        AudioToolRenderer.render(output, name, ctx)

    /**
     *  Parses a boolean argument.
     *  @param args     Raw argument map.
     *  @param key      Argument name.
     *  @return         Parsed boolean or argument error.
     */
    private def parseBool(args: Map[String, String], key: String): Either[ArgError, Boolean] =
        args.get(key).map(_.trim.toLowerCase) match
        {
            case None | Some("") | Some("false") | Some("0") | Some("no") => Right(false)
            case Some("true") | Some("1") | Some("yes") => Right(true)
            case Some(other) => Left(ArgError(s"$key must be true or false, got: $other", Some(key)))
        }
}
