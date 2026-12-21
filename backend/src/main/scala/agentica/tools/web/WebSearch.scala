package agentica.tools.web

import agentica.agent.AgentEvent
import agentica.shell.{Presentation, ScratchEntry, ScratchProvenance}
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ErrorCode, ExecutionContext, Tool, ToolBody, ToolResult, ToolStatus, UntrustedContent}
import agentica.web.search.{EngineHealth, SearchAttempt, SearchCoordinator, SearchDomain, SearchEngineOutcome, SearchResponse}

import java.security.MessageDigest
import java.time.Instant
import scala.collection.immutable.ListMap
import scala.collection.mutable.ListBuffer
import scala.util.control.NonFatal

/**
 *  Validated input for [[WebSearch]].
 *  @param query       Non-empty web-search query.
 *  @param maxResults  Maximum fused results requested, clamped to the supported range.
 *  @param domain      Optional normalized domain restriction.
 */
case class WebSearchInput(query: String, maxResults: Int, domain: Option[String] = None)

/**
 *  Raw output of [[WebSearch.execute]].
 *  @param response    Coordinator response with results and per-engine diagnostics.
 *  @param maxResults  Maximum fused results requested by the caller.
 *  @param domain      Optional normalized domain restriction.
 */
case class WebSearchOutput(response: SearchResponse, maxResults: Int, domain: Option[String] = None)

/**
 *  Implements `web_search` as a standalone ranked-search primitive.
 *  Results are search snippets, not page reads; extraction remains the responsibility
 *  of future browser/fetch tools. The coordinator instance is intentionally injected
 *  and long-lived so circuit-breaker state survives across tool calls.
 *  @param coordinator  Search coordinator used for keyed routing and keyless fan-out.
 */
class WebSearch(coordinator: SearchCoordinator = new SearchCoordinator()) extends Tool[WebSearchInput, WebSearchOutput]
{
    /** Canonical tool name. */
    val name: String = "web_search"

    /** Maximum accepted query length in characters. */
    private val MaxQueryLength = 500

    /** Unicode letters and numbers count as search terms; punctuation is only a separator. */
    private val TermPattern = "[\\p{L}\\p{N}]+".r

    /** Argument schema for help generation and native tool schemas. */
    val schema: CommandSchema = CommandSchema(
        fullName = name,
        summary  = "Search the public web and return ranked titles, URLs, and snippets",
        args     = List(
            ArgSpec("query",       "Specific search query sent to remote engines; use at least two distinct terms", required = true),
            ArgSpec("max_results", "Maximum results to return (default 5, range 1-10)", required = false),
            ArgSpec("domain",      "Optional domain or hostname to restrict results to, e.g. sec.gov or docs.example.com", required = false)
        ),
        example  = "web_search query=\"10-K revenue growth\" max_results=5 domain=\"sec.gov\""
    )

    /**
     *  Counts distinct alphanumeric terms in a query, ignoring punctuation and case.
     *  Repeated uses of the same term do not make a broad one-topic query specific.
     *  @param query  Trimmed user query.
     *  @return       Number of distinct Unicode letter/number terms.
     */
    private def distinctTermCount(query: String): Int =
        TermPattern.findAllIn(query).map(_.toLowerCase(java.util.Locale.ROOT)).toSet.size

