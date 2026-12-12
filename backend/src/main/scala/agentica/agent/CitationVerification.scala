package agentica.agent

import scala.util.matching.Regex

/**
 *  A page of document evidence that was visibly exposed to the model.
 *
 *  @param file  Canonical document path as displayed by the tool output.
 *  @param page  1-based source-document page number.
 */
final case class CitationEvidence(file: String, page: Int)

/**
 *  Deterministic extraction and validation helpers for the citation gate.
 *
 *  The extractor deliberately consumes the final rendered tool output — the exact
 *  text placed in the model context — rather than tool internals. Consequently,
 *  scratch-reference-only overflow contributes no evidence: a page anchor or hit
 *  the model could not see is not served evidence. The validator checks citation
 *  presence and provenance membership only; it does not judge whether the cited
 *  page semantically supports the answer.
 */
object CitationVerification
{
    /** User-facing correction injected after a failed verification. */
    val FeedbackText: String =
        "Verification failed: your answer uses document content but cites no source actually shown to you. " +
        "Cite inline as (filename, page N) using the exact cite_as filename before finishing. " +
        "Return only the revised final answer, with no apology or preamble."

    /** Maximum number of correction attempts before the gate deliberately fails open. */
    val MaxRetries: Int = 2

    private val CitationSourceRE: Regex = "(?m)^─ citation_source:\\s*(.+?)\\s*$".r
    private val PageAnchorRE: Regex     = "(?m)^\\[Page\\s+(\\d+)(?:\\s*·\\s*cite as:\\s*\\([^\\r\\n]+\\))?\\]\\s*$".r
    private val ContinuedPageRE: Regex  = "(?m)^\\(-- continued from page\\s+(\\d+)(?:\\s*·\\s*cite as:\\s*\\([^\\r\\n]+\\))?\\s+--\\)\\s*$".r
    private val SearchHitRE: Regex      = "(?m)^\\[\\d+\\]\\s+(.*\\S)\\s+lines\\s+\\d+-\\d+\\s+score\\s+[0-9]+(?:\\.[0-9]+)?\\s+\\([^)]+\\)\\s*$".r
    private val HitPageRE: Regex        = "(?i)^(.+)\\s+pages?\\s+(\\d+)(?:-(\\d+))?$".r
    private val AnswerCitationRE: Regex = "(?i)\\(([^()\\r\\n]+?\\.(?:pdf|docx|pptx))\\s*,\\s*pages?\\s*(\\d+)(?:\\s*[-–—]\\s*(\\d+))?\\)".r
    private val MarkdownCitationRE: Regex =
        "(?i)\\(([^()\\r\\n]*?\\.md)\\s*,\\s*(pages?\\s*\\d+(?:\\s*[-–—]\\s*\\d+)?)\\)".r
    private val PageOnlyCitationRE: Regex =
        "(?i)\\((?:the\\s+)?page\\s+\\d+(?:\\s*[-–—]\\s*\\d+)?\\)".r
    private val RetryPreambleRE: Regex =
        ("(?is)^\\s*(?:" +
            "(?:you(?:['’]re| are)\\s+right|that(?:['’]s| is)\\s+right)[^.!?\\n]*(?:[.!?]+|—|–|--)\\s*" +
            "|(?:i\\s+(?:need|should|will|must)\\s+(?:to\\s+)?(?:cite|use))[^.!?\\n]*[.!?]+\\s*" +
            "|(?:the\\s+original\\s+document\\s+name)[^.!?\\n]*[.!?]+\\s*" +
            "|(?:the\\s+relevant\\s+information)[^.!?\\n]*[.!?]+\\s*" +
            "|(?:here(?:['’]s| is)|below\\s+is)\\s+(?:the|my)?\\s*(?:corrected|revised|final|updated)?\\s*answer[^:\\n]*:\\s*" +
            "|(?:here\\s+is\\s+(?:my|the)\\s+(?:final|corrected|revised)\\s+answer)[^:\\n]*:\\s*" +
            ")").r

    /**
     *  Extracts every visible `(file, page)` evidence pair from one rendered tool result.
     *
     *  Read output contributes canonical `[Page N]` anchors and explicit continuation
     *  labels only when the result carries `citation_source` metadata. Search output
     *  contributes hit-header page spans. Raw office text-layer hits and unprovenanced
     *  Markdown naturally contribute nothing because they carry no page attribution.
     *
     *  @param renderedOutput  Final model-visible rendered tool output.
     *  @return                Visible evidence pairs; empty for scratch-ref-only output.
     */
    def evidenceInToolOutput(renderedOutput: String): Set[CitationEvidence] =
    {
        val readEvidence = CitationSourceRE.findFirstMatchIn(renderedOutput).toList.flatMap { sourceMatch =>
            val source = normalizeFile(sourceMatch.group(1))
            val pages  = PageAnchorRE.findAllMatchIn(renderedOutput).map(_.group(1).toInt).toSet ++
                ContinuedPageRE.findAllMatchIn(renderedOutput).map(_.group(1).toInt).toSet
            pages.map(page => CitationEvidence(source, page))
        }

        val searchEvidence = SearchHitRE.findAllMatchIn(renderedOutput).flatMap { hitMatch =>
            hitMatch.group(1) match
            {
                case HitPageRE(path, first, last) =>
                    val start = first.toInt
                    val end   = Option(last).map(_.toInt).getOrElse(start)
                    if (end >= start && end - start <= 1000)
                    {
                        (start to end).map(page => CitationEvidence(normalizeFile(path), page)).toSet
                    }
                    else Set.empty[CitationEvidence]
                case _ => Set.empty[CitationEvidence]
            }
        }.toSet

        readEvidence.toSet ++ searchEvidence
    }

