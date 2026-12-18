package agentica.web.search

import java.util.concurrent.{Callable, CancellationException, ExecutionException, ExecutorCompletionService, Executors, Future, TimeUnit, TimeoutException}
import scala.collection.mutable
import scala.collection.mutable.ListBuffer
import scala.util.control.NonFatal

/** Factory methods for the production engine sets used by [[SearchCoordinator]]. */
object SearchCoordinator
{
    /**
     *  Builds fresh keyless engine instances for one coordinator.
     *  Engine objects are cheap, while coordinator health is deliberately instance-scoped.
     *  @return  Keyless engines in deterministic fan-out order.
     */
    def defaultKeylessEngines: List[SearchEngine] = List(
        new BingRSSEngine(),
        new DDGLiteEngine(),
        new MojeekEngine(),
        new WikipediaEngine()
    )

    /**
     *  Builds fresh keyed engine instances for one coordinator.
     *  @return  Keyed engines in automatic-priority order: Brave, Tavily, You.com, SerpApi.
     */
    def defaultKeyedEngines: List[SearchEngine] = List(
        new BraveSearchEngine(),
        new TavilySearchEngine(),
        new YouSearchEngine(),
        new SerpApiSearchEngine()
    )
}

/**
 *  Coordinates keyed-first routing, keyless parallel fan-out, circuit breaking,
 *  result fusion, and per-engine progress reporting.
 *  @param keylessEngines       Keyless engines participating in reciprocal-rank fusion.
 *  @param keyedEngines         Keyed engines considered before keyless fan-out.
 *  @param health               Shared circuit-breaker registry.
 *  @param perEngineTimeoutMs   Maximum wall-clock time allowed for each engine attempt.
 *  @param overallTimeoutMs     Maximum wall-clock time allowed for keyless fan-out.
 */