    /**
     *  Validates web-search arguments without performing network I/O.
     *  @param args  Raw key-value argument map from native tool-call arguments.
     *  @return      Validated input or a structured argument error.
     */
    def validate(args: Map[String, String]): Either[ArgError, WebSearchInput] =
    {
        val query = args.get("query").map(_.trim).filter(_.nonEmpty)
        if (query.isEmpty) Left(ArgError("Missing required argument: query", Some("query")))
        else if (query.get.length > MaxQueryLength) {
            Left(ArgError(s"Query exceeds $MaxQueryLength characters", Some("query")))
        }
        else if (distinctTermCount(query.get) < 2) {
            Left(ArgError("Query must contain at least two distinct search terms", Some("query")))
        }
        else
        {
            val explicitDomain = args.get("domain").map(_.trim).filter(_.nonEmpty)
            val queryDomain = SearchDomain.siteInQuery(query.get)
            val normalizedExplicit = explicitDomain.flatMap(SearchDomain.normalize)
            val normalizedQuery = queryDomain.flatMap(SearchDomain.normalize)
            if (explicitDomain.nonEmpty && normalizedExplicit.isEmpty) {
                Left(ArgError("domain must be a valid hostname such as sec.gov", Some("domain")))
            }
            else if (queryDomain.nonEmpty && normalizedQuery.isEmpty) {
                Left(ArgError("site: restriction must name a valid hostname", Some("query")))
            }
            else if (normalizedExplicit.nonEmpty && normalizedQuery.nonEmpty && normalizedExplicit != normalizedQuery) {
                Left(ArgError("domain conflicts with the site: restriction in query", Some("domain")))
            }
            else
            {
                val domain = normalizedExplicit.orElse(normalizedQuery)
                args.get("max_results") match
                {
                    case None => Right(WebSearchInput(query.get, 5, domain))
                    case Some(raw) =>
                        raw.trim.toIntOption match
                        {
                            case Some(value) => Right(WebSearchInput(query.get, value.max(1).min(10), domain))
                            case None        => Left(ArgError("max_results must be an integer between 1 and 10", Some("max_results")))
                        }
                }
            }
        }
    }

    /**
     *  Formats one completed engine attempt for progress events.
     *  @param attempt  Completed engine attempt.
     *  @param current  Number of completed engines.
     *  @param total    Total engines in this phase.
     *  @return         Human-readable progress message.
     */
    private def progressMessage(attempt: SearchAttempt, current: Int, total: Int): String =
    {
        attempt.outcome match
        {
            case SearchEngineOutcome.Results(results) =>
                s"${attempt.engine} returned ${results.size} result${if (results.size == 1) "" else "s"} ($current/$total)"
            case SearchEngineOutcome.Failed(failure) =>
                s"${attempt.engine} failed: ${failure.kind.toString.toLowerCase} ($current/$total)"
        }
    }

    /**
     *  Emits secret-safe structured diagnostics for attempts, circuits, fusion, and fallback.
     *  @param response       Coordinator response.
     *  @param beforeHealth   Circuit snapshot before the search.
     *  @param afterHealth    Circuit snapshot after the search.
     *  @param ctx            Runtime execution context carrying the trace identifier.
     */
    private def logDiagnostics(
        response: SearchResponse,
        beforeHealth: Map[String, EngineHealth],
        afterHealth: Map[String, EngineHealth],
        ctx: ExecutionContext
    ): Unit =
    {
        response.attempts.foreach { attempt =>
            val base = scala.collection.mutable.Map(
                "engine"    -> attempt.engine,
                "access"    -> attempt.access.toString.toLowerCase,
                "latencyMs" -> attempt.latencyMs.toString
            )
            attempt.outcome match
            {
                case SearchEngineOutcome.Results(results) =>
                    base += "status"      -> "success"
                    base += "resultCount" -> results.size.toString
                case SearchEngineOutcome.Failed(failure) =>
                    base += "status"      -> "failure"
                    base += "failureKind" -> failure.kind.toString
                    failure.statusCode.foreach(code => base += "statusCode" -> code.toString)
            }
            agentica.observability.TraceLogger.info(ctx.traceId, "web_search_engine_attempt", base.toMap)
        }

        afterHealth.foreach { case (engine, state) =>
            val wasOpen = beforeHealth.get(engine).exists(_.openedAt.nonEmpty)
            if (state.openedAt.nonEmpty && !wasOpen) {
                agentica.observability.TraceLogger.info(ctx.traceId, "web_search_circuit_opened", Map("engine" -> engine))
            }
        }
        beforeHealth.foreach { case (engine, state) =>
            val stillOpen = afterHealth.get(engine).exists(_.openedAt.nonEmpty)
            if (state.openedAt.nonEmpty && !stillOpen) {
                agentica.observability.TraceLogger.info(ctx.traceId, "web_search_circuit_closed", Map("engine" -> engine))
            }
        }

        val rawResultCount = response.attempts.map { attempt =>
            attempt.outcome match
            {
                case SearchEngineOutcome.Results(results) => results.size
                case SearchEngineOutcome.Failed(_)        => 0
            }
        }.sum
        agentica.observability.TraceLogger.info(ctx.traceId, "web_search_executed", Map(
            "query"         -> response.query,
            "servingEngine" -> response.servingEngine.getOrElse(""),
            "results"       -> response.results.size.toString,
            "rawResults"    -> rawResultCount.toString,
            "deduplicated"  -> math.max(0, rawResultCount - response.results.size).toString,
            "attempts"      -> response.attempts.size.toString,
            "fallback"      -> response.fallbackReason.getOrElse("")
        ))
    }