    /**
     *  Removes leading retry boilerplate such as "You're right" or
     *  "Here's the corrected answer" from a model response.
     *
     *  Only leading conversational/preparatory sentences are removed; the substantive
     *  answer body is preserved verbatim.
     *
     *  @param answer  Final assistant response.
     *  @return        Answer with recognized leading preamble removed.
     */
    def stripRetryPreamble(answer: String): String =
    {
        def loop(current: String, remaining: Int): String =
        {
            if (remaining <= 0) current.trim
            else
            {
                val next = RetryPreambleRE.replaceFirstIn(current, "")
                if (next == current) current.trim else loop(next, remaining - 1)
            }
        }
        loop(answer, 6)
    }

    /**
     *  Builds targeted verification feedback for a rejected answer.
     *
     *  Distinguishes the common model failures — citing the `.md` conversion and
     *  omitting the filename — from a completely missing citation, so the retry can
     *  correct the actual mistake.
     *
     *  @param answer  Rejected assistant answer.
     *  @param ledger  Session-scoped visible evidence pairs.
     *  @return        Correction message for the next model call.
     */
    def feedbackFor(answer: String, ledger: Set[CitationEvidence]): String =
    {
        MarkdownCitationRE.findFirstMatchIn(answer) match
        {
            case Some(citation) =>
                val cited = cleanCitationFile(citation.group(1))
                val page  = citation.group(2).trim
                canonicalFor(cited, ledger) match
                {
                    case Some(canonical) =>
                        s"""Verification failed: you cited "$cited", which is the Markdown conversion. """ +
                            s"""Cite the canonical source "$canonical" as ($canonical, $page). """ +
                            "Return only the revised final answer, with no apology or preamble."
                    case None =>
                        "Verification failed: you cited a .md conversion file. " +
                            "Cite the original document shown by cite_as or citation_source instead. " +
                            "Return only the revised final answer, with no apology or preamble."
                }
            case None =>
                if (PageOnlyCitationRE.findFirstMatchIn(answer).isDefined)
                {
                    val example = ledger.map(_.file).toList.distinct.sorted.headOption
                        .map(file => s" as ($file, page N)").getOrElse("")
                    "Verification failed: a page number without a filename is not a citation. " +
                        s"Cite the original document$example. " +
                        "Return only the revised final answer, with no apology or preamble."
                }
                else FeedbackText
        }
    }

    /**
     *  Returns whether an answer contains at least one citation whose every referenced
     *  page belongs to the session evidence ledger.
     *
     *  Citations use the prompt-contract shape `(filename, page N)` or
     *  `(filename, pages N-M)`. A ranged citation is valid only when every page in the
     *  inclusive range was visibly served. The file component may be either the exact
     *  workspace-relative path shown in evidence or its basename; path separators are
     *  normalised before comparison.
     *
     *  @param answer  Final assistant answer text.
     *  @param ledger  Session-scoped visible evidence pairs.
     *  @return        `true` when at least one provenance-valid citation is present.
     */
    def hasValidCitation(answer: String, ledger: Set[CitationEvidence]): Boolean =
    {
        if (ledger.isEmpty) false
        else
        {
            AnswerCitationRE.findAllMatchIn(answer).exists { citation =>
                val citedFile = normalizeFile(citation.group(1))
                val start     = citation.group(2).toInt
                val end       = Option(citation.group(3)).map(_.toInt).getOrElse(start)
                if (end < start || end - start > 1000) false
                else
                {
                    val matchingEvidence = evidenceForCitation(citedFile, ledger)
                    (start to end).nonEmpty && (start to end).forall { page =>
                        matchingEvidence.exists(_.page == page)
                    }
                }
            }
        }
    }

    /** Normalises a displayed or cited file path without changing its case. */
    private def normalizeFile(path: String): String =
        path.trim.replace('\\', '/').replaceAll("/+", "/")

    /** Removes common Markdown emphasis around a filename captured from prose. */
    private def cleanCitationFile(raw: String): String =
        raw.trim
            .stripPrefix("*").stripSuffix("*")
            .stripPrefix("_").stripSuffix("_")
            .stripPrefix("\"").stripSuffix("\"")
            .stripPrefix("'").stripSuffix("'")
            .trim

    /** Returns the filename stem used to pair a `.md` citation with its source document. */
    private def fileStem(path: String): String =
    {
        val normalized = normalizeFile(path)
        val base       = normalized.split('/').lastOption.getOrElse(normalized)
        val dot        = base.lastIndexOf('.')
        if (dot > 0) base.substring(0, dot) else base
    }

    /** Finds the unique canonical source with the same stem as a cited Markdown file. */
    private def canonicalFor(cited: String, ledger: Set[CitationEvidence]): Option[String] =
    {
        val files = ledger.map(_.file).toList.distinct
        files.find(_ == normalizeFile(cited)).orElse {
            val stem = fileStem(cited)
            files.filter(file => fileStem(file).equalsIgnoreCase(stem)) match
            {
                case one :: Nil => Some(one)
                case _          => None
            }
        }
    }

    /**
     *  Resolves the ledger entries denoted by a citation. Exact paths win; basename
     *  shorthand is accepted only when exactly one distinct ledger path has that basename,
     *  so same-named documents in different directories cannot launder a wrong citation.
     */
    private def evidenceForCitation(cited: String, ledger: Set[CitationEvidence]): Set[CitationEvidence] =
    {
        val normalizedCited = normalizeFile(cited)
        val exact = ledger.filter(_.file == normalizedCited)
        if (exact.nonEmpty) exact
        else
        {
            val basenameMatches = ledger.filter(_.file.split('/').lastOption.contains(normalizedCited))
            if (basenameMatches.map(_.file).size == 1) basenameMatches else Set.empty
        }
    }
}
