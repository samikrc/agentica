package agentica.tools.audio

import agentica.audio.{AudioFailure, AudioTranscribeOptions, AudioTranscript, TranscriptUtilities}
import agentica.shell.{Presentation, ScratchEntry, ScratchProvenance}
import agentica.tools.{ErrorCode, ExecutionContext, ToolBody, ToolResult, ToolStatus, UntrustedContent}
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import scala.collection.immutable.ListMap

/**
 *  Shared output of audio transcription tools.
 *  @param source          Source path or URL label.
 *  @param formattedText   Formatted transcript text.
 *  @param transcript      Parsed transcript metadata, when successful.
 *  @param cleanupApplied  Whether LLM cleanup/translation was applied.
 *  @param warnings        Non-fatal warnings.
 *  @param error           Structured failure, when transcription failed.
 *  @param untrusted       Whether the transcript is untrusted web content.
 */
case class AudioToolOutput(
    source:         String,
    formattedText:  String,
    transcript:     Option[AudioTranscript] = None,
    cleanupApplied: Boolean = false,
    warnings:       List[String] = Nil,
    error:          Option[AudioFailure] = None,
    untrusted:      Boolean = false
)

/** Shared rendering for audio transcription tools. */
object AudioToolRenderer
{
    /**
     *  Converts an audio tool output into a standard [[ToolResult]].
     *  @param output    Audio tool output.
     *  @param toolName  Tool name used for metadata and scratchpad naming.
     *  @param ctx       Tool execution context.
     *  @return          Rendered tool result.
     */
    def render(output: AudioToolOutput, toolName: String, ctx: ExecutionContext): ToolResult =
    {
        output.error match
        {
            case Some(error) =>
                ToolResult(status = ToolStatus.Err(
                    code = errorCode(error.code),
                    message = error.message,
                    hints = error.hints
                ))
            case None =>
                val visible = if (output.untrusted)
                    UntrustedContent.mark(output.formattedText, output.source)
                else output.formattedText
                val timestamp = System.currentTimeMillis()
                val hash = MessageDigest.getInstance("SHA-256")
                    .digest(s"$toolName|${output.source}|$timestamp|${System.nanoTime()}".getBytes(StandardCharsets.UTF_8))
                    .map("%02x".format(_)).mkString.take(16)
                val key = s"${toolName}_$hash.md"
                val lineCount = output.formattedText.count(_ == '\n') + 1
                val sizeBytes = output.formattedText.getBytes(StandardCharsets.UTF_8).length.toLong
                val entry = ScratchEntry(
                    content = output.formattedText,
                    sizeBytes = sizeBytes,
                    lineCount = lineCount,
                    sourcePath = key,
                    lastModified = timestamp,
                    storedAt = timestamp,
                    provenance = if (output.untrusted) ScratchProvenance.UntrustedWeb else ScratchProvenance.Trusted
                )
                val ref = ctx.data.scratchpad.store(key, entry)
                val body =
                    if (visible.length <= Presentation.BODY_BUDGET_CHARS) ToolBody.Inline(visible)
                    else ToolBody.ScratchRef(ref, key, sizeBytes, lineCount)
                val base = scala.collection.mutable.ListBuffer[(String, String)](
                    "source"   -> output.source,
                    "stored"   -> ref,
                    "chars"    -> output.formattedText.length.toString,
                    "cleanup"  -> (if (output.cleanupApplied) "applied" else "off")
                )
                output.transcript.foreach { transcript =>
                    transcript.language.foreach(lang => base += ("language" -> lang))
                    if (transcript.durationMs > 0) base += ("duration" -> f"${transcript.durationMs / 1000.0}%.1f s")
                    base += ("segments" -> transcript.segments.size.toString)
                    base += ("model" -> transcript.model)
                }
                if (output.warnings.nonEmpty) base += ("warnings" -> output.warnings.mkString(" | "))
                if (output.untrusted) base += (UntrustedContent.MetadataKey -> "true")
                ToolResult(
                    status = ToolStatus.Ok,
                    metadata = ListMap(base.toSeq*),
                    body = Some(body)
                )
        }
    }

    /**
     *  Formats and optionally cleans/translates a transcript into tool output.
     *  @param transcript  Raw transcript.
     *  @param options     Transcription options.
     *  @param ctx         Tool execution context.
     *  @param toolName    Tool name for token accounting.
     *  @param source      Source path or URL.
     *  @param untrusted   Whether the transcript is untrusted web content.
     *  @return            Audio tool output ready for rendering.
     */
    def finalizeTranscript(
        transcript: AudioTranscript,
        options:    AudioTranscribeOptions,
        ctx:        ExecutionContext,
        toolName:   String,
        source:     String,
        untrusted:  Boolean
    ): AudioToolOutput =
    {
        val formatted = TranscriptUtilities.format(transcript, options.timestamps)
        if (!options.cleanup)
            AudioToolOutput(source, formatted, Some(transcript), cleanupApplied = false, warnings = transcript.warnings, untrusted = untrusted)
        else
        {
            val cleaned = TranscriptUtilities.clean(formatted, options.translate, ctx.models.llm, ctx.tokenAccounting, ctx, toolName)
            AudioToolOutput(
                source = source,
                formattedText = cleaned.text,
                transcript = Some(transcript),
                cleanupApplied = cleaned.applied,
                warnings = transcript.warnings ++ cleaned.warnings,
                untrusted = untrusted
            )
        }
    }

    /**
     *  Maps an audio failure code to a tool error code.
     *  @param code  Audio failure code.
     *  @return      Standard tool error code.
     */
    private def errorCode(code: String): ErrorCode = code match
    {
        case "setup_required"  => ErrorCode.SetupRequired
        case "setup_cancelled" => ErrorCode.SetupCancelled
        case "audio_too_long"  => ErrorCode.AudioTooLong
        case "invalid_args"    => ErrorCode.InvalidArgs
        case "not_found"       => ErrorCode.NotFound
        case "path_escaped"    => ErrorCode.PathEscaped
        case _                 => ErrorCode.InternalError
    }
}