class SearchCoordinator(
    keylessEngines: List[SearchEngine] = SearchCoordinator.defaultKeylessEngines,
    keyedEngines: List[SearchEngine] = SearchCoordinator.defaultKeyedEngines,
    health: SearchHealth = new SearchHealth(),
    perEngineTimeoutMs: Long = 8000L,
    overallTimeoutMs: Long = 9000L
)
{
    private val executor = Executors.newVirtualThreadPerTaskExecutor()

    private case class Submission(engine: SearchEngine, future: Future[SearchAttempt])

    /**
     *  Computes elapsed whole milliseconds since a nanoTime start.
     *  @param startedNanos  Start timestamp from `System.nanoTime`.
     *  @return              Non-negative elapsed milliseconds.
     */
    private def elapsedMs(startedNanos: Long): Long =
        math.max(0L, (System.nanoTime() - startedNanos) / 1000000L)

    /**
     *  Invokes one engine and absorbs non-fatal exceptions into a classified attempt.
     *  @param engine      Engine to invoke.
     *  @param query       Normalized query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration snapshot.
     *  @param domain      Optional normalized domain restriction.
     *  @return            Completed attempt with measured latency.
     */
    private def invokeAttempt(
        engine: SearchEngine,
        query: String,
        maxResults: Int,
        config: WebSearchConfig,
        domain: Option[String]
    ): SearchAttempt =
    {
        val started = System.nanoTime()
        val outcome =
            try
            {
                val raw = domain match
                {
                    case Some(value) => engine.searchWithDomain(query, maxResults, config, value)
                    case None        => engine.search(query, maxResults, config)
                }
                applyDomainFilter(engine.name, raw, domain)
            }
            catch
            {
                case NonFatal(error) => SearchEngineOutcome.Failed(SearchEngineSupport.failureForException(engine.name, error))
            }
        SearchAttempt(engine.name, engine.access, outcome, elapsedMs(started))
    }

    /**
     *  Enforces a domain restriction on results even when the remote provider ignores it.
     *  A non-empty response containing only off-domain hits is classified as malformed,
     *  so the keyed cascade can try another provider instead of silently accepting it.
     *  @param engine   Engine name for diagnostics.
     *  @param outcome  Raw engine outcome.
     *  @param domain   Optional normalized domain restriction.
     *  @return         Filtered outcome or a malformed failure.
     */
    private def applyDomainFilter(engine: String, outcome: SearchEngineOutcome, domain: Option[String]): SearchEngineOutcome =
    {
        domain match
        {
            case None => outcome
            case Some(value) =>
                outcome match
                {
                    case SearchEngineOutcome.Results(results) =>
                        val matching = results.filter(result => SearchDomain.matches(result.url, value))
                        if (results.nonEmpty && matching.isEmpty) {
                            SearchEngineOutcome.Failed(SearchEngineSupport.malformed(
                                engine,
                                s"Provider returned no results within domain '$value'"
                            ))
                        }
                        else SearchEngineOutcome.Results(matching)
                    case failure => failure
                }
        }
    }

    /**
     *  Updates circuit-breaker health from one completed network attempt.
     *  @param attempt  Completed attempt to record.
     */
    private def recordOutcome(attempt: SearchAttempt): Unit =
    {
        attempt.outcome match
        {
            case SearchEngineOutcome.Results(_)       => health.recordSuccess(attempt.engine)
            case SearchEngineOutcome.Failed(failure)  =>
                if (failure.kind != SearchFailureKind.CircuitOpen) health.recordFailure(attempt.engine, failure.kind)
        }
    }

    /**
     *  Creates a diagnostic attempt for an engine skipped by an open circuit.
     *  @param engine  Skipped engine.
     *  @return        Zero-latency circuit-open attempt.
     */
    private def circuitOpenAttempt(engine: SearchEngine): SearchAttempt =
    {
        SearchAttempt(
            engine   = engine.name,
            access   = engine.access,
            outcome  = SearchEngineOutcome.Failed(SearchFailure(
                engine.name,
                SearchFailureKind.CircuitOpen,
                "Circuit is open; engine was not attempted"
            )),
            latencyMs = 0L
        )
    }

    /**
     *  Creates a classified timeout attempt.
     *  @param engine     Timed-out engine.
     *  @param latencyMs  Observed latency before timeout.
     *  @param message    Safe timeout diagnostic.
     *  @return           Timeout attempt.
     */
    private def timeoutAttempt(engine: SearchEngine, latencyMs: Long, message: String): SearchAttempt =
    {
        SearchAttempt(
            engine   = engine.name,
            access   = engine.access,
            outcome  = SearchEngineOutcome.Failed(SearchFailure(engine.name, SearchFailureKind.Timeout, message)),
            latencyMs = latencyMs
        )
    }

    /**
     *  Emits progress while isolating the coordinator from callback failures.
     *  @param onProgress  Progress callback supplied by the tool adapter.
     *  @param attempt     Completed engine attempt.
     *  @param completed   Number of completed engines.
     *  @param total       Total engines in this phase.
     */
    private def safeProgress(
        onProgress: (SearchAttempt, Int, Int) => Unit,
        attempt: SearchAttempt,
        completed: Int,
        total: Int
    ): Unit =
    {
        try onProgress(attempt, completed, total)
        catch case NonFatal(_) => ()
    }

    /**
     *  Runs one keyed engine with the per-engine timeout and records its health outcome.
     *  @param engine      Keyed engine to invoke.
     *  @param query       Normalized query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration snapshot.
     *  @param domain      Optional normalized domain restriction.
     *  @return            Completed, timeout, or circuit-open attempt.
     */
    private def attemptOne(
        engine: SearchEngine,
        query: String,
        maxResults: Int,
        config: WebSearchConfig,
        domain: Option[String]
    ): SearchAttempt =
    {
        if (!health.canAttempt(engine.name)) circuitOpenAttempt(engine)
        else
        {
            val started = System.nanoTime()
            val future = executor.submit(new Callable[SearchAttempt] {
                override def call(): SearchAttempt = invokeAttempt(engine, query, maxResults, config, domain)
            })
            val attempt =
                try future.get(perEngineTimeoutMs, TimeUnit.MILLISECONDS)
                catch
                {
                    case _: TimeoutException =>
                        future.cancel(true)
                        timeoutAttempt(engine, elapsedMs(started), s"Engine exceeded ${perEngineTimeoutMs}ms timeout")
                    case _: CancellationException =>
                        timeoutAttempt(engine, elapsedMs(started), "Engine attempt was cancelled")
                    case error: ExecutionException =>
                        SearchAttempt(
                            engine.name,
                            engine.access,
                            SearchEngineOutcome.Failed(SearchEngineSupport.failureForException(engine.name, error.getCause)),
                            elapsedMs(started)
                        )
                    case error: InterruptedException =>
                        Thread.currentThread().interrupt()
                        timeoutAttempt(engine, elapsedMs(started), "Engine attempt was interrupted")
                }
            recordOutcome(attempt)
            attempt
        }
    }

    /**
     *  Selects the ordered keyed engines implied by automatic priority or explicit settings.
     *  Explicit selection is attempted first, then the remaining configured keyed engines
     *  in automatic-priority order.
     *  @param config  Web-search configuration snapshot.
     *  @return        Ordered engines plus a safe selection problem for fallback diagnostics.
     */
    private def selectKeyedEngines(config: WebSearchConfig): (List[SearchEngine], Option[String]) =
    {
        val byName = keyedEngines.map(engine => engine.name -> engine).toMap
        val selected = config.selectedEngine.trim.toLowerCase
        val automatic = WebSearchConfig.KeyedPriority.flatMap(byName.get)
        if (selected.isEmpty || selected == WebSearchConfig.Auto) {
            (automatic.filter(_.isAvailable(config)), None)
        }
        else
        {
            byName.get(selected) match
            {
                case Some(engine) if engine.isAvailable(config) =>
                    val ordered = engine :: automatic.filter(other => other.name != engine.name)
                    (ordered.filter(_.isAvailable(config)), None)
                case Some(_) => (Nil, Some(s"Selected web-search engine '$selected' has no API key"))
                case None    => (Nil, Some(s"Selected web-search engine '$selected' is not recognized"))
            }
        }
    }

    /**
     *  Builds a safe fallback reason from completed keyed attempts.
     *  @param attempts  Keyed attempts in invocation order.
     *  @return          Human-readable reason naming each failed engine.
     */
    private def keyedFallbackReason(attempts: List[SearchAttempt]): String =
    {
        val failures = attempts.flatMap { attempt =>
            attempt.outcome match
            {
                case SearchEngineOutcome.Failed(error) => Some(s"${attempt.engine}: ${error.kind.toString.toLowerCase}")
                case SearchEngineOutcome.Results(_)    => None
            }
        }
        if (failures.isEmpty) "No configured keyed search engine was available"
        else s"All configured keyed search engines failed (${failures.mkString(", ")})"
    }

    /**
     *  Runs parallel keyless fan-out, fuses successful lists, and reports completion progress.
     *  @param query             Normalized query.
     *  @param maxResults        Maximum fused results requested.
     *  @param config            Web-search configuration snapshot.
     *  @param domain            Optional normalized domain restriction.
     *  @param onProgress        Progress callback supplied by the tool adapter.
     *  @param previousAttempts  Keyed attempts that preceded fallback.
     *  @param fallbackReason    Safe reason keyless fallback was entered.
     *  @return                  Fused response with all diagnostics.
     */
    private def searchKeyless(
        query: String,
        maxResults: Int,
        config: WebSearchConfig,
        domain: Option[String],
        onProgress: (SearchAttempt, Int, Int) => Unit,
        previousAttempts: List[SearchAttempt],
        fallbackReason: Option[String]
    ): SearchResponse =
    {
        val engines = keylessEngines.filter(engine =>
            engine.isAvailable(config) && (domain.isEmpty || engine.supportsDomain))
        val total = engines.size
        val attempts = ListBuffer.empty[SearchAttempt]
        if (total == 0) {
            SearchResponse(query, Nil, previousAttempts, None, fallbackReason)
        }
        else
        {
            val started = System.nanoTime()
            val completion = new ExecutorCompletionService[SearchAttempt](executor)
            val submissions = ListBuffer.empty[Submission]
            val immediate = ListBuffer.empty[SearchAttempt]
            engines.foreach { engine =>
                if (health.canAttempt(engine.name)) {
                    val future = completion.submit(new Callable[SearchAttempt] {
                        override def call(): SearchAttempt = invokeAttempt(engine, query, maxResults, config, domain)
                    })
                    submissions += Submission(engine, future)
                }
                else immediate += circuitOpenAttempt(engine)
            }

            var completed = 0
            immediate.foreach { attempt =>
                attempts += attempt
                completed += 1
                safeProgress(onProgress, attempt, completed, total)
            }

            val pending = mutable.LinkedHashMap.from(submissions.map(submission => submission.engine.name -> submission))
            val perEngineDeadline = started + perEngineTimeoutMs * 1000000L
            val overallDeadline = started + overallTimeoutMs * 1000000L
            val hardDeadline = math.min(perEngineDeadline, overallDeadline)

            def expirePending(): Unit =
            {
                val latency = elapsedMs(started)
                pending.values.foreach { submission =>
                    submission.future.cancel(true)
                    val attempt = timeoutAttempt(
                        submission.engine,
                        latency,
                        s"Engine exceeded ${math.min(perEngineTimeoutMs, overallTimeoutMs)}ms timeout"
                    )
                    recordOutcome(attempt)
                    attempts += attempt
                    completed += 1
                    safeProgress(onProgress, attempt, completed, total)
                }
                pending.clear()
            }

            while (pending.nonEmpty) {
                val now = System.nanoTime()
                if (now >= hardDeadline) expirePending()
                else
                {
                    val waitMs = math.max(1L, (hardDeadline - now) / 1000000L)
                    val finished = completion.poll(waitMs, TimeUnit.MILLISECONDS)
                    if (finished == null) expirePending()
                    else
                    {
                        val attempt =
                            try finished.get(0L, TimeUnit.MILLISECONDS)
                            catch
                            {
                                case _: CancellationException =>
                                    timeoutAttempt(
                                        submissions.find(_.future == finished).map(_.engine).getOrElse(engines.head),
                                        elapsedMs(started),
                                        "Engine attempt was cancelled"
                                    )
                                case error: ExecutionException =>
                                    val engine = submissions.find(_.future == finished).map(_.engine).getOrElse(engines.head)
                                    SearchAttempt(
                                        engine.name,
                                        engine.access,
                                        SearchEngineOutcome.Failed(SearchEngineSupport.failureForException(engine.name, error.getCause)),
                                        elapsedMs(started)
                                    )
                                case error: InterruptedException =>
                                    Thread.currentThread().interrupt()
                                    val engine = submissions.find(_.future == finished).map(_.engine).getOrElse(engines.head)
                                    timeoutAttempt(engine, elapsedMs(started), "Engine attempt was interrupted")
                            }
                        pending.remove(attempt.engine)
                        recordOutcome(attempt)
                        attempts += attempt
                        completed += 1
                        safeProgress(onProgress, attempt, completed, total)
                    }
                }
            }

            val byEngine = attempts.toList.flatMap { attempt =>
                attempt.outcome match
                {
                    case SearchEngineOutcome.Results(results) => Some(attempt.engine -> results)
                    case SearchEngineOutcome.Failed(_)        => None
                }
            }.toMap
            val successfulEngines = keylessEngines.filter(engine => byEngine.contains(engine.name))
            val fused =
                if (successfulEngines.isEmpty) Nil
                else RankFusion.fuse(successfulEngines.map(engine => byEngine(engine.name)), maxResults)
            val servingEngine = if (successfulEngines.isEmpty) None else Some("keyless-scraper")
            SearchResponse(query, fused, previousAttempts ++ attempts.toList, servingEngine, fallbackReason)
        }
    }

    /**
     *  Returns a point-in-time circuit-breaker snapshot for observability.
     *  @return  Engine health keyed by engine name.
     */
    def healthSnapshot: Map[String, EngineHealth] = health.snapshot

    /**
     *  Executes one web search using an ordered keyed cascade with keyless fallback.
     *  Each configured keyed engine is attempted in order until one succeeds or fails.
     *  A legitimate empty result set is success and stops the cascade. Only actual
     *  failures, an open circuit, or a missing explicit key fall through to keyless fan-out.
     *  @param query       Non-empty user query.
     *  @param maxResults  Maximum fused results requested.
     *  @param config      Immutable web-search configuration snapshot.
     *  @param domain      Optional normalized domain restriction.
     *  @param onProgress  Callback receiving `(attempt, completed, total)` progress tuples.
     *  @return            Fused response with per-engine diagnostics.
     */
    def search(
        query: String,
        maxResults: Int,
        config: WebSearchConfig,
        domain: Option[String] = None,
        onProgress: (SearchAttempt, Int, Int) => Unit = (_: SearchAttempt, _: Int, _: Int) => ()
    ): SearchResponse =
    {
        val normalizedQuery = query.trim
        val boundedResults = math.max(1, maxResults)
        val (keyedCandidates, selectionProblem) = selectKeyedEngines(config)
        val totalKeyed = keyedCandidates.size
        val keyedAttempts = ListBuffer.empty[SearchAttempt]
        var served: Option[SearchResponse] = None

        keyedCandidates.foreach { engine =>
            if (served.isEmpty)
            {
                val attempt = attemptOne(engine, normalizedQuery, boundedResults, config, domain)
                keyedAttempts += attempt
                safeProgress(onProgress, attempt, keyedAttempts.size, totalKeyed)
                attempt.outcome match
                {
                    case SearchEngineOutcome.Results(results) =>
                        served = Some(SearchResponse(
                            query           = normalizedQuery,
                            results         = RankFusion.fuse(List(results), boundedResults),
                            attempts        = keyedAttempts.toList,
                            servingEngine   = Some(engine.name),
                            fallbackReason  = None
                        ))
                    case SearchEngineOutcome.Failed(_) => ()
                }
            }
        }

        served.getOrElse {
            val reason = if (keyedAttempts.nonEmpty) Some(keyedFallbackReason(keyedAttempts.toList)) else selectionProblem
            searchKeyless(normalizedQuery, boundedResults, config, domain, onProgress, keyedAttempts.toList, reason)
        }
    }
}
