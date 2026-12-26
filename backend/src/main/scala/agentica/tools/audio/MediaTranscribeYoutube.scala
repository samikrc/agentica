package agentica.tools.audio

import agentica.agent.AgentEvent
import agentica.audio.{AudioFailure, AudioLimits, AudioSetupJobManager, AudioTranscribeOptions, AudioTranscriptionService, ResolvedAudioTools, YtDlpManager}
import agentica.permissions.PermissionTargetKind
import agentica.tools.web.{DomainTrust, TrancoPopularDomains}
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ExecutionContext, PermissionTarget, Tool}
import java.net.URI
import java.nio.file.Files
import java.util.Locale
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 *  Validated input for `media_transcribe_youtube`.
 *  @param url        Validated YouTube URL.
 *  @param language   Whisper language code or `auto`.
 *  @param translate  Whether to translate to English.
 *  @param cleanup    Whether to run LLM cleanup/translation.
 *  @param timestamps Whether to include timestamps in formatted output.
 */
case class MediaTranscribeYoutubeInput(
    url:        String,
    language:   String,
    translate:  Boolean,
    cleanup:    Boolean,
    timestamps: Boolean
)

/**
 *  Implements `media_transcribe_youtube` using yt-dlp and the local audio pipeline.
 *  @param service  Transcription service; injectable for tests.
 *  @param ytDlp    YouTube audio downloader; injectable for tests.
 *  @param setup    Dependency setup resolver; injectable for tests.
 */