    /**
     *  Executes the search through the injected coordinator and emits per-engine progress.
     *  @param input  Validated input produced by [[validate]].
     *  @param ctx    Runtime execution context carrying the settings snapshot and event sink.
     *  @return       Coordinator response plus the requested result cap.
     */
    def execute(input: WebSearchInput, ctx: ExecutionContext): WebSearchOutput =
    {
        val beforeHealth = coordinator.healthSnapshot
        val response =
            try
            {
                coordinator.search(
                    query = input.query,
                    maxResults = input.maxResults,
                    config = ctx.runtimeSettings.webSearch,
                    domain = input.domain,
                    onProgress = (attempt, current, total) =>
                        ctx.onEvent(AgentEvent.ToolProgress(name, progressMessage(attempt, current, total), current, total))
                )
            }
            catch
            {
                case NonFatal(error) =>
                    SearchResponse(
                        query = input.query,
                        results = Nil,
                        attempts = List(SearchAttempt(
                            engine = "coordinator",
                            access = agentica.web.search.SearchAccess.Keyless,
                            outcome = SearchEngineOutcome.Failed(agentica.web.search.SearchFailure(
                                "coordinator",
                                agentica.web.search.SearchFailureKind.Server,
                                Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(180)
                            )),
                            latencyMs = 0L
                        )),
                        servingEngine = None
                    )
            }

        logDiagnostics(response, beforeHealth, coordinator.healthSnapshot, ctx)
        WebSearchOutput(response, input.maxResults, input.domain)
    }

    /**
     *  Computes a lowercase hexadecimal SHA-256 digest.
     *  @param text  Input text.
     *  @return      Hexadecimal digest string.
     */
    private def sha256(text: String): String =
    {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        digest.map("%02x".format(_)).mkString
    }

    /**
     *  Converts an optional string to a nullable JSON value.
     *  @param value  Optional string.
     *  @return       JSON string or null.
     */
    private def nullable(value: Option[String]): ujson.Value =
        value.map(ujson.Str(_)).getOrElse(ujson.Null)

    /**
     *  Serializes one engine attempt without secret-bearing configuration.
     *  @param attempt  Attempt to serialize.
     *  @return         JSON representation safe for scratchpad storage.
     */
    private def attemptJSON(attempt: SearchAttempt): ujson.Value =
    {
        val json = ujson.Obj(
            "engine"    -> attempt.engine,
            "access"    -> attempt.access.toString.toLowerCase,
            "latencyMs" -> attempt.latencyMs.toInt
        )
        attempt.outcome match
        {
            case SearchEngineOutcome.Results(results) =>
                json("status") = "success"
                json("resultCount") = results.size
            case SearchEngineOutcome.Failed(failure) =>
                json("status") = "failure"
                json("failureKind") = failure.kind.toString
                json("message") = failure.message
                failure.statusCode.foreach(code => json("statusCode") = code)
        }
        json
    }

    /**
     *  Serializes the complete search response for scratchpad diagnostics.
     *  @param output       Tool output to serialize.
     *  @param timestampMs  Timestamp embedded in the JSON document.
     *  @return             Pretty-printed JSON text.
     */
    private def responseJSON(output: WebSearchOutput, timestampMs: Long): String =
    {
        val response = output.response
        val json = ujson.Obj(
            "query"          -> response.query,
            "maxResults"     -> output.maxResults,
            "domain"         -> nullable(output.domain),
            "timestamp"      -> Instant.ofEpochMilli(timestampMs).toString,
            "untrusted"      -> true,
            "servingEngine"  -> nullable(response.servingEngine),
            "fallbackReason" -> nullable(response.fallbackReason),
            "results"        -> response.results.map(result => ujson.Obj(
                "title"    -> result.title,
                "url"      -> result.url,
                "snippet"  -> result.snippet,
                "engine"   -> result.engine,
                "position" -> result.position
            )),
            "attempts"       -> response.attempts.map(attemptJSON)
        )
        ujson.write(json, indent = 2)
    }

