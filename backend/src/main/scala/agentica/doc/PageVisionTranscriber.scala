package agentica.doc

import agentica.llm.{LLMProvider, VisionResult}
import agentica.observability.TraceLogger
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.{Executors, Future => JFuture, TimeUnit, TimeoutException}
import scala.util.{Try, Success, Failure}
import scala.util.control.NonFatal

/**
 *  One inclusive line span of canonical paginated Markdown belonging to a page.
 *  `startLine` is the machine marker line; `endLine` is the line immediately
 *  before the next marker, or the final Markdown line for the last page.
 *
 *  @param pageNumber  1-based page or slide number.
 *  @param startLine   1-based first line of the span.
 *  @param endLine     1-based last line of the span, inclusive.
 */
case class PageBoundary(pageNumber: Int, startLine: Int, endLine: Int)

/**
 *  Transcribes page/slide images to Markdown using a Vision-capable LLM.
 *
 *  Pipeline:
 *  1. For each PNG byte array: base64-encode → call LLM with transcription prompt
 *  2. Collect per-page Markdown strings
 *  3. Assemble with numbered HTML-comment page markers
 *
 *  The transcription prompt instructs the model to transcribe only what is visually
 *  present on the page — no inferred headings or added structure. Pages from
 *  multi-page documents may start mid-list or mid-section without a heading.
 */
object PageVisionTranscriber
{

    /**
     *  Default vision transcription prompt. Instructs the model to convert a
     *  document page image to clean Markdown while preserving structure.
     */
    val defaultPrompt: String =
        """Transcribe ALL content visible in this document page image into Markdown — text, tables, AND charts/figures. This is one page from a multi-page document — it may start mid-sentence, mid-list, or mid-section with no heading at the top. That is normal.
          |
          |Rules:
          |- Output ONLY what is visible on this page. Do not infer, invent, or add headings, titles, or structure that is not present.
          |- Charts are REQUIRED output, never optional. For every bar, line, area, or pie chart on the page:
          |  - If data values are printed on or near it (bar labels, callouts, percentages, axis values): transcribe ALL of them as a Markdown table with one row per data point (e.g. | year | value |). This takes priority over brevity.
          |  - Only if no values are readable at all: describe the chart type, title, axis labels, and trend in one sentence. Do not estimate or invent values.
          |- Transcribe content column-by-column in natural reading order. Finish one column's tables and text completely before starting the next column.
          |- Transcribe lists as Markdown lists (- for bullets, 1. for numbered). Continue the list exactly as it appears.
          |- Transcribe headings that are visually present (bold, larger text, underlined titles) using # ## ### as appropriate. Transcribe captions and exhibit labels (e.g. "Exhibit 8:") verbatim as headings.
          |- Transcribe tables as Markdown tables:
          |  - Preserve numbers, dates, symbols, and footnote markers (*, #, ‡) exactly as printed. Never round, reformat, or correct them.
          |  - Transcribe blank cells and dashes exactly as they appear — do not fill in values by guessing or by continuing a pattern.
          |  - If a header or label spans multiple columns, repeat it in each affected row or flatten it into the column headers — do not drop it.
          |  - If the table continues from a previous page, transcribe the visible rows as-is; do not invent a header row.
          |- Flow diagrams and process graphics: transcribe the stage/step labels and their associated text as a Markdown list; ignore the visual styling.
          |- Decorative images (photos, logos, icons, illustrations with no informational content): output `[Figure: decorative]` and nothing else for them.
          |- Preserve bold and italic formatting where visually present. If uncertain, use plain text — do not guess.
          |- Preserve code blocks and inline code where present.
          |- Do NOT add explanatory text, commentary, reasoning, or "Page X of Y" markers.
          |- Do NOT infer or recall text from external sources. Only transcribe what is directly visible.
          |- Read each region ONCE. Commit to your first reading. Do not re-examine or second-guess.
          |- If the page contains no meaningful text, output only: [Empty page]
          |
          |Begin the Markdown output immediately with the first visible content on the page.
          |""".stripMargin.trim

