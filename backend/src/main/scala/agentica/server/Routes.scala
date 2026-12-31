package agentica.server

import agentica.agent.{AgentEngine, AgentEvent, ContextManager}
import agentica.audio.{AudioArtifacts, AudioDependencyManager, AudioRuntimeSettings, AudioSetupJobManager}
import agentica.setup.{SetupCoordinator, SetupDecision}
import agentica.observability.TraceLogger
import agentica.permissions.{GrantDecision, GrantTTL, PermissionCoordinator, PermissionPromptTarget, PermissionTargetDecision, ScopeStore}
import agentica.session.{AgentTurn, AgentTurnStore, MemoryStore, MessageRole, MessageStore, ProjectStore, RunStore, Session, SessionStore}
import agentica.secrets.{APIKeyService, APIKeySlugs}
import agentica.settings.{AppSettings, SettingsStore}
import agentica.shell.{CommandRegistry, PathSandbox}
import agentica.search.{FolderInspector, FolderInspection}
import agentica.web.search.{SearchEngineOutcome, WebSearchConfig, WebSearchProbe, WebSearchProbeResult}
import agentica.workspace.{EphemeralWorkspaceStore, WorkspaceKind}
import cask.*
import RouteSupport.*
import upickle.default.*
import java.util.UUID
import java.util.concurrent.Executors
import java.nio.file.{Files, Paths}
import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 *  All HTTP, static-file, and SSE routes for the Agentica backend.
 *  API routes validate bearer tokens before processing.
 *  @param sessionStore      Persistence layer for sessions.
 *  @param projectStore      Persistence layer for project groups.
 *  @param messageStore      Persistence layer for chat messages.
 *  @param runStore          Persistence layer for tool runs and token usage.
 *  @param agentTurnStore    Persistence layer for agent turn trajectories.
 *  @param settingsStore     JSON-backed application settings store.
 *  @param apiKeyService     Provider key resolution, migration, and masking service.
 *  @param memoryStore       Session-scoped key-value memory store.
 *  @param scopeStore        Permission grant store for sensitive tools.
 *  @param commandRegistry   Registry of all registered tools; used for dispatch and help.
 *  @param agentEngine       Agent execution engine used to process user messages.
 *  @param uiRoot            Root directory containing static UI files.
 *  @param ephemeralWorkspaces Store for Agentica-owned temporary session workspaces.
 *  @param onSettingsSaved   Called with the newly persisted [[AppSettings]] after a successful POST /settings.
 *                           Allows callers (e.g. [[agentica.BackendServer]]) to rebuild providers in place.
 */