class MediaTranscribeYoutube(
    service: AudioTranscriptionService = new AudioTranscriptionService(),
    ytDlp:   YtDlpManager = new YtDlpManager(),
    setup:   (String, Set[String], ExecutionContext) => Either[AudioFailure, ResolvedAudioTools] =
        (toolName, needs, ctx) => AudioSetupJobManager.ensureReady(toolName, needs, ctx)
) extends Tool[MediaTranscribeYoutubeInput, AudioToolOutput]
{
    val name: String = "media_transcribe_youtube"

    private val allowedHosts = Set(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "youtu.be",
        "music.youtube.com"
    )

    val schema: CommandSchema = CommandSchema(
        fullName = name,
        summary = "Download a YouTube video's audio and transcribe it to text; supports Hinglish-to-English translation",
        args = List(
            ArgSpec("url", "YouTube video URL", required = true),
            ArgSpec("language", "Whisper language code or auto (use hi + translate=true for Hinglish)", required = false, default = Some("auto")),
            ArgSpec("translate", "Translate the transcript to English (maps to whisper-cli -tr)", required = false, default = Some("false")),
            ArgSpec("cleanup", "Run optional LLM cleanup/translation after transcription", required = false, default = Some("false")),
            ArgSpec("timestamps", "Include [mm:ss] timestamps in formatted output", required = false, default = Some("false"))
        ),
        example = "media_transcribe_youtube url=\"https://www.youtube.com/watch?v=...\" language=hi translate=true cleanup=true"
    )

    /**
     *  Validates YouTube transcription arguments.
     *  @param args  Raw native-call arguments.
     *  @return      Validated input or an argument error.
     */
    def validate(args: Map[String, String]): Either[ArgError, MediaTranscribeYoutubeInput] =
    {
        val rawUrl = args.getOrElse("url", "")
        val validated = validateUrl(rawUrl) match
        {
            case Left(error) => return Left(ArgError(error.message, Some("url")))
            case Right(value) => value
        }
        val language = args.get("language").map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("auto")
        if (!language.matches("[a-z]{2,3}(-[a-z0-9]+)?") && language != "auto")
            return Left(ArgError("language must be a Whisper language code or auto", Some("language")))
        for
            translate <- parseBool(args, "translate")
            cleanup <- parseBool(args, "cleanup")
            timestamps <- parseBool(args, "timestamps")
        yield MediaTranscribeYoutubeInput(validated, language, translate, cleanup, timestamps)
    }


    /**
     *  Validates a YouTube URL against the host allowlist.
     *  @param raw  Raw URL string.
     *  @return     Trimmed URL or a structured validation failure.
     */
    private def validateUrl(raw: String): Either[AudioFailure, String] =
    {
        val trimmed = Option(raw).map(_.trim).getOrElse("")
        if (trimmed.isEmpty) return Left(AudioFailure("invalid_args", "Missing required argument: url"))
        try
        {
            val uri = URI.create(trimmed)
            val scheme = Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
            val host = Option(uri.getHost).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
            if (scheme != "http" && scheme != "https")
                Left(AudioFailure("invalid_args", "YouTube URL must use http or https"))
            else if (uri.getUserInfo != null)
                Left(AudioFailure("invalid_args", "YouTube URL must not contain embedded credentials"))
            else if (!allowedHosts.contains(host))
                Left(AudioFailure("invalid_args", s"Unsupported YouTube host: ${if (host.nonEmpty) host else "(none)"}"))
            else Right(trimmed)
        }
        catch
        {
            case _: Exception => Left(AudioFailure("invalid_args", "Invalid YouTube URL"))
        }
    }

    /**
     *  Declares the first-seen YouTube domain permission target.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Domain target when the host is not trusted, otherwise `None`.
     */
    override def permissionTarget(input: MediaTranscribeYoutubeInput, ctx: ExecutionContext): Option[PermissionTarget] =
    {
        Try(URI.create(input.url)).toOption.flatMap { uri =>
            val scheme = Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("https")
            val host = DomainTrust.canonicalHost(Option(uri.getHost).getOrElse(""))
            val config = ctx.runtimeSettings.webFetch
            val trusted = config.researchMode ||
                config.userNamedDomains.contains(host) ||
                DomainTrust.matchesConfigured(host, config.trustedDomains) ||
                (config.trustPopularDomains && TrancoPopularDomains.isPopular(host))
            if (trusted) None
            else Some(PermissionTarget(
                grantKey = s"$scheme://$host/",
                displayPath = Some(host),
                defaultPrefix = Some(s"$scheme://$host/"),
                kind = PermissionTargetKind.Domain,
                fullURL = Some(uri.toString)
            ))
        }
    }

    /**
     *  Downloads and transcribes a YouTube video.
     *  @param input  Validated input.
     *  @param ctx    Runtime execution context.
     *  @return       Transcript output or structured failure.
     */
    def execute(input: MediaTranscribeYoutubeInput, ctx: ExecutionContext): AudioToolOutput =
    {
        setup(name, Set("whisper-cli", "ffmpeg", "model", "yt-dlp"), ctx) match
        {
            case Left(error) => AudioToolOutput(input.url, "", error = Some(error))
            case Right(tools) =>
                tools.ytDlpPath match
                {
                    case None => AudioToolOutput(input.url, "", error = Some(AudioFailure("setup_required", "yt-dlp is required for YouTube transcription")))
                    case Some(ytDlpPath) =>
                        ytDlp.probeDurationSeconds(ytDlpPath, input.url, ctx.cancelFlag) match
                        {
                            case None =>
                                return AudioToolOutput(input.url, "", error = Some(AudioFailure(
                                    "duration_unknown",
                                    "Could not determine YouTube video duration; refusing to download audio without a duration bound",
                                    List("Try a different YouTube URL or download the audio locally and use docs_transcribe_audio.")
                                )))
                            case Some(duration) =>
                                AudioLimits.durationFailure(duration) match
                                {
                                    case Some(error) => return AudioToolOutput(input.url, "", error = Some(error))
                                    case None => ()
                                }
                        }
                        val tempDir = Files.createTempDirectory("agentica-youtube-")
                        try
                        {
                            val options = AudioTranscribeOptions(input.language, input.translate, input.cleanup, input.timestamps)
                            val settings = ctx.runtimeSettings.audio
                            ytDlp.downloadAudio(
                                ytDlpPath,
                                input.url,
                                tempDir,
                                (message, current, total) => ctx.onEvent(AgentEvent.ToolProgress(name, message, current, total)),
                                ctx.cancelFlag,
                                Some(tools.ffmpegPath)
                            ) match
                            {
                                case Left(error) => AudioToolOutput(input.url, "", error = Some(error))
                                case Right(audioPath) =>
                                    consumeDomainGrant(input.url, ctx)
                                    service.transcribe(
                                        audioPath,
                                        tools,
                                        options,
                                        useGPU = settings.useGPU,
                                        threads = settings.threads,
                                        maxContext = settings.maxContext,
                                        onProgress = (message, current, total) => ctx.onEvent(AgentEvent.ToolProgress(name, message, current, total)),
                                        cancelFlag = ctx.cancelFlag
                                    ) match
                                    {
                                        case Left(error) => AudioToolOutput(input.url, "", error = Some(error))
                                        case Right(transcript) =>
                                            AudioToolRenderer.finalizeTranscript(transcript, options, ctx, name, input.url, untrusted = true)
                                    }
                            }
                        }
                        finally deleteRecursively(tempDir)
                }
        }
    }

    /**
     *  Renders YouTube transcription output.
     *  @param output  Raw tool output.
     *  @param ctx     Runtime execution context.
     *  @return        Rendered tool result.
     */
    def render(output: AudioToolOutput, ctx: ExecutionContext): agentica.tools.ToolResult =
        AudioToolRenderer.render(output, name, ctx)

    /**
     *  Consumes a once-scoped domain grant after a successful YouTube download.
     *  @param url  Source URL.
     *  @param ctx  Runtime execution context.
     */
    private def consumeDomainGrant(url: String, ctx: ExecutionContext): Unit =
    {
        Try(URI.create(url)).toOption.foreach { uri =>
            val scheme = Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("https")
            val host = DomainTrust.canonicalHost(Option(uri.getHost).getOrElse(""))
            ctx.permissions.scopeStore.consumeOnce(ctx.session.id, name, s"$scheme://$host/")
        }
    }

    /**
     *  Parses a boolean argument.
     *  @param args  Raw argument map.
     *  @param key   Argument name.
     *  @return      Parsed boolean or argument error.
     */
    private def parseBool(args: Map[String, String], key: String): Either[ArgError, Boolean] =
        args.get(key).map(_.trim.toLowerCase) match
        {
            case None | Some("") | Some("false") | Some("0") | Some("no") => Right(false)
            case Some("true") | Some("1") | Some("yes") => Right(true)
            case Some(other) => Left(ArgError(s"$key must be true or false, got: $other", Some(key)))
        }

    /**
     *  Recursively deletes a temporary directory.
     *  @param path  Directory path.
     */
    private def deleteRecursively(path: java.nio.file.Path): Unit =
    {
        if (Files.exists(path))
        {
            try
            {
                val stream = Files.walk(path)
                try stream.iterator().asScala.toList.sortBy(_.getNameCount).reverse.foreach(p => Try(Files.deleteIfExists(p)))
                finally stream.close()
            }
            catch case _: Exception => ()
        }
    }
}