    /**
     *  Transcribes document pages to Markdown using batch streaming and parallel VLM calls.
     *
     *  Pages are rendered in batches of `parallelism` via `renderBatch`, then VLM calls for
     *  each batch run concurrently on a fixed thread pool. Results are collected in page order.
     *  Failed VLM calls are retried up to 3 times with exponential back-off (1 s, 2 s, 4 s);
     *  pages that still fail after all retries receive a `[Page N: transcription failed — …]`
     *  placeholder so the rest of the document is not lost.
     *
     *  @param totalPages     Total number of pages/slides in the document.
     *  @param renderBatch    Function `(fromPage, toPage) => List[Array[Byte]]` that renders a
     *                        slice of pages on demand. Indices are 0-based, range is exclusive end.
     *  @param llmProvider    Vision-capable LLM provider.
     *  @param traceId        Trace identifier for logging.
     *  @param prompt         Transcription prompt (defaults to [[defaultPrompt]]).
     *  @param parallelism    Number of concurrent VLM calls per batch (default 1 = sequential).
     *  @param debugImageDir  When `Some(dir)`, each page PNG is saved to `dir` before the VLM call.
     *  @param debugStem      Filename stem for debug image names (e.g. `"IT Support Analyst - India"`).
     *  @param onProgress     Callback `(completedPages, totalPages)` invoked after each page.
     *  @param pageTimeoutMs  Per-page VLM call timeout in milliseconds. 0 = no timeout.
     *                        If any page exceeds this, a [[PageTimeoutException]] is thrown.
     *  @param onPageResult   Callback `(pageNumber, VisionResult)` invoked once per transcribed page
     *                        on the collecting thread, in page order, carrying usage metadata.
     *  @return               Markdown string carrying one `<!-- page N -->` marker per page.
     *  @throws PageTimeoutException if any page VLM call exceeds `pageTimeoutMs`.
     */
    def transcribe(
        totalPages:    Int,
        renderBatch:   (Int, Int) => List[Array[Byte]],
        llmProvider:   LLMProvider,
        traceId:       String,
        prompt:        String           = defaultPrompt,
        parallelism:   Int              = 1,
        debugImageDir: Option[Path]     = None,
        debugStem:     String           = "",
        onProgress:    (Int, Int) => Unit = (_, _) => (),
        pageTimeoutMs: Long             = 0L,
        onPageResult:  (Int, VisionResult) => Unit = (_, _) => ()
    ): String =
    {
        if (totalPages <= 0) { "[No pages found in document]" }
        else
        {
            joinPages(transcribePages(totalPages, renderBatch, llmProvider, traceId, prompt, parallelism,
                debugImageDir, debugStem, onProgress, pageTimeoutMs, onPageResult))
        }
    }

    /**
     *  Legacy separator placed between page transcriptions before numbered page markers
     *  were introduced. It is ambiguous with ordinary Markdown horizontal rules, so it
     *  must never be used to infer page provenance.
     */
    val PageSeparator: String = "\n\n---\n\n"

    /** Strict multiline pattern for canonical page marker lines. */
    private val PageMarkerRE = "(?m)^<!-- page ([1-9][0-9]{0,8}) -->$".r

    /**
     *  Returns the canonical, machine-parseable marker for one 1-based page number.
     *  The marker is an HTML comment, so it is invisible in rendered Markdown.
     *
     *  @param pageNumber  1-based page or slide number.
     *  @return            Canonical marker line, without a trailing newline.
     *  @throws IllegalArgumentException when `pageNumber` is not positive.
     */
    def pageMarker(pageNumber: Int): String =
    {
        require(pageNumber > 0, "pageNumber must be positive")
        s"<!-- page $pageNumber -->"
    }

    /**
     *  Joins per-page Markdown into the canonical paginated representation. Every
     *  page is preceded by its numbered marker and one blank line; pages are separated
     *  by one blank line. The fixed framing lets [[splitPages]] reconstruct page
     *  bodies exactly, including leading or trailing newlines. Marker-shaped lines
     *  inside a body can make the in-band framing ambiguous; duplicate or malformed
     *  collisions fail closed during parsing.
     *
     *  @param pages  Page Markdown bodies in document order.
     *  @return       Canonical paginated Markdown, or the empty string for no pages.
     */
    def joinPages(pages: List[String]): String =
    {
        pages.zipWithIndex.map { case (page, index) =>
            s"${pageMarker(index + 1)}\n\n$page"
        }.mkString("\n\n")
    }