class Routes(
    sessionStore:    SessionStore,
    projectStore:    ProjectStore,
    messageStore:    MessageStore,
    runStore:        RunStore,
    agentTurnStore:  AgentTurnStore,
    settingsStore:   SettingsStore,
    apiKeyService:   APIKeyService,
    memoryStore:     MemoryStore,
    scopeStore:      ScopeStore,
    commandRegistry: CommandRegistry,
    agentEngine:     AgentEngine,
    uiRoot:          java.nio.file.Path,
    ephemeralWorkspaces: EphemeralWorkspaceStore = new EphemeralWorkspaceStore(),
    onSettingsSaved: AppSettings => Unit = _ => (),
    searchIndex:     agentica.search.SearchIndex = agentica.search.SearchIndexDisabled
) extends MainRoutes
{

    // TrieMap is Scala stdlib's concrete concurrent Map with Option lookups; this registry
    // is shared across HTTP and agent threads. Maps runId → cancellation flag.
    private val cancelFlags = TrieMap.empty[String, java.util.concurrent.atomic.AtomicBoolean]
    // TrieMap is Scala stdlib's concrete concurrent Map with Option lookups; this registry
    // is shared across HTTP and agent threads. Maps runId → SSE event queue.
    private val sseQueues = TrieMap.empty[String, SSEEventQueue]
    // TrieMap is Scala stdlib's concrete concurrent Map with Option lookups; this registry
    // is shared across HTTP and agent threads. Maps runId → PermissionCoordinator instance.
    private val permissionCoordinators = TrieMap.empty[String, PermissionCoordinator]

    private val virtualThreadPool = Executors.newVirtualThreadPerTaskExecutor()

    /**
     *  Ensures a folderless or ephemeral session has a usable temporary workspace.
     *  @param session  Persisted session.
     *  @return         Session with a current workspace path and kind.
     */
    private def ensureWorkspace(session: Session): Session =
    {
        if (WorkspaceKind.isEphemeral(session.workspaceKind) || session.rootPath.isEmpty)
        {
            val path = ephemeralWorkspaces.ensure(session.id)
            val updated = session.copy[scalasql.core.Sc](
                rootPath      = Some(path.toString),
                workspaceKind = WorkspaceKind.Ephemeral.value
            )
            if (session.rootPath.contains(path.toString) && WorkspaceKind.isEphemeral(session.workspaceKind)) session
            else
            {
                sessionStore.updateWorkspace(session.id, updated.rootPath, updated.workspaceKind)
                updated
            }
        }
        else session
    }

    /**
     *  Determines the HTTP content type for a static asset.
     *  @param name  Asset filename.
     *  @return      MIME type suitable for the HTTP `Content-Type` header.
     */
    private def mimeType(name: String): String = name match
    {
        case n if n.endsWith(".html") => "text/html; charset=utf-8"
        case n if n.endsWith(".css")  => "text/css; charset=utf-8"
        case n if n.endsWith(".js")   => "application/javascript; charset=utf-8"
        case n if n.endsWith(".png")  => "image/png"
        case n if n.endsWith(".ico")  => "image/x-icon"
        case n if n.endsWith(".ttf")  => "font/ttf"
        case n if n.endsWith(".svg")  => "image/svg+xml"
        case _                        => "application/octet-stream"
    }

    /**
     *  Serves a static UI file relative to the configured UI root.
     *  @param relativePath  Relative asset path requested by the client.
     *  @return              HTTP response containing the asset or a not-found response.
     */
    private def serveFile(relativePath: String): Response[Response.Data] =
    {
        val path = uiRoot.resolve(relativePath).normalize()
        if (!path.startsWith(uiRoot))
            Response("Forbidden", statusCode = 403)
        else if (!Files.exists(path))
            Response("Not found", statusCode = 404)
        else
            Response(
                data    = Files.readAllBytes(path),
                headers = Seq("Content-Type" -> mimeType(path.getFileName.toString))
            )
    }

    // --- Static UI ---
    /**
     *  Redirects `/` to `/index.html`, preserving the optional query-token.
     *  @param token    Optional authentication token supplied as a query parameter.
     *  @param request  HTTP request for the root route.
     *  @return         Redirect response to the browser UI entrypoint.
     */
    @cask.get("/")
    def root(token: String = "", request: Request): Response[Response.Data] =
        val loc = if (token.nonEmpty) s"/index.html?token=$token" else "/index.html"
        Response("", statusCode = 302, headers = Seq("Location" -> loc))

    /**
     *  Serves the browser UI entrypoint.
     *  @param token    Optional authentication token supplied as a query parameter.
     *  @param request  HTTP request for the entrypoint.
     *  @return         HTML response for the browser UI.
     */
    @cask.get("/index.html")
    def indexHTML(token: String = "", request: Request): Response[Response.Data] =
        serveFile("index.html")

    /**
     *  Serves stylesheet assets from the UI root.
     *  @param file     Stylesheet filename path segment.
     *  @param request  HTTP request for the asset.
     *  @return         Stylesheet response bytes.
     */
    @cask.get("/css/:file")
    def cssFile(file: String, request: Request): Response[Response.Data] =
        serveFile(s"css/$file")

    /**
     *  Serves JavaScript assets from the UI root.
     *  @param file     JavaScript filename path segment.
     *  @param request  HTTP request for the asset.
     *  @return         JavaScript response bytes.
     */
    @cask.get("/js/:file")
    def jsFile(file: String, request: Request): Response[Response.Data] =
        serveFile(s"js/$file")

    /**
     *  Serves font assets from the UI root.
     *  @param file     Font filename path segment.
     *  @param request  HTTP request for the asset.
     *  @return         Font response bytes.
     */
    @cask.get("/fonts/:file")
    def fontFile(file: String, request: Request): Response[Response.Data] =
        serveFile(s"fonts/$file")

    /**
     *  Serves icon assets from the UI root.
     *  @param file     Icon filename path segment.
     *  @param request  HTTP request for the asset.
     *  @return         Icon response bytes.
     */
    @cask.get("/icons/:file")
    def iconFile(file: String, request: Request): Response[Response.Data] =
        serveFile(s"icons/$file")

    /** 
     *  Encodes a named SSE frame: `event: <event>\ndata: <data>\n\n`.
     *  Newlines inside `data` are escaped to keep each frame on a single data line.
     */
    private def sseEvent(event: String, data: String): String =
    {
        s"event: $event\ndata: ${data.replace("\n", "\\n")}\n\n"
    }

    // --- Settings ---
    /** 
     *  Returns persisted application settings.
     *  @param request  Authenticated HTTP request.
     *  @return         JSON response containing the current application settings.
     */
    @cask.get("/settings")
    def getSettings(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            Response(apiKeyService.maskedSettings(settingsStore.load()).render(),
                headers = Seq("Content-Type" -> "application/json"))
        }
    }

    /** Secret fields accepted from a settings patch, mapped to key-store slugs. */
    private val SecretPatchFields: List[(String, String, String)] = List(
        ("llm", "apiKey", APIKeySlugs.LLM),
        ("vlm", "apiKey", APIKeySlugs.VLM),
        ("web", "braveAPIKey", APIKeySlugs.Brave),
        ("web", "tavilyAPIKey", APIKeySlugs.Tavily),
        ("web", "youAPIKey", APIKeySlugs.You),
        ("web", "serpAPIKey", APIKeySlugs.SerpApi)
    )

    /**
     *  Extracts non-empty secret updates from a settings patch.
     *
     *  @param patch  Parsed settings patch object.
     *  @return       Pairs of slug and submitted secret value.
     */
    private def extractSecretUpdates(patch: ujson.Obj): List[(String, String)] =
        SecretPatchFields.flatMap { case (section, field, slug) =>
            patch.obj.get(section).flatMap(_.objOpt).flatMap(_.get(field)).flatMap {
                case ujson.Str(value) => Some(slug -> value.trim)
                case _                => None
            }
        }.filter(_._2.nonEmpty)

    /**
     *  Removes secret fields from a settings patch so blank fields do not clear stored keys.
     *
     *  @param patch  Parsed settings patch object to mutate.
     */
    private def stripSecretFields(patch: ujson.Obj): Unit =
        SecretPatchFields.foreach { case (section, field, _) =>
            patch.obj.get(section).flatMap(_.objOpt).foreach(_.obj.remove(field))
        }

    /**
     *  Merges a partial settings object over persisted settings, saves the result,
     *  notifies [[onSettingsSaved]], and returns the normalized value. Fields absent
     *  from the request body retain their persisted values.
     *  @param request  Authenticated HTTP request whose JSON body contains a settings patch.
     *  @return         JSON response containing the normalized persisted settings, or 400 for invalid JSON.
     */
    @cask.route("/settings", methods = Seq("post", "options"))
    def saveSettings(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val parsed =
                try Some(ujson.read(request.text()))
                catch { case NonFatal(_) => None }
            parsed match
            {
                case Some(patch: ujson.Obj) =>
                    try
                    {
                        val secretUpdates = extractSecretUpdates(patch)
                        stripSecretFields(patch)
                        val merged = AppSettings.mergePatch(settingsStore.load(), patch.render())
                        settingsStore.save(merged)
                        secretUpdates.foreach { case (slug, value) => apiKeyService.put(slug, value) }
                        val finalSettings = settingsStore.load()
                        onSettingsSaved(finalSettings)
                        Response(apiKeyService.maskedSettings(finalSettings).render(),
                            headers = Seq("Content-Type" -> "application/json"))
                    }
                    catch
                    {
                        case NonFatal(t) =>
                            Response(ujson.Obj("error" -> Option(t.getMessage).getOrElse("settings save failed")).render(),
                                statusCode = 500, headers = Seq("Content-Type" -> "application/json"))
                    }
                case _ =>
                    Response("""{"error":"invalid settings JSON"}""", statusCode = 400,
                        headers = Seq("Content-Type" -> "application/json"))
            }
        }
    }

    /**
     *  Tests draft web-search settings with one bounded live query without persisting them.
     *  Configured keyed engines are probed strictly without keyless fallback so invalid
     *  credentials cannot be masked. The response contains only safe engine diagnostics;
     *  submitted keys are never echoed.
     *  @param request  HTTP request whose body is a draft [[AppSettings]] JSON object.
     *  @return         JSON test outcome containing mode, engine, count, latency, or a safe error.
     */
    @cask.route("/settings/test-web-search", methods = Seq("post", "options"))
    def testWebSearch(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val draft = read[AppSettings](request.text())
            def resolvedKey(submitted: String, slug: String): String =
            {
                val trimmed = Option(submitted).getOrElse("").trim
                if (trimmed.nonEmpty) trimmed else apiKeyService.get(slug).getOrElse("")
            }
            val config = WebSearchConfig.fromSettings(
                selectedEngine = draft.web.searchProvider,
                braveAPIKey    = resolvedKey(draft.web.braveAPIKey, APIKeySlugs.Brave),
                tavilyAPIKey   = resolvedKey(draft.web.tavilyAPIKey, APIKeySlugs.Tavily),
                youAPIKey      = resolvedKey(draft.web.youAPIKey, APIKeySlugs.You),
                serpAPIKey     = resolvedKey(draft.web.serpAPIKey, APIKeySlugs.SerpApi)
            )
            val started = System.nanoTime()
            val probeResult = new WebSearchProbe().probe("Scala programming language", 3, config)
            val latencyMs = math.max(0L, (System.nanoTime() - started) / 1000000L).toInt
            val result = probeResult match
            {
                case WebSearchProbeResult.ConfigurationError(message) =>
                    ujson.Obj(
                        "ok"        -> false,
                        "mode"      -> "configuration",
                        "error"     -> message,
                        "latencyMs" -> latencyMs,
                        "attempts"  -> ujson.Arr()
                    )
                case WebSearchProbeResult.Completed(mode, response) =>
                    val attempts = response.attempts.map { attempt =>
                        val json = ujson.Obj(
                            "engine" -> attempt.engine,
                            "access" -> attempt.access.toString.toLowerCase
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
                        }
                        json
                    }
                    val outcome = response.servingEngine match
                    {
                        case Some(engine) =>
                            ujson.Obj(
                                "ok"          -> true,
                                "engine"      -> engine,
                                "resultCount" -> response.results.size,
                                "latencyMs"   -> latencyMs,
                                "attempts"    -> attempts
                            )
                        case None =>
                            val failureSummary = response.attempts.flatMap { attempt =>
                                attempt.outcome match
                                {
                                    case SearchEngineOutcome.Failed(failure) => Some(s"${failure.engine}: ${failure.kind.toString.toLowerCase(java.util.Locale.ROOT)} (${failure.message})")
                                    case SearchEngineOutcome.Results(_)      => None
                                }
                            }.take(3).mkString("; ")
                            ujson.Obj(
                                "ok"          -> false,
                                "error"       -> (if (failureSummary.nonEmpty) failureSummary else "No web-search engines are available"),
                                "latencyMs"   -> latencyMs,
                                "attempts"    -> attempts
                            )
                    }
                    outcome("mode") = mode.toString.toLowerCase(java.util.Locale.ROOT)
                    outcome
            }
            Response(ujson.write(result), headers = Seq("Content-Type" -> "application/json"))
        }
    }

    // --- Health ---
    /** 
     *  Returns `{"status":"ok"}` for launchers and smoke checks.
     *  @param request  HTTP health-check request.
     *  @return         Health JSON response, or an empty CORS preflight response.
     */
    @cask.route("/health", methods = Seq("get", "options"))
    def health(request: Request): Response[Response.Data] =
    {
        if (request.exchange.getRequestMethod.toString == "OPTIONS")
        {
            Response("", statusCode = 204, headers = CORSHeaders)
        }
        else
        {
            withCORS(Response("""{"status":"ok"}""", headers = Seq("Content-Type" -> "application/json")))
        }
    }

    // --- Projects ---
    /**
     *  Lists all projects ordered by creation time.
     *  @param request  Authenticated HTTP request.
     *  @return         JSON response containing the projects.
     */
    @cask.get("/projects")
    def listProjects(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            Response(write(projectStore.list()), headers = Seq("Content-Type" -> "application/json"))
        }
    }

    /**
     *  Creates a project from a JSON body `{name}`.
     *  @param request  Authenticated HTTP request containing the creation payload.
     *  @return         201 JSON response with the created project, or 400 when the name is blank.
     */
    @cask.route("/projects", methods = Seq("post", "options"))
    def createProject(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val body = ujson.read(request.text())
            val name = body.objOpt.flatMap(_.get("name")).flatMap(_.strOpt).map(_.trim).getOrElse("")
            if (name.isEmpty)
            {
                Response("""{"error":"name required"}""", statusCode = 400,
                    headers = Seq("Content-Type" -> "application/json"))
            }
            else
            {
                val created = projectStore.create(name)
                TraceLogger.info("-", "project_created", Map("projectId" -> created.id))
                Response(write(created), statusCode = 201,
                    headers = Seq("Content-Type" -> "application/json"))
            }
        }
    }

    /**
     *  Renames a project from a JSON body `{name}`.
     *  @param id       Project identifier.
     *  @param request  Authenticated HTTP request containing the new name.
     *  @return         Updated project JSON, 400 for a blank name, or 404 when missing.
     */
    @cask.route("/projects/:id", methods = Seq("patch"))
    def renameProject(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val body = ujson.read(request.text())
            val name = body.objOpt.flatMap(_.get("name")).flatMap(_.strOpt).map(_.trim).getOrElse("")
            if (name.isEmpty)
            {
                Response("""{"error":"name required"}""", statusCode = 400,
                    headers = Seq("Content-Type" -> "application/json"))
            }
            else
            {
                projectStore.updateName(id, name)
                projectStore.get(id) match
                {
                    case Some(project) =>
                        Response(write(project), headers = Seq("Content-Type" -> "application/json"))
                    case None =>
                        Response("""{"error":"not found"}""", statusCode = 404,
                            headers = Seq("Content-Type" -> "application/json"))
                }
            }
        }
    }

    /**
     *  Deletes a project and moves its sessions to Ungrouped.
     *  @param id       Project identifier.
     *  @param request  Authenticated HTTP request.
     *  @return         Empty 204 response after deletion.
     */
    @cask.route("/projects/:id", methods = Seq("delete", "options"))
    def deleteProject(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            projectStore.delete(id)
            Response("", statusCode = 204)
        }
    }

    /**
     *  Parses an optional project identifier from a JSON value.
     *  @param value  Optional JSON value from the request body.
     *  @return       `Right(Some(id))`, `Right(None)` for null/blank/absent, or `Left` for a non-string value.
     */
    private def parseOptionalProjectId(value: Option[ujson.Value]): Either[String, Option[String]] =
        value match
        {
            case None => Right(None)
            case Some(v) if v.isNull => Right(None)
            case Some(v) =>
                v.strOpt match
                {
                    case None =>
                        Left("invalid projectId")
                    case Some(raw) =>
                        val trimmed = raw.trim
                        if (trimmed.isEmpty) Right(None) else Right(Some(trimmed))
                }
        }

    // --- Sessions ---
    /** 
     *  Lists all sessions ordered by most-recently-updated first.
     *  @param request  Authenticated HTTP request.
     *  @return         JSON response containing the sessions.
     */
    @cask.get("/sessions")
    def listSessions(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val sessions = sessionStore.list()
            Response(write(sessions), headers = Seq("Content-Type" -> "application/json"))
        }
    }

    /** 
     *  Creates a new session from a JSON body `{title, model, rootPath?}`.
     *  @param request  Authenticated HTTP request containing the creation payload.
     *  @return         201 JSON response with the created session, or an error response for an invalid root.
     */
    @cask.route("/sessions", methods = Seq("post", "options"))
    def createSession(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val body     = ujson.read(request.text())
            val title    = body.obj.get("title").map(_.str).getOrElse("New Session")
            val model    = body.obj.get("model").map(_.str).getOrElse("llama3.2")
            val rootPath = body.obj.get("rootPath").flatMap(v => if (v.isNull) None else Some(v.str))
            val allowed  = AllowedRoots.roots(settingsValue = Option(settingsStore.load().general.allowedRoots))
            parseOptionalProjectId(body.objOpt.flatMap(_.get("projectId"))) match
            {
                case Left(error) =>
                    Response(s"""{"error":"$error"}""", statusCode = 400,
                        headers = Seq("Content-Type" -> "application/json"))
                case Right(projectId) if projectId.exists(id => projectStore.get(id).isEmpty) =>
                    Response("""{"error":"project not found"}""", statusCode = 404,
                        headers = Seq("Content-Type" -> "application/json"))
                case Right(projectId) =>
                    rootPath match
                    {
                        case Some(p) if !AllowedRoots.isAllowed(p, allowed) =>
                            Response("""{"error":"rootPath outside allowed roots"}""", statusCode = 403,
                                headers = Seq("Content-Type" -> "application/json"))
                        case _ =>
                            val created = sessionStore.create(title, model, rootPath, projectId = projectId)
                            val session = ensureWorkspace(created)
                            TraceLogger.info("-", "session_created", Map("sessionId" -> session.id))
                            Response(write(session), statusCode = 201,
                                headers = Seq("Content-Type" -> "application/json"))
                    }
            }
        }
    }

    /**
     *  Moves a session into a project or to Ungrouped from a JSON body `{projectId | null}`.
     *  @param id       Session identifier.
     *  @param request  Authenticated HTTP request containing the project identifier or null.
     *  @return         Updated session JSON, 404 for unknown session/project, or 400 for invalid input.
     */
    @cask.route("/sessions/:id/project", methods = Seq("post", "options"))
    def moveSessionToProject(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val body = ujson.read(request.text())
            parseOptionalProjectId(body.objOpt.flatMap(_.get("projectId"))) match
            {
                case Left(error) =>
                    Response(s"""{"error":"$error"}""", statusCode = 400,
                        headers = Seq("Content-Type" -> "application/json"))
                case Right(projectId) if projectId.exists(pid => projectStore.get(pid).isEmpty) =>
                    Response("""{"error":"project not found"}""", statusCode = 404,
                        headers = Seq("Content-Type" -> "application/json"))
                case Right(projectId) =>
                    sessionStore.get(id) match
                    {
                        case None =>
                            Response("""{"error":"not found"}""", statusCode = 404,
                                headers = Seq("Content-Type" -> "application/json"))
                        case Some(_) =>
                            sessionStore.updateProject(id, projectId)
                            sessionStore.get(id) match
                            {
                                case Some(updated) =>
                                    Response(write(updated), headers = Seq("Content-Type" -> "application/json"))
                                case None =>
                                    Response("""{"error":"not found"}""", statusCode = 404,
                                        headers = Seq("Content-Type" -> "application/json"))
                            }
                    }
            }
        }
    }

    /** 
     *  Returns the session with the given `id`, or 404 if not found.
     *  @param id       Session identifier from the route.
     *  @param request  Authenticated HTTP request.
     *  @return         JSON response containing the session or a 404 error.
     */
    @cask.get("/sessions/:id")
    def getSession(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            sessionStore.get(id) match
            {
                case Some(s) =>
                    val session = ensureWorkspace(s)
                    Response(write(session), headers = Seq("Content-Type" -> "application/json"))
                case None    =>
                    Response("""{"error":"not found"}""", statusCode = 404,
                                headers = Seq("Content-Type" -> "application/json"))
            }
        }
    }

    /**
     *  Renames a session from a JSON body `{title}` and returns the updated session.
     *  @param id       Session identifier.
     *  @param request  Authenticated HTTP request containing the JSON title payload.
     *  @return         Updated session JSON or an error response.
     */
    @cask.route("/sessions/:id/title", methods = Seq("post", "options"))
    def renameSession(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val body  = ujson.read(request.text())
            val title = body.obj.get("title").map(_.str.trim).getOrElse("")
            if (title.isEmpty)
            {
                Response("""{"error":"title required"}""", statusCode = 400,
                    headers = Seq("Content-Type" -> "application/json"))
            }
            else
            {
                sessionStore.updateTitle(id, title)
                sessionStore.get(id) match
                {
                    case Some(s) =>
                        Response(write(s), headers = Seq("Content-Type" -> "application/json"))
                    case None =>
                        Response("""{"error":"not found"}""", statusCode = 404,
                            headers = Seq("Content-Type" -> "application/json"))
                }
            }
        }
    }

    /**
     *  Toggles per-session research mode from a JSON body `{enabled}`.
     *  @param id       Session identifier.
     *  @param request  Authenticated HTTP request containing the JSON flag.
     *  @return         Updated session JSON or an error response.
     */
    @cask.route("/sessions/:id/research-mode", methods = Seq("post", "options"))
    def setResearchMode(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            sessionStore.get(id) match
            {
                case None =>
                    Response("""{"error":"not found"}""", statusCode = 404,
                        headers = Seq("Content-Type" -> "application/json"))
                case Some(_) =>
                    ResearchModeRequestCodec.parse(request.text()) match
                    {
                        case None =>
                            Response("""{"error":"enabled boolean required"}""", statusCode = 400,
                                headers = Seq("Content-Type" -> "application/json"))
                        case Some(enabled) =>
                            sessionStore.updateResearchMode(id, enabled)
                            sessionStore.get(id) match
                            {
                                case Some(updated) =>
                                    Response(write(updated), headers = Seq("Content-Type" -> "application/json"))
                                case None =>
                                    Response("""{"error":"not found"}""", statusCode = 404,
                                        headers = Seq("Content-Type" -> "application/json"))
                            }
                    }
            }
        }
    }

    /**
     *  Deletes a session and all its messages.
     *  @param id       Session identifier from the route.
     *  @param request  Authenticated HTTP request.
     *  @return         Empty 204 response after deletion.
     */
    @cask.route("/sessions/:id", methods = Seq("delete", "options"))
    def deleteSession(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val session = sessionStore.get(id)
            messageStore.deleteForSession(id)
            searchIndex.deleteSession(id)
            agentEngine.discardSessionState(id)
            sessionStore.delete(id)
            session.filter(stored => WorkspaceKind.isEphemeral(stored.workspaceKind)).foreach { stored =>
                try ephemeralWorkspaces.delete(stored.id)
                catch
                {
                    case NonFatal(error) =>
                        TraceLogger.warn("-", "ephemeral_workspace_delete_failed", Map(
                            "sessionId" -> stored.id,
                            "error"     -> Option(error.getMessage).getOrElse(error.getClass.getSimpleName)
                        ))
                }
            }
            Response("", statusCode = 204)
        }
    }

    /**
     *  Restarts the conversation from a specific user message.
     *  Deletes the specified message and everything after it (inclusive), plus any
     *  associated agent turns, tool runs, and token usage.
     *  The frontend re-submits the message text as a fresh new turn after this call.
     *  Returns 204 on success.
     *  @param id       Session identifier from the route.
     *  @param request  Authenticated HTTP request whose JSON body identifies the restart message.
     *  @return         Empty 204 response after the restart boundary is applied.
     */
    @cask.route("/sessions/:id/restart", methods = Seq("post", "options"))
    def restartSession(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val body      = ujson.read(request.text())
            val fromMsgId = body("fromMessageId").str
            messageStore.deleteFrom(id, fromMsgId)
            agentTurnStore.deleteAfter(id, fromMsgId)
            runStore.deleteRunsAfter(id, fromMsgId)
            runStore.deleteTokenUsageAfter(id, fromMsgId)
            // Evidence exposure is not point-in-time versioned in memory. Restarting
            // therefore conservatively clears it; surviving persisted tool output is
            // rehydrated into the ledger on later runs.
            agentEngine.discardSessionState(id)
            Response("", statusCode = 204)
        }
    }

    // --- Folders ---
    /**
     *  Counts indexable files and bytes in a candidate session folder for the
     *  large-folder warning. Paths are checked against the allowed workspace
     *  roots and canonical containment before walking.
     *  @param request  Authenticated HTTP request with `{path}`.
     *  @return         Folder inspection JSON, 403 outside allowed roots, or 400 for an invalid path.
     */
    @cask.route("/folders/inspect", methods = Seq("post", "options"))
    def inspectFolder(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val body = ujson.read(request.text())
            val raw  = body.objOpt.flatMap(_.get("path")).flatMap(_.strOpt).map(_.trim).getOrElse("")
            if (raw.isEmpty)
            {
                Response(write(FolderInspection(false, false, 0L, 0L, false, false)),
                    headers = Seq("Content-Type" -> "application/json"))
            }
            else
            {
                try
                {
                    val allowed = AllowedRoots.roots(settingsValue = Option(settingsStore.load().general.allowedRoots))
                    if (!AllowedRoots.isAllowed(raw, allowed))
                    {
                        Response("""{"error":"path outside allowed roots"}""", statusCode = 403,
                            headers = Seq("Content-Type" -> "application/json"))
                    }
                    else
                    {
                        val requested = Paths.get(raw).toAbsolutePath.normalize()
                        if (!Files.exists(requested))
                        {
                            Response(write(FolderInspection(false, false, 0L, 0L, false, false)),
                                headers = Seq("Content-Type" -> "application/json"))
                        }
                        else
                        {
                            val contained = allowed.iterator
                                .flatMap(root => PathSandbox.resolve(root.toString, requested.toString).toOption)
                                .nextOption()
                            contained match
                            {
                                case None =>
                                    Response("""{"error":"path outside allowed roots"}""", statusCode = 403,
                                        headers = Seq("Content-Type" -> "application/json"))
                                case Some(real) =>
                                    Response(write(FolderInspector.inspect(real)),
                                        headers = Seq("Content-Type" -> "application/json"))
                            }
                        }
                    }
                }
                catch
                {
                    case NonFatal(_) =>
                        Response("""{"error":"invalid path"}""", statusCode = 400,
                            headers = Seq("Content-Type" -> "application/json"))
                }
            }
        }
    }

    // --- Messages ---
    /** 
     *  Returns all messages for session `id` in chronological order.
     *  @param id       Session identifier from the route.
     *  @param request  Authenticated HTTP request.
     *  @return         JSON response containing the messages.
     */
    @cask.get("/sessions/:id/messages")
    def listMessages(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val messages = messageStore.listForSession(id)
            Response(write(messages), headers = Seq("Content-Type" -> "application/json"))
        }
    }

    /** 
     *  Appends a user message and starts an agent run on a virtual thread.
     *  Returns 202 immediately with `{runId, traceId, userMessageId}`.
     *  The caller polls the SSE stream at `/sessions/:id/stream/:runId` for events.
     *  @param id       Session identifier from the route.
     *  @param request  Authenticated HTTP request containing the user-message payload.
     *  @return         202 JSON response with run identifiers, or an error response.
     */
    @cask.route("/sessions/:id/messages", methods = Seq("post", "options"))
    def postMessage(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            sessionStore.get(id) match
            {
                case None =>
                    Response("""{"error":"session not found"}""", statusCode = 404,
                        headers = Seq("Content-Type" -> "application/json"))
                case Some(storedSession) =>
                    val session   = ensureWorkspace(storedSession)
                    val body      = ujson.read(request.text())
                    val content   = body("content").str
                    val traceId   = UUID.randomUUID().toString
                    val runId     = UUID.randomUUID().toString
                    val userMsg   = messageStore.append(id, MessageRole.User, content)
                    val history   = messageStore.listForSession(id).dropRight(1)
                    val cancel          = java.util.concurrent.atomic.AtomicBoolean(false)
                    val queue           = new SSEEventQueue(capacity = 1024, reservedSlots = 64, traceId = traceId, runId = runId)
                    val permissionCoordinator = new PermissionCoordinator(runId)
                    cancelFlags.put(runId, cancel)
                    sseQueues.put(runId, queue)
                    permissionCoordinators.put(runId, permissionCoordinator)
                    TraceLogger.info(traceId, "run_start", Map("sessionId" -> id, "runId" -> runId))
                    virtualThreadPool.submit(new Runnable
                    {
                        def run(): Unit =
                        {
                            try
                            {
                                agentEngine.run(
                                    session         = session,
                                    history         = history,
                                    userMsg         = userMsg,
                                    traceId         = traceId,
                                    cancelFlag      = cancel,
                                    permissionCoordinator = permissionCoordinator,
                                    emitToken       = tok => if (!cancel.get()) queue.offerData(sseEvent("token", tok)),
                                    emitEvent  = ev =>
                                    {
                                        val eventStr = ev match
                                        {
                                            case AgentEvent.IterationBoundary(i) =>
                                                sseEvent("iteration", s"""{"iteration":$i}""")
                                            case AgentEvent.LLMCallStart(i, m, n) =>
                                                val mJson = ujson.Str(m).render()
                                                sseEvent("llm_call_start", s"""{"iteration":$i,"model":$mJson,"msgCount":$n}""")
                                            case AgentEvent.ToolCallStart(t, inp) =>
                                                val tJson   = ujson.Str(t).render()
                                                val inpJson = if (inp.isEmpty) "{}" else inp
                                                sseEvent("tool_start", s"""{"tool":$tJson,"input":$inpJson}""")
                                            case AgentEvent.ToolCallResult(t, out, ms) =>
                                                val tJson   = ujson.Str(t).render()
                                                val outJson = ujson.Str(out).render()
                                                sseEvent("tool_result", s"""{"tool":$tJson,"output":$outJson,"durationMs":$ms}""")
                                            case AgentEvent.Final(msgId, sessionTitle) =>
                                                val obj = ujson.Obj("messageId" -> msgId)
                                                sessionTitle.map(_.trim).filter(_.nonEmpty).foreach { title =>
                                                    sessionStore.updateTitle(id, title)
                                                    obj("sessionTitle") = title
                                                }
                                                sseEvent("final", obj.render())
                                            case AgentEvent.Cancelled =>
                                                sseEvent("cancelled", "{}")
                                            case AgentEvent.AgentError(msg) =>
                                                val msgJson = ujson.Str(msg).render()
                                                sseEvent("error", s"""{"message":$msgJson}""")
                                            case AgentEvent.PermissionRequired(requestId, tool, path, opts, targets) =>
                                                val requestJson = ujson.Str(requestId).render()
                                                val toolJson    = ujson.Str(tool).render()
                                                val pathStr     = path.map(p => ",\"path\":" + ujson.Str(p).render()).getOrElse("")
                                                val optsJson    = opts.map(o => ujson.Str(o).render()).mkString("[", ",", "]")
                                                val targetsJSON = targets.map(permissionTargetJSON).mkString("[", ",", "]")
                                                sseEvent("permission_required", s"""{"requestId":$requestJson,"tool":$toolJson$pathStr,"options":$optsJson,"targets":$targetsJSON,"runId":"$runId"}""")
                                            case AgentEvent.ToolProgress(tool, msg, cur, total) =>
                                                val toolJson = ujson.Str(tool).render()
                                                val msgJson  = ujson.Str(msg).render()
                                                sseEvent("tool_progress", s"""{"tool":$toolJson,"message":$msgJson,"current":$cur,"total":$total}""")
                                            case AgentEvent.SetupRequired(requestId, kind, tool, planJson) =>
                                                val requestJson = ujson.Str(requestId).render()
                                                val kindJson    = ujson.Str(kind).render()
                                                val toolJson    = ujson.Str(tool).render()
                                                sseEvent("setup_required", s"""{"requestId":$requestJson,"kind":$kindJson,"tool":$toolJson,"plan":$planJson,"runId":"$runId"}""")
                                            case AgentEvent.SetupProgressEvent(progress) =>
                                                sseEvent("setup_progress", write(progress))
                                            case AgentEvent.SetupComplete(requestId, kind, success, message) =>
                                                val requestJson = ujson.Str(requestId).render()
                                                val kindJson    = ujson.Str(kind).render()
                                                val messageJson = ujson.Str(message).render()
                                                sseEvent("setup_complete", s"""{"requestId":$requestJson,"kind":$kindJson,"success":$success,"message":$messageJson}""")
                                        }
                                        ev match
                                        {
                                            case AgentEvent.ToolProgress(_, _, _, _) | AgentEvent.SetupProgressEvent(_) => queue.offerData(eventStr)
                                            case _                                                                             => queue.offerControl(eventStr)
                                        }
                                        ev match
                                        {
                                            case AgentEvent.Final(_, _) | AgentEvent.Cancelled | AgentEvent.AgentError(_) =>
                                                queue.offerControl(sseEvent("done", "{}"))
                                            case AgentEvent.PermissionRequired(_, _, _, _, _) => ()
                                            case _ => ()
                                        }
                                    },
                                    runId = runId
                                )
                            }
                            catch
                            {
                                case NonFatal(t) =>
                                    val msg = Option(t.getMessage).getOrElse(t.getClass.getName)
                                    TraceLogger.error(traceId, "run_error", Map("error" -> msg, "type" -> t.getClass.getName))
                                    queue.offerControl(sseEvent("error", s"""{"message":${ujson.Str(msg).render()}}"""))
                                    queue.offerControl(sseEvent("done", "{}"))
                            }
                            finally
                            {
                                permissionCoordinator.close()
                                permissionCoordinators.remove(runId)
                                cancelFlags.remove(runId)
                                sseQueues.remove(runId)
                            }
                        }
                    })
                    Response(
                        write(ujson.Obj("runId" -> runId, "traceId" -> traceId, "userMessageId" -> userMsg.id)),
                        statusCode = 202,
                        headers    = Seq("Content-Type" -> "application/json")
                    )
            }
        }
    }

    /**
     *  Serializes one UI-facing permission target with explicit string escaping.
     *  @param target  Target metadata emitted in a permission event.
     *  @return        JSON object suitable for the SSE payload.
     */
    private def permissionTargetJSON(target: PermissionPromptTarget): String =
    {
        val obj = ujson.Obj(
            "key"   -> ujson.Str(target.key),
            "label" -> ujson.Str(target.label),
            "kind"  -> ujson.Str(target.kind.wire)
        )
        target.fullURL.foreach(value => obj("fullURL") = ujson.Str(value))
        target.reason.foreach(value => obj("reason") = ujson.Str(value))
        obj.render()
    }

    // --- SSE stream ---
    /** 
     * Opens an SSE stream for the given `runId`.
     *  Blocks (on a virtual thread) on the run's event queue and emits each event as it arrives.
     *  Closes the stream when a `done`, `final`, or `cancelled` frame is dequeued.
     *  @param id       Session identifier from the route.
     *  @param runId    Run identifier whose event queue should be streamed.
     *  @param request  HTTP SSE request.
     *  @return         SSE response stream or a CORS preflight response.
     */
    @cask.route("/sessions/:id/stream/:runId", methods = Seq("get", "options"))
    def streamRun(id: String, runId: String, request: Request): Response[Response.Data] =
    {
        if (request.exchange.getRequestMethod.toString == "OPTIONS")
        {
            Response("", statusCode = 204, headers = CORSHeaders)
        }
        else Auth.validate(request) match
        {
            case Left(err) =>
                Response(s"""{"error":"$err"}""", statusCode = 401,
                    headers = Seq("Content-Type" -> "application/json"))
            case Right(_) =>
                sseQueues.get(runId) match
                {
                    case None =>
                        Response("""{"error":"run not found"}""", statusCode = 404,
                            headers = Seq("Content-Type" -> "application/json"))
                    case Some(queue) =>
                        val writable: geny.Writable = (out: java.io.OutputStream) =>
                        {
                            var done = false
                            try
                            {
                                while (!done)
                                {
                                    val ev = queue.take()  // blocks on virtual thread — safe with Loom
                                    out.write(ev.getBytes("UTF-8"))
                                    out.flush()
                                    if (ev.contains("event: done") || ev.contains("event: final") || ev.contains("event: cancelled"))
                                    {
                                        done = true
                                    }
                                }
                            }
                            catch
                            {
                                case _: java.io.IOException =>
                                    done = true
                            }
                            finally
                            {
                                sseQueues.remove(runId)
                            }
                        }
                        withCORS(Response(
                            writable,
                            headers = Seq(
                                "Content-Type"      -> "text/event-stream",
                                "Cache-Control"     -> "no-cache",
                                "Connection"        -> "keep-alive",
                                "X-Accel-Buffering" -> "no"
                            )
                        ))
                }
        }
    }

    // --- Cancellation ---

    /** 
     *  Sets the cancellation flag for the given `runId`; the agent loop checks it between tokens.
     *  Returns 204 regardless of whether the run exists.
     *  @param runId    Run identifier to cancel.
     *  @param request  Authenticated HTTP request.
     *  @return         Empty 204 response.
     */
    @cask.route("/runs/:runId", methods = Seq("delete", "options"))
    def cancelRun(runId: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            cancelFlags.get(runId).foreach(_.set(true))
            permissionCoordinators.get(runId).foreach(_.close())
            SetupCoordinator.close(runId)
            Response("", statusCode = 204)
        }
    }

    // --- Audio setup and transcription ---

    /**
     *  Returns detected audio tooling, GPU, model, and variant status.
     *  @param request  Authenticated HTTP request.
     *  @return         JSON status and available model registry.
     */
    @cask.get("/audio/status")
    def audioStatus(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val settings = settingsStore.load()
            val status = new AudioDependencyManager().detect(AudioRuntimeSettings.fromAppSettings(settings))
            val models = AudioArtifacts.models.map { model =>
                ujson.Obj(
                    "id" -> model.id,
                    "label" -> model.label,
                    "sizeBytes" -> model.sizeBytes
                )
            }
            val payload = ujson.Obj(
                "status" -> writeJs(status),
                "models" -> ujson.Arr(models*)
            )
            Response(payload.render(), headers = Seq("Content-Type" -> "application/json"))
        }
    }

    /**
     *  Builds an audio dependency setup plan without downloading anything.
     *  @param request  Authenticated HTTP request with optional `components` array.
     *  @return         Resolved setup plan JSON or a validation error.
     */
    @cask.route("/audio/setup/plan", methods = Seq("post", "options"))
    def audioSetupPlan(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            audioNeedsFromRequest(request) match
            {
                case Left(error) =>
                    Response(s"""{"error":${ujson.Str(error).render()}}""", statusCode = 400,
                        headers = Seq("Content-Type" -> "application/json"))
                case Right(needs) =>
                    val settings = settingsStore.load()
                    val manager = new AudioDependencyManager()
                    val status = manager.detect(AudioRuntimeSettings.fromAppSettings(settings))
                    val plan = manager.buildPlan("settings", AudioRuntimeSettings.fromAppSettings(settings), status, needs)
                    Response(write(plan), headers = Seq("Content-Type" -> "application/json"))
            }
        }
    }

    /**
     *  Starts an approved audio setup download job.
     *  @param request  Authenticated HTTP request with `components` array.
     *  @return         JSON containing the new job identifier.
     */
    @cask.route("/audio/setup/download", methods = Seq("post", "options"))
    def audioSetupDownload(request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            audioNeedsFromRequest(request) match
            {
                case Left(error) =>
                    Response(s"""{"error":${ujson.Str(error).render()}}""", statusCode = 400,
                        headers = Seq("Content-Type" -> "application/json"))
                case Right(needs) =>
                    val settings = settingsStore.load()
                    val manager = new AudioDependencyManager()
                    val runtime = AudioRuntimeSettings.fromAppSettings(settings)
                    val status = manager.detect(runtime)
                    val plan = manager.buildPlan("settings", runtime, status, needs)
                    val jobId = AudioSetupJobManager.start(plan)
                    Response(ujson.Obj("jobId" -> jobId).render(), statusCode = 202,
                        headers = Seq("Content-Type" -> "application/json"))
            }
        }
    }

    /**
     *  Returns the current state of an audio setup download job.
     *  @param id       Job identifier.
     *  @param request  Authenticated HTTP request.
     *  @return         Job state JSON or 404.
     */
    @cask.get("/audio/setup/jobs/:id")
    def audioSetupJob(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            AudioSetupJobManager.get(id) match
            {
                case Some(job) => Response(write(job), headers = Seq("Content-Type" -> "application/json"))
                case None => Response("""{"error":"job not found"}""", statusCode = 404,
                    headers = Seq("Content-Type" -> "application/json"))
            }
        }
    }

    /**
     *  Requests cancellation of a Settings audio setup job.
     *  @param id       Job identifier.
     *  @param request  Authenticated HTTP request.
     *  @return         204 when the job was found, otherwise 404.
     */
    @cask.route("/audio/setup/jobs/:id/cancel", methods = Seq("post", "options"))
    def cancelAudioSetupJob(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            if (AudioSetupJobManager.cancel(id)) Response("", statusCode = 204)
            else Response("""{"error":"job not found"}""", statusCode = 404,
                headers = Seq("Content-Type" -> "application/json"))
        }
    }

    /**
     *  Resolves a generic setup approval prompt.
     *  @param runId    Run identifier that owns the setup request.
     *  @param request  Authenticated HTTP request with `requestId` and `decision`.
     *  @return         204 on success, 404 for unknown requests, 409 if completed, or 400 for invalid decisions.
     */
    @cask.route("/setup/:runId", methods = Seq("post", "options"))
    def resolveSetup(runId: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val body = ujson.read(request.text())
            val requestId = body.objOpt.flatMap(_.get("requestId")).flatMap(_.strOpt).getOrElse("")
            val decision = body.objOpt.flatMap(_.get("decision")).flatMap(_.strOpt).flatMap(SetupDecision.fromWire)
            decision match
            {
                case None =>
                    Response("""{"error":"invalid setup decision"}""", statusCode = 400,
                        headers = Seq("Content-Type" -> "application/json"))
                case Some(value) =>
                    SetupCoordinator.resolve(runId, requestId, value) match
                    {
                        case SetupCoordinator.ResolveResult.Completed =>
                            Response("", statusCode = 204)
                        case SetupCoordinator.ResolveResult.Unknown =>
                            Response("""{"error":"setup request not found"}""", statusCode = 404,
                                headers = Seq("Content-Type" -> "application/json"))
                        case SetupCoordinator.ResolveResult.AlreadyCompleted =>
                            Response("""{"error":"setup request already completed"}""", statusCode = 409,
                                headers = Seq("Content-Type" -> "application/json"))
                    }
            }
        }
    }

    /**
     *  Parses requested audio components from a setup request body.
     *  @param request  Authenticated HTTP request.
     *  @return         Component identifiers or a validation error.
     */
    private def audioNeedsFromRequest(request: Request): Either[String, Set[String]] =
    {
        val allowed = Set("whisper-cli", "ffmpeg", "model", "yt-dlp")
        val body = request.text().trim
        if (body.isEmpty) Right(allowed)
        else
        {
            try
            {
                val json = ujson.read(body)
                json.objOpt match
                {
                    case None => Left("invalid JSON body")
                    case Some(obj) =>
                        obj.get("components") match
                        {
                            case None => Right(allowed)
                            case Some(value) =>
                                value.arrOpt match
                                {
                                    case None => Left("invalid audio component list")
                                    case Some(items) =>
                                        val parsed = items.flatMap(_.strOpt).map(_.trim).filter(_.nonEmpty).toSet
                                        if (parsed.subsetOf(allowed) && parsed.nonEmpty) Right(parsed)
                                        else Left("invalid audio component list")
                                }
                        }
                }
            }
            catch
            {
                case NonFatal(_) => Left("invalid JSON body")
            }
        }
    }

    // --- Permissions ---

    /**
     *  Receives a permission decision from the UI modal and unblocks the suspended agent run.
     *  Legacy body JSON: `{"requestId":"...", "decision":"granted"|"denied", "ttl":"Once"|"ForSession"|"Always", "pathPrefix":"..."|null}`.
     *  Per-target body JSON additionally carries `targets:[{"key":"...","ttl":"Once"|"ForSession"|"Always"|null}]`.
     *  An explicit top-level `denied` wins even when `targets` is present.
     *  Returns 204 on success, 404 for an unknown request, or 409 if already completed.
     *  @param runId    Run identifier that owns the permission request.
     *  @param request  Authenticated HTTP request containing the decision payload.
     *  @return         Empty success response or a JSON error response.
     */
    @cask.route("/permissions/:runId", methods = Seq("post", "options"))
    def resolvePermission(runId: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val body      = ujson.read(request.text())
            val requestId = body.obj.get("requestId").map(_.str).getOrElse("")
            val decision  = PermissionDecisionCodec.parse(body)
            PermissionCoordinator.resolve(runId, requestId, decision) match
            {
                case PermissionCoordinator.ResolveResult.Completed =>
                    Response("", statusCode = 204)
                case PermissionCoordinator.ResolveResult.Unknown =>
                    Response("""{"error":"permission request not found"}""", statusCode = 404,
                        headers = Seq("Content-Type" -> "application/json"))
                case PermissionCoordinator.ResolveResult.AlreadyCompleted =>
                    Response("""{"error":"permission request already completed"}""", statusCode = 409,
                        headers = Seq("Content-Type" -> "application/json"))
            }
        }
    }

    // --- Agent turns ---

    /**
     *  Returns all [[AgentTurn]] trajectory records for session `id`, ordered by timestamp.
     *  Each turn includes the ordered list of intermediate steps (thinking + tool calls)
     *  that the UI renders as collapsible steps above the final assistant message.
     *  @param id      Session identifier.
     *  @param request Incoming HTTP request (used for auth).
     *  @return        JSON array of [[AgentTurn]] objects.
     */
    @cask.route("/sessions/:id/agent-turns", methods = Seq("get", "options"))
    def agentTurns(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val turns = agentTurnStore.listForSession(id)
            Response(write(turns), headers = Seq("Content-Type" -> "application/json"))
        }
    }

    // --- Token usage ---

    /**
     *  Returns all token-usage records for session `id` in chronological order.
     *  @param id       Session identifier from the route.
     *  @param request  Authenticated HTTP request.
     *  @return         JSON response containing token-usage records.
     */
    @cask.route("/sessions/:id/token-usage", methods = Seq("get", "options"))
    def tokenUsage(id: String, request: Request): Response[Response.Data] =
    {
        withAuth(request) {
            val usage = runStore.tokenUsageForSession(id)
            Response(write(usage), headers = Seq("Content-Type" -> "application/json"))
        }
    }

    // --- Log streaming ---

    /**
     *  Issues a short-lived, single-use ticket for the log-stream WebSocket.
     *  Browsers cannot set `Authorization` headers on `WebSocket` connections,
     *  so the log viewer exchanges its bearer token for a `?ticket=` value here
     *  instead of sending the long-lived token in a URL.
     *
     *  @param request  Incoming HTTP request; must carry bearer auth.
     *  @return         JSON `{"ticket": "<value>"}` on success.
     */
    @cask.route("/log/ticket", methods = Seq("post", "options"))
    def logTicket(request: Request): Response[Response.Data] =
        withAuth(request) {
            val ticket = Auth.issueTicket()
            Response(s"""{"ticket":"$ticket"}""",
                     headers = Seq("Content-Type" -> "application/json"))
        }

    /**
     *  WebSocket endpoint for streaming log lines.
     *  On connect: replays last 200 lines of agentica.log, then tails the file
     *  at 100ms intervals until the client disconnects.
     *  Authentication is provided via a single-use `ticket` query parameter
     *  issued by [[logTicket]]; the long-lived bearer token is not accepted here.
     *  @param ticket  One-time ticket passed as a query parameter.
     *  @param request Incoming HTTP upgrade request.
     *  @return        A [[cask.WsHandler]] that drives the WebSocket lifecycle.
     */
    @cask.websocket("/log/stream")
    def logStream(ticket: String = "", request: Request): cask.WsHandler =
    {
        Auth.consumeTicket(ticket) match
        {
            case Left(_) =>
                cask.WsHandler { channel =>
                    channel.send(cask.Ws.Text("""{"error":"unauthorized"}"""))
                    channel.send(cask.Ws.Close())
                    cask.WsActor { case _ => () }
                }
            case Right(_) =>
                cask.WsHandler { channel =>
                    val logFile  = agentica.platform.AppDirs.logFile
                    var lastPos  = 0L

                    // Replay last 200 lines
                    val replayLines = if (Files.exists(logFile))
                    {
                        val allLines = Files.readAllLines(logFile).asScala
                        lastPos = Files.size(logFile)
                        allLines.takeRight(200)
                    }
                    else
                    {
                        Seq.empty
                    }

                    replayLines.foreach { line =>
                        channel.send(cask.Ws.Text(line))
                    }
                    // Synthetic marker so the viewer can render a visual boundary
                    channel.send(cask.Ws.Text("""{"__replay_end":true}"""))

                    // Tail the log file on a daemon thread until the channel closes
                    val tailThread = new Thread(() =>
                    {
                        try
                        {
                            while (!Thread.currentThread().isInterrupted())
                            {
                                Thread.sleep(100)
                                if (Files.exists(logFile))
                                {
                                    val currentSize = Files.size(logFile)
                                    if (currentSize > lastPos)
                                    {
                                        val raf = new java.io.RandomAccessFile(logFile.toFile, "r")
                                        try
                                        {
                                            raf.seek(lastPos)
                                            var line = raf.readLine()
                                            while (line != null)
                                            {
                                                val utf8Line = new String(
                                                    line.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1),
                                                    java.nio.charset.StandardCharsets.UTF_8
                                                )
                                                channel.send(cask.Ws.Text(utf8Line))
                                                line = raf.readLine()
                                            }
                                            lastPos = raf.getFilePointer()
                                        }
                                        finally
                                        {
                                            raf.close()
                                        }
                                    }
                                    else if (currentSize < lastPos)
                                    {
                                        lastPos = 0L
                                    }
                                }
                            }
                        }
                        catch
                        {
                            case _: InterruptedException => ()
                        }
                    })
                    tailThread.setDaemon(true)
                    tailThread.start()

                    cask.WsActor(
                    {
                        case cask.Ws.Close(_, _)  => tailThread.interrupt()
                        case cask.Ws.ChannelClosed() => tailThread.interrupt()
                        case _: cask.Ws.Event      => ()
                    }: PartialFunction[cask.Ws.Event, Unit]
                    )
                }
        }
    }

    // --- Static files for log viewer ---

    /**
     *  Serves the log-viewer.html page.
     *  @param token    Optional legacy query token; the viewer normally reads its ticket from the URL fragment.
     *  @param request  HTTP request for the log viewer page.
     *  @return         HTML response, or 404 when the asset is missing.
     */
    @cask.route("/log-viewer.html", methods = Seq("get"))
    def logViewerPage(token: String = "", request: Request): Response[Response.Data] =
    {
        val file = uiRoot.resolve("log-viewer.html")
        if (Files.exists(file))
        {
            Response(Files.readString(file), headers = Seq("Content-Type" -> "text/html"))
        }
        else
        {
            Response("<h1>Log viewer not found</h1>", statusCode = 404)
        }
    }

    initialize()
}