    /**
     *  Stores structured search JSON under the ticket-specified digest key shape.
     *  @param json         JSON content.
     *  @param query        Search query used in the digest input.
     *  @param ctx          Execution context containing the scratchpad.
     *  @param timestampMs  Storage timestamp.
     *  @return             Scratch key, `$scratch` reference, and stored entry metadata.
     */
    private def storeJSON(json: String, query: String, ctx: ExecutionContext, timestampMs: Long): (String, String, ScratchEntry) =
    {
        val hash = sha256(s"$query|$timestampMs|${System.nanoTime()}").take(16)
        val key = s"web_search_$hash.json"
        val entry = ScratchEntry(
            content      = json,
            sizeBytes    = json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong,
            lineCount    = json.count(_ == '\n') + 1,
            sourcePath   = key,
            lastModified = timestampMs,
            storedAt     = timestampMs,
            provenance   = ScratchProvenance.UntrustedWeb
        )
        (key, ctx.data.scratchpad.store(key, entry), entry)
    }

    /**
     *  Renders fused results as a numbered Markdown list.
     *  @param response  Search coordinator response.
     *  @return          Inline result body for the model.
     */
    private def markdownBody(response: SearchResponse): String =
    {
        if (response.results.isEmpty) "No web results found."
        else
        {
            val results = response.results.zipWithIndex.map { case (result, index) =>
                val lines = ListBuffer(s"${index + 1}. ${result.title}")
                lines += s"   URL: ${result.url}"
                if (result.snippet.nonEmpty) lines += s"   Snippet: ${result.snippet}"
                lines.toList.mkString("\n")
            }.mkString("\n")
            UntrustedContent.mark(results, "web_search")
        }
    }

    /**
     *  Converts coordinator output into the standard tool envelope and stores structured JSON.
     *  @param output  Raw output produced by [[execute]].
     *  @param ctx     Runtime execution context for scratchpad storage.
     *  @return        Typed tool result ready for [[agentica.shell.Presentation]].
     */
    def render(output: WebSearchOutput, ctx: ExecutionContext): ToolResult =
    {
        val timestampMs = System.currentTimeMillis()
        val json = responseJSON(output, timestampMs)
        val (key, ref, storedEntry) = storeJSON(json, output.response.query, ctx, timestampMs)
        val response = output.response
        val attemptSummary = response.attempts.map { attempt =>
            val state = attempt.outcome match
            {
                case SearchEngineOutcome.Results(results) => s"ok:${results.size}"
                case SearchEngineOutcome.Failed(failure)  => failure.kind.toString.toLowerCase
            }
            s"${attempt.engine}:$state"
        }.mkString(", ")

        response.servingEngine match
        {
            case Some(engine) =>
                val metadataParts = ListBuffer[(String, String)](
                    "engine"   -> engine,
                    "results"  -> response.results.size.toString,
                    "stored"   -> ref,
                    "attempts" -> attemptSummary,
                    UntrustedContent.MetadataKey -> "true"
                )
                output.domain.foreach(value => metadataParts += ("domain" -> value))
                response.fallbackReason.foreach(reason => metadataParts += ("fallback" -> reason))
                val markdown = markdownBody(response)
                val body =
                    if (markdown.length <= Presentation.BODY_BUDGET_CHARS) ToolBody.Inline(markdown)
                    else ToolBody.ScratchRef(ref, key, storedEntry.sizeBytes, storedEntry.lineCount)
                ToolResult(
                    status   = ToolStatus.Ok,
                    metadata = ListMap(metadataParts.toSeq*),
                    body     = Some(body)
                )
            case None =>
                val failureSummary = response.attempts.flatMap { attempt =>
                    attempt.outcome match
                    {
                        case SearchEngineOutcome.Failed(failure) => Some(s"${failure.engine}:${failure.kind.toString.toLowerCase}")
                        case SearchEngineOutcome.Results(_)      => None
                    }
                }.take(4).mkString(", ")
                val message =
                    if (failureSummary.nonEmpty) s"All web-search engines failed ($failureSummary)"
                    else "No web-search engines are available"
                ToolResult(status = ToolStatus.Err(
                    code = ErrorCode.InternalError,
                    message = message,
                    hints = List(
                        "Check network connectivity and try again.",
                        "Configure a Brave, Tavily, You.com, or SerpApi API key in Settings → Web Search for a keyed search path.",
                        s"Engine diagnostics were stored at $ref."
                    )
                ))
        }
    }
}