    /**
     *  Splits canonical paginated Markdown into page bodies. The document is accepted
     *  only when it starts at page 1, page numbers are contiguous, and all markers use
     *  the exact framing produced by [[joinPages]]. Documents with no markers, legacy
     *  `---` separators, leading content, duplicate/missing page numbers, or malformed
     *  marker framing return `None` rather than risking incorrect attribution.
     *
     *  @param markdown  Full converted Markdown document.
     *  @return          `Some(pageBodies)` in page order for canonical paginated input;
     *                   `None` when the input has no trustworthy page provenance.
     */
    def splitPages(markdown: String): Option[List[String]] =
    {
        val markers = PageMarkerRE.findAllMatchIn(markdown).toList
        val expectedNumbers = (1 to markers.length).toList
        if (markers.isEmpty || markers.head.start != 0 || markers.map(_.group(1).toInt) != expectedNumbers)
        {
            None
        }
        else
        {
            val parsedPages = markers.zipWithIndex.map { case (marker, index) =>
                val nextStart = if (index + 1 < markers.length) markers(index + 1).start else -1
                val bodyStart = marker.end + 2
                val bodyEnd = if (nextStart >= 0) nextStart - 2 else markdown.length
                val hasMarkerFraming = marker.end + 1 < markdown.length &&
                    markdown.charAt(marker.end) == '\n' &&
                    markdown.charAt(marker.end + 1) == '\n'
                val hasNextFraming = nextStart < 0 ||
                    (nextStart >= 2 &&
                        markdown.charAt(nextStart - 1) == '\n' &&
                        markdown.charAt(nextStart - 2) == '\n')
                if (!hasMarkerFraming || !hasNextFraming || bodyEnd < bodyStart) None
                else Some(markdown.substring(bodyStart, bodyEnd))
            }
            if (parsedPages.exists(_.isEmpty)) None
            else Some(parsedPages.flatten)
        }
    }

    /**
     *  Counts pages in canonical paginated Markdown without guessing from ambiguous
     *  legacy separators.
     *
     *  @param markdown  Full converted Markdown document.
     *  @return          Number of provenance-bearing pages, or 0 when pagination is unknown.
     */
    def pageCount(markdown: String): Int =
        splitPages(markdown).map(_.length).getOrElse(0)

    /**
     *  Computes 1-based inclusive line spans for canonical paginated Markdown.
     *  The input is first validated with [[splitPages]], so legacy separators,
     *  malformed numbering, and ambiguous framing produce no boundary map.
     *  Marker lines belong to the page they introduce; separator blank lines
     *  belong to the preceding page. Line numbering matches the no-trailing-
     *  empty-line convention of `java.nio.file.Files.readAllLines`.
     *
     *  @param markdown  Full converted Markdown document.
     *  @return          `Some(boundaries)` in page order for canonical paginated
     *                   input; `None` when page provenance is absent or invalid.
     */
    def pageBoundaries(markdown: String): Option[List[PageBoundary]] =
    {
        splitPages(markdown).map { pages =>
            val rawLines  = markdown.split("\n", -1).toIndexedSeq
            val lines     = if (markdown.endsWith("\n")) rawLines.dropRight(1) else rawLines
            val startIdxs = lines.indices.filter(i =>
                PageMarkerRE.pattern.matcher(lines(i)).matches()).toList
            startIdxs.zipWithIndex.map { case (startIdx, pageIdx) =>
                val endIdx = if (pageIdx + 1 < startIdxs.length) startIdxs(pageIdx + 1) - 1
                             else lines.length - 1
                PageBoundary(pageIdx + 1, startIdx + 1, endIdx + 1)
            }
        }
    }