/**
 *  Parses research-mode request bodies for the HTTP adapter.
 *  Kept separate from [[Routes]] so malformed-input behavior can be tested
 *  without starting a server or constructing the full route dependency graph.
 */
private[server] object ResearchModeRequestCodec
{
    /**
     *  Parses a request body of the form `{"enabled": true}`.
     *  The field is required and must be a JSON boolean; malformed JSON,
     *  non-object bodies, missing fields, and non-boolean values are rejected.
     *  @param text  Raw request body.
     *  @return      `Some(enabled)` for a valid body, otherwise `None`.
     */
    def parse(text: String): Option[Boolean] =
        try
        {
            ujson.read(text).objOpt.flatMap(_.get("enabled")).flatMap(_.boolOpt)
        }
        catch
        {
            case NonFatal(_) => None
        }
}

/**
 *  Parses permission-decision request bodies for the HTTP adapter.
 *  Kept separate from [[Routes]] so the wire contract can be tested without
 *  starting a server or constructing the full route dependency graph.
 */
private[server] object PermissionDecisionCodec
{
    /**
     *  Parses one permission-decision body.
     *  A top-level `denied` decision always wins; otherwise a `targets` array
     *  selects independent per-target decisions, and legacy bodies use the
     *  single `granted`/`denied` decision.
     *  @param body  Parsed JSON request body.
     *  @return      User decision suitable for [[PermissionCoordinator.resolve]].
     */
    def parse(body: ujson.Value): GrantDecision =
        body.objOpt match
        {
            case None => GrantDecision.Denied
            case Some(fields) =>
                val topLevel = fields.get("decision").flatMap(_.strOpt).getOrElse("")
                if (topLevel == "denied") GrantDecision.Denied
                else if (fields.contains("targets"))
                    GrantDecision.PerTarget(parseTargets(fields.get("targets")))
                else if (topLevel == "granted")
                {
                    val ttl = fields.get("ttl").flatMap(_.strOpt).flatMap(ttlFromWire).getOrElse(GrantTTL.Once)
                    val pathPrefix = fields.get("pathPrefix").flatMap(value =>
                        if (value.isNull) None else value.strOpt
                    )
                    GrantDecision.Granted(ttl = ttl, pathPrefix = pathPrefix)
                }
                else GrantDecision.Denied
        }

    /**
     *  Parses the per-target decision array, dropping malformed entries.
     *  Missing or invalid TTLs become `None`, which the middleware treats as denial.
     *  @param value  Raw `targets` value, when present.
     *  @return       Valid target decisions in wire order.
     */
    private def parseTargets(value: Option[ujson.Value]): List[PermissionTargetDecision] =
        value.flatMap(_.arrOpt).map(_.toList).getOrElse(Nil).flatMap { item =>
            item.objOpt.flatMap { fields =>
                fields.get("key").flatMap(_.strOpt).map { key =>
                    PermissionTargetDecision(key, fields.get("ttl").flatMap(_.strOpt).flatMap(ttlFromWire))
                }
            }
        }

    /**
     *  Maps a wire TTL string to its grant duration.
     *  @param value  Wire value.
     *  @return       Matching duration, or `None` for malformed input.
     */
    private def ttlFromWire(value: String): Option[GrantTTL] =
        value match
        {
            case "Once"       => Some(GrantTTL.Once)
            case "ForSession" => Some(GrantTTL.ForSession)
            case "Always"     => Some(GrantTTL.Always)
            case _            => None
        }
}
