package agentica.audio

import agentica.llm.{LLMProvider, LLMRequestOptions}
import agentica.observability.{LLMCallUsage, TokenAccounting}
import agentica.session.{Message, MessageRole}
import agentica.tools.ExecutionContext
import scala.util.control.NonFatal

/**
 *  Result of an optional LLM transcript cleanup/translation pass.
 *  @param text      Cleaned transcript text.
 *  @param applied   Whether LLM cleanup completed for all chunks.
 *  @param warnings  Non-fatal cleanup warnings.
 */
case class TranscriptCleanupResult(text: String, applied: Boolean, warnings: List[String] = Nil)

/** Deterministic transcript formatting and optional LLM cleanup/translation utilities. */
object TranscriptUtilities
{
    private val MaxChunkChars = 3000

    private val TranslatePrompt =
        "You are a transcript cleanup and translation assistant. Translate all Hindi/Hinglish content " +
            "into English while preserving names, technical terms, numbers, and meaning. Clean punctuation " +
            "and paragraphing. Do not summarize, omit, or add information. Output only the final transcript text."

    private val CleanupPrompt =
        "You are a transcript cleanup assistant. Clean punctuation, capitalization, filler words, and " +
            "paragraphing while preserving meaning, names, numbers, and technical terms. Do not summarize, " +
            "omit, or add information. Output only the cleaned transcript text."

    /**
     *  Cleans or translates a transcript through the configured LLM provider.
     *  @param formatted       Deterministically formatted transcript.
     *  @param translate       Whether to translate Hindi/Hinglish to English.
     *  @param provider        LLM provider to use.
     *  @param tokenAccounting Optional token accounting sink.
     *  @param ctx             Tool execution context.
     *  @param toolName        Tool name recorded with token usage.
     *  @return                Cleaned text and non-fatal warnings.
     */
    def clean(
        formatted:       String,
        translate:       Boolean,
        provider:        LLMProvider,
        tokenAccounting: Option[TokenAccounting],
        ctx:             ExecutionContext,
        toolName:        String
    ): TranscriptCleanupResult =
    {
        if (formatted.trim.isEmpty) return TranscriptCleanupResult(formatted, applied = true)
        if (formatted.length > AudioLimits.MaxCleanupChars)
            return TranscriptCleanupResult(
                formatted,
                applied = false,
                warnings = List(s"Transcript is too long for LLM cleanup (${formatted.length} chars; limit ${AudioLimits.MaxCleanupChars}); returning raw transcript")
            )
        val chunks = splitChunks(formatted, MaxChunkChars)
        val output = scala.collection.mutable.ListBuffer.empty[String]
        val warnings = scala.collection.mutable.ListBuffer.empty[String]
        val systemPrompt = if (translate) TranslatePrompt else CleanupPrompt
        var applied = true
        var cancelWarned = false
        chunks.zipWithIndex.foreach { case (chunk, index) =>
            if (ctx.cancelFlag.get())
            {
                applied = false
                if (!cancelWarned)
                {
                    warnings += s"LLM cleanup cancelled before chunk ${index + 1}"
                    cancelWarned = true
                }
                output += chunk
            }
            else try
            {
                val messages = List(
                    Message("", ctx.session.id, MessageRole.System, systemPrompt, ""),
                    Message("", ctx.session.id, MessageRole.User, chunk, "")
                )
                val buffer = new StringBuilder
                val response = provider.streamChatCompletionsWithOptions(
                    messages,
                    token => { buffer.append(token); () },
                    Nil,
                    LLMRequestOptions(reasoningEffort = Some("none"))
                )
                tokenAccounting.foreach(_.record(
                    ctx.traceId,
                    ctx.session.id,
                    LLMCallUsage.chat(response).copy(tool = toolName, detail = s"chunk ${index + 1}/${chunks.size}")
                ))
                val cleaned = buffer.toString.trim
                if (cleaned.isEmpty)
                {
                    applied = false
                    warnings += s"LLM cleanup returned empty output for chunk ${index + 1}"
                    output += chunk
                }
                else output += cleaned
            }
            catch
            {
                case NonFatal(ex) =>
                    applied = false
                    warnings += s"LLM cleanup failed for chunk ${index + 1}: ${Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)}"
                    output += chunk
            }
        }
        TranscriptCleanupResult(output.mkString("\n\n"), applied, warnings.toList)
    }

    /**
     *  Splits text into chunks at paragraph or sentence boundaries.
     *  @param text      Text to split.
     *  @param maxChars  Maximum characters per chunk.
     *  @return          Ordered chunks.
     */
    def splitChunks(text: String, maxChars: Int): List[String] =
    {
        val paragraphs = text.split("\n\\s*\n").iterator.map(_.trim).filter(_.nonEmpty).toList
        val units = paragraphs.flatMap { paragraph =>
            if (paragraph.length <= maxChars) List(paragraph)
            else paragraph.split("(?<=[.!?।])\\s+").iterator.map(_.trim).filter(_.nonEmpty).toList
        }
        val chunks = scala.collection.mutable.ListBuffer.empty[String]
        val current = new StringBuilder
        units.foreach { unit =>
            val pieces =
                if (unit.length <= maxChars) List(unit)
                else unit.grouped(maxChars).map(_.trim).filter(_.nonEmpty).toList
            pieces.foreach { piece =>
                if (current.nonEmpty && current.length + 2 + piece.length > maxChars)
                {
                    chunks += current.toString
                    current.clear()
                }
                if (current.nonEmpty) current.append("\n\n")
                current.append(piece)
            }
        }
        if (current.nonEmpty) chunks += current.toString
        chunks.toList
    }

    /**
     *  Formats transcript segments into readable paragraphs with optional timestamps.
     *  @param transcript  Raw transcript.
     *  @param timestamps  Whether to prefix paragraphs with `[mm:ss]` timestamps.
     *  @return            Formatted transcript text.
     */
    def format(transcript: AudioTranscript, timestamps: Boolean): String =
    {
        val segments = transcript.segments.filter(_.text.trim.nonEmpty)
        if (segments.isEmpty) transcript.text.trim
        else
        {
            val paragraphs = scala.collection.mutable.ListBuffer.empty[String]
            val current = new StringBuilder
            var firstStart = 0L
            var lastEnd = 0L
            var currentLength = 0

            def flush(): Unit =
            {
                val text = current.toString.trim
                if (text.nonEmpty)
                {
                    val prefix = if (timestamps) s"[${formatTimestamp(firstStart)}] " else ""
                    paragraphs += prefix + text
                }
                current.clear()
                currentLength = 0
            }

            segments.foreach { segment =>
                val text = segment.text.trim
                val gap = if (current.isEmpty) 0L else segment.startMs - lastEnd
                val shouldBreak = current.nonEmpty &&
                    (gap >= 1500L || (currentLength >= 900 && text.matches(".*[.!?।]$")))
                if (shouldBreak) flush()
                if (current.isEmpty)
                {
                    firstStart = segment.startMs
                    currentLength = 0
                }
                if (current.nonEmpty) current.append(' ')
                current.append(text)
                currentLength += text.length + 1
                lastEnd = segment.endMs
            }
            flush()
            paragraphs.mkString("\n\n")
        }
    }

    /**
     *  Formats a millisecond offset as `mm:ss` or `hh:mm:ss`.
     *  @param ms  Offset in milliseconds.
     *  @return    Formatted timestamp.
     */
    def formatTimestamp(ms: Long): String =
    {
        val totalSeconds = math.max(0L, ms / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        if (hours > 0) f"$hours%02d:$minutes%02d:$seconds%02d"
        else f"$minutes%02d:$seconds%02d"
    }
}