    /**
     *  Transcribes document pages like [[transcribe]], but returns one Markdown string per page
     *  instead of joining them, so callers can analyse pages individually.
     *
     *  @param totalPages     Total number of pages/slides in the document.
     *  @param renderBatch    Function `(fromPage, toPage) => List[Array[Byte]]` rendering a 0-based,
     *                        exclusive-end slice of pages on demand.
     *  @param llmProvider    Vision-capable LLM provider.
     *  @param traceId        Trace identifier for logging.
     *  @param prompt         Transcription prompt (defaults to [[defaultPrompt]]).
     *  @param parallelism    Number of concurrent VLM calls per batch (default 1 = sequential).
     *  @param debugImageDir  When `Some(dir)`, each page PNG is saved to `dir` before the VLM call.
     *  @param debugStem      Filename stem for debug image names.
     *  @param onProgress     Callback `(completedPages, totalPages)` invoked after each page.
     *  @param pageTimeoutMs  Per-page VLM call timeout in milliseconds. 0 = no timeout.
     *  @param onPageResult   Callback `(pageNumber, VisionResult)` invoked once per transcribed page
     *                        on the collecting thread, in page order, carrying usage metadata.
     *  @return               Page Markdown in page order; empty when `totalPages <= 0`. Pages that
     *                        fail after all retries contain a `[Page N: transcription failed — …]` placeholder.
     *  @throws PageTimeoutException if any page VLM call exceeds `pageTimeoutMs`.
     */
    def transcribePages(
        totalPages:    Int,
        renderBatch:   (Int, Int) => List[Array[Byte]],
        llmProvider:   LLMProvider,
        traceId:       String,
        prompt:        String           = defaultPrompt,
        parallelism:   Int              = 1,
        debugImageDir: Option[Path]     = None,
        debugStem:     String           = "",
        onProgress:    (Int, Int) => Unit = (_, _) => (),
        pageTimeoutMs: Long             = 0L,
        onPageResult:  (Int, VisionResult) => Unit = (_, _) => ()
    ): List[String] =
    {
        if (totalPages <= 0)
        {
            return Nil
        }

        val effectiveParallelism = parallelism.max(1)
        TraceLogger.info(traceId, "page_vision_transcriber_start",
            Map("pages" -> totalPages.toString, "model" -> llmProvider.modelName,
                "parallelism" -> effectiveParallelism.toString))

        debugImageDir.foreach { dir =>
            try { java.nio.file.Files.createDirectories(dir) }
            catch
            {
                case NonFatal(t) =>
                    TraceLogger.warn(traceId, "page_vision_transcriber_debug_dir_failed",
                        Map("error" -> t.getMessage))
            }
        }

        val pool = Executors.newFixedThreadPool(effectiveParallelism)
        val completedPages = new java.util.concurrent.atomic.AtomicInteger(0)

        try
        {
            val allMarkdowns = Array.ofDim[String](totalPages)

            (0 until totalPages).grouped(effectiveParallelism).foreach { batchSeq =>
                val batchList = batchSeq.toList
                val fromPage  = batchList.head
                val toPage    = batchList.last + 1

                TraceLogger.info(traceId, "page_vision_transcriber_batch_render",
                    Map("from" -> fromPage.toString, "to" -> toPage.toString))

                val batchImages: List[Array[Byte]] = renderBatch(fromPage, toPage)

                // Submit parallel VLM calls for this batch
                val futures: List[(Int, JFuture[VisionResult])] = batchList.zip(batchImages).map {
                    case (pageIdx: Int, imageBytes: Array[Byte]) =>
                        val future = pool.submit[VisionResult](() => {
                            saveDebugImage(imageBytes, pageIdx + 1, debugImageDir, debugStem, traceId)
                            callWithRetry(imageBytes, pageIdx + 1, llmProvider, prompt, traceId)
                        })
                        (pageIdx, future)
                }

                // Collect results in page order (with optional per-page timeout)
                futures.foreach { case (pageIdx: Int, future: JFuture[VisionResult]) =>
                    val pageResult =
                    {
                        if (pageTimeoutMs > 0)
                        {
                            try { future.get(pageTimeoutMs, TimeUnit.MILLISECONDS) }
                            catch
                            {
                                case _: TimeoutException =>
                                    future.cancel(true)
                                    TraceLogger.error(traceId, "page_vision_transcriber_page_timeout",
                                        Map("page" -> (pageIdx + 1).toString, "timeout_ms" -> pageTimeoutMs.toString))
                                    throw PageTimeoutException(pageIdx + 1, pageTimeoutMs)
                            }
                        }
                        else { future.get() }
                    }
                    allMarkdowns(pageIdx) = pageResult.markdown
                    onPageResult(pageIdx + 1, pageResult)
                    val done = completedPages.incrementAndGet()
                    onProgress(done, totalPages)
                }
            }

            val result = allMarkdowns.toList
            TraceLogger.info(traceId, "page_vision_transcriber_complete",
                Map("pages" -> totalPages.toString,
                    "total_chars" -> (result.map(_.length).sum +
                        (1 to totalPages).map(n => pageMarker(n).length + 2).sum +
                        2 * (totalPages - 1)).toString))
            result
        }
        finally
        {
            pool.shutdownNow()
        }
    }

