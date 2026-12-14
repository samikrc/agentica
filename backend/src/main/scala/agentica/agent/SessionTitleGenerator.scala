package agentica.agent

import agentica.llm.{LLMProvider, LLMRequestOptions}
import agentica.observability.{LLMCallUsage, TokenAccounting, TraceLogger}
import agentica.session.{Message, MessageRole}
import scala.util.control.NonFatal

/**
 *  Generates the first-turn session title with a small, tool-free LLM call.
 *
 *  The generator owns title-specific prompt construction, output cleanup, token
 *  accounting, and the deterministic fallback used when the provider fails or
 *  returns nothing usable. It is state-free apart from the provider supplier so
 *  provider hot-swaps remain visible to the next title request.
 *
 *  @param llmProvider      Supplies the current primary LLM provider.
 *  @param tokenAccounting  Records the title call's token usage.
 */
final class SessionTitleGenerator(
    llmProvider:     () => LLMProvider,
    tokenAccounting: TokenAccounting
)
{
    /** System instruction for the targeted first-turn title call. */
    private val TitleSystemPrompt: String =
        "Generate a concise title of at most 5 to 7 words summarizing the topic of this exchange. " +
            "Return ONLY the title with no quotes, preamble, markdown, or trailing punctuation."

    /** Maximum characters of the first user question included in the title prompt. */
    private val TitleUserMaxChars: Int = 500

    /** Maximum characters of the first assistant answer included in the title prompt. */
    private val TitleAssistantMaxChars: Int = 1000

    /** Hard cap on title words after model generation. */
    private val TitleMaxWords: Int = 7

    /**
     *  Checks whether a title is still the default generated session label.
     *
     *  @param title  Current session title.
     *  @return       True when the title can be replaced by an auto-generated first-turn title.
     */
    def canReplace(title: String): Boolean =
    {
        val normalized = Option(title).getOrElse("").trim
        normalized == "New Session" || normalized.startsWith("Session ")
    }

    /**
     *  Generates a first-turn title with a small, tool-free LLM call, falling back
     *  to the deterministic heading/user-text heuristic on any provider failure.
     *
     *  @param userText       First user message.
     *  @param assistantText  First assistant answer.
     *  @param sessionId      Session identifier for token accounting.
     *  @param traceId        Trace identifier for logs and accounting.
     *  @return               Cleaned model title, or the heuristic fallback.
     */
    def generate(
        userText:      String,
        assistantText: String,
        sessionId:     String,
        traceId:       String
    ): String =
    {
        try
        {
            val provider = llmProvider()
            val messages = List(
                Message("", sessionId, MessageRole.System, TitleSystemPrompt, ""),
                Message("", sessionId, MessageRole.User, titleUserPrompt(userText, assistantText), "")
            )
            val buffer = new StringBuilder
            val append: String => Unit = token => { buffer.append(token); () }
            val response = provider.streamChatCompletionsWithOptions(
                messages,
                append,
                Nil,
                LLMRequestOptions(reasoningEffort = Some("none"))
            )
            tokenAccounting.record(traceId, sessionId, LLMCallUsage.chat(response))
            val title = cleanLLMTitle(buffer.toString)
            if (title.nonEmpty)
            {
                TraceLogger.info(traceId, "session_title_generated",
                    Map("source" -> "llm", "title" -> title))
                title
            }
            else
            {
                TraceLogger.warn(traceId, "session_title_llm_empty",
                    Map("model" -> modelName))
                generateSessionTitle(userText, assistantText)
            }
        }
        catch
        {
            case NonFatal(t) =>
                TraceLogger.warn(traceId, "session_title_llm_failed",
                    Map("error" -> t.getClass.getSimpleName, "model" -> modelName))
                generateSessionTitle(userText, assistantText)
        }
    }

    /** Returns the provider model name without letting a broken supplier mask the fallback. */
    private def modelName: String =
    {
        try llmProvider().modelName
        catch { case NonFatal(_) => "unknown" }
    }

    /**
     *  Builds the compact user prompt for title generation.
     *
     *  @param userText       First user message.
     *  @param assistantText  First assistant answer.
     *  @return               Truncated exchange context for the title model.
     */
    private def titleUserPrompt(userText: String, assistantText: String): String =
    {
        s"""User question:
           |${truncateForTitle(userText, TitleUserMaxChars)}
           |
           |Assistant answer:
           |${truncateForTitle(assistantText, TitleAssistantMaxChars)}""".stripMargin
    }

    /**
     *  Collapses whitespace and truncates one title-prompt section.
     *
     *  @param text  Raw section text.
     *  @param max   Maximum retained characters.
     *  @return      Normalised, bounded text.
     */
    private def truncateForTitle(text: String, max: Int): String =
    {
        val normalized = Option(text).getOrElse("").replaceAll("\\s+", " ").trim
        if (normalized.length <= max) normalized else normalized.take(max).trim
    }

    /**
     *  Cleans model-produced title text: one line, no label/quotes, no trailing
     *  punctuation, at most seven words, and clamped to display length.
     *
     *  @param text  Raw model output.
     *  @return      Clean title, possibly empty when the model returned nothing usable.
     */
    private def cleanLLMTitle(text: String): String =
    {
        val line = Option(text).getOrElse("").linesIterator.map(_.trim).find(_.nonEmpty).getOrElse("")
        val withoutLabel = line.replaceFirst("(?i)^(?:session\\s+)?title\\s*:\\s*", "")
        val base = cleanTitleText(withoutLabel)
        val unquoted = base
            .stripPrefix("\"").stripSuffix("\"")
            .stripPrefix("'").stripSuffix("'")
            .stripPrefix("`").stripSuffix("`")
            .trim
        val trailing = Set('.', '?', '!', ':', ';', ',', '"', '\'', '`')
        val withoutTrailing = unquoted.reverse.dropWhile(trailing.contains).reverse.trim
        val words = withoutTrailing.split("\\s+").filter(_.nonEmpty)
        val capped = if (words.length > TitleMaxWords) words.take(TitleMaxWords).mkString(" ") else withoutTrailing
        clampTitle(capped)
    }

    /**
     *  Builds a concise display title from the first completed user/assistant turn.
     *
     *  @param userText       First user message.
     *  @param assistantText  First assistant answer.
     *  @return               A concise title suitable for the sidebar and chat header.
     */
    private def generateSessionTitle(userText: String, assistantText: String): String =
    {
        firstUsefulAssistantHeading(assistantText)
            .getOrElse(clampTitle(cleanTitleText(userText)))
    }

    /**
     *  Extracts the first useful heading-like label from an assistant answer.
     *
     *  @param text  Assistant response text.
     *  @return      A useful heading if one is present.
     */
    private def firstUsefulAssistantHeading(text: String): Option[String] =
    {
        val generic = Set(
            "summary",
            "summary of findings",
            "final answer",
            "conclusion",
            "potential drivers",
            "potential risks to monitor"
        )
        text
            .split("\\R")
            .iterator
            .flatMap(extractHeadingLabel)
            .map(clampTitle)
            .filterNot(line => generic.contains(line.toLowerCase))
            .find(line => line.nonEmpty)
    }

    /**
     *  Extracts a heading-like label from a raw response line.
     *
     *  @param rawLine  Raw assistant response line.
     *  @return         Heading text if the line contains a useful label.
     */
    private def extractHeadingLabel(rawLine: String): Option[String] =
    {
        val line = Option(rawLine).getOrElse("").trim
        val markdownHeading = "^#{1,3}\\s+(.+)$".r
        val boldLabel       = "^-?\\s*\\*\\*([^*]{4,80})\\*\\*:?.*$".r
        val plainLabel      = "^([A-Z][A-Za-z0-9 &'’/()\\-]{4,80}):.*$".r

        line match
        {
            case markdownHeading(label) => Some(cleanTitleText(label))
            case boldLabel(label)       => Some(cleanTitleText(label))
            case plainLabel(label)      => Some(cleanTitleText(label))
            case _                      => None
        }
    }

    /**
     *  Normalises model text into plain single-line title text.
     *
     *  @param text  Raw text.
     *  @return      Plain single-line text.
     */
    private def cleanTitleText(text: String): String =
    {
        Option(text).getOrElse("")
            .replaceAll("`[^`]*`", "")
            .replaceAll("^[\\s#>*\\-]+", "")
            .replaceAll("\\*\\*", "")
            .replaceAll("\\s+", " ")
            .trim
            .stripSuffix(".")
            .stripSuffix("?")
    }

    /**
     *  Truncates title text to a compact display length.
     *
     *  @param text  Plain title text.
     *  @return      Title text no longer than 64 characters.
     */
    private def clampTitle(text: String): String =
    {
        val cleaned = text.trim
        if (cleaned.length <= 64)
        {
            cleaned
        }
        else
        {
            cleaned.take(61).trim + "..."
        }
    }
}