    /**
     *  Calls the VLM for one page image with exponential back-off retry on failure.
     *  Retries up to 3 times with delays of 1 s, 2 s, and 4 s.
     *  Returns a placeholder result with no usage if all attempts fail.
     *
     *  @param imageBytes  Raw PNG bytes for the page.
     *  @param pageNum     1-based page number (for logging and placeholder text).
     *  @param provider    Vision LLM provider.
     *  @param prompt      Transcription prompt.
     *  @param traceId     Trace identifier for logging.
     *  @return            [[VisionResult]] carrying the Markdown and provider usage, or a
     *                     failure placeholder with no usage.
     */
    private def callWithRetry(
        imageBytes: Array[Byte],
        pageNum:    Int,
        provider:   LLMProvider,
        prompt:     String,
        traceId:    String
    ): VisionResult =
    {
        val base64  = Base64.getEncoder.encodeToString(imageBytes)
        val dataURI = s"data:image/png;base64,$base64"
        val delays  = List(1000, 2000, 4000)

        def attempt(retriesLeft: List[Int]): VisionResult =
        {
            val startMs = System.currentTimeMillis()
            Try(provider.completeVision(dataURI, prompt)) match
            {
                case Success(result) =>
                    val elapsedMs = System.currentTimeMillis() - startMs
                    TraceLogger.info(traceId, "page_vision_transcriber_page_complete",
                        Map("page" -> pageNum.toString, "elapsed_ms" -> elapsedMs.toString,
                            "chars" -> result.markdown.length.toString,
                            "prompt_tokens" -> result.promptTokens.map(_.toString).getOrElse("unknown"),
                            "completion_tokens" -> result.completionTokens.map(_.toString).getOrElse("unknown"),
                            "finish_reason" -> result.finishReason.getOrElse("unknown")))
                    result

                case Failure(t) if retriesLeft.nonEmpty =>
                    val delay = retriesLeft.head
                    TraceLogger.warn(traceId, "page_vision_transcriber_page_retry",
                        Map("page" -> pageNum.toString, "error" -> t.getMessage,
                            "delay_ms" -> delay.toString, "retries_left" -> retriesLeft.tail.size.toString))
                    Thread.sleep(delay)
                    attempt(retriesLeft.tail)

                case Failure(t) =>
                    val elapsedMs = System.currentTimeMillis() - startMs
                    TraceLogger.error(traceId, "page_vision_transcriber_page_failed",
                        Map("page" -> pageNum.toString, "error" -> t.getMessage))
                    VisionResult(s"[Page $pageNum: transcription failed — ${t.getMessage}]",
                        None, None, elapsedMs, Some("error"))
            }
        }

        TraceLogger.info(traceId, "page_vision_transcriber_page",
            Map("page" -> pageNum.toString, "bytes" -> imageBytes.length.toString))
        attempt(delays)
    }

    /**
     *  Saves a page image PNG to the debug directory if debug mode is active.
     *
     *  @param imageBytes    Raw PNG bytes for the page.
     *  @param pageNum       1-based page number used in the filename.
     *  @param debugImageDir Optional debug directory path.
     *  @param debugStem     Filename stem prefix.
     *  @param traceId       Trace identifier for logging.
     */
    private def saveDebugImage(
        imageBytes:    Array[Byte],
        pageNum:       Int,
        debugImageDir: Option[Path],
        debugStem:     String,
        traceId:       String
    ): Unit =
    {
        debugImageDir.foreach { dir =>
            try
            {
                val imgName = if (debugStem.nonEmpty) f"${debugStem}_$pageNum%03d.png" else f"page_$pageNum%03d.png"
                val imgPath = dir.resolve(imgName)
                java.nio.file.Files.write(imgPath, imageBytes)
                TraceLogger.info(traceId, "page_vision_transcriber_debug_image_saved",
                    Map("page" -> pageNum.toString, "path" -> imgPath.toString))
            }
            catch
            {
                case NonFatal(t) =>
                    TraceLogger.warn(traceId, "page_vision_transcriber_debug_image_failed",
                        Map("page" -> pageNum.toString, "error" -> t.getMessage))
            }
        }
    }

    /**
     *  Exception thrown when a single page VLM call exceeds the configured timeout.
     *
     *  @param pageNum       1-based page number that timed out.
     *  @param timeoutMs     Timeout threshold in milliseconds.
     */
    case class PageTimeoutException(pageNum: Int, timeoutMs: Long)
        extends RuntimeException(s"Page $pageNum exceeded ${timeoutMs / 1000.0}s timeout")

    /**
     *  Returns a stub Markdown document for when vision is disabled.
     *  Contains placeholders like "[page N: vision enrichment skipped]".
     *
     *  @param pageCount  Number of pages/slides in the document.
     *  @return           Stub Markdown string.
     */
    def stubMarkdown(pageCount: Int): String =
    {
        joinPages((1 to pageCount).map(n => s"[page $n: vision enrichment skipped]").toList)
    }
}
