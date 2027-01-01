package agentica

import agentica.agent.{AgentLoop, ContextManager}
import agentica.llm.{LLMProvider, OllamaProvider, OpenAIProvider}
import agentica.observability.{TokenAccounting, TraceLogger}
import agentica.permissions.ScopeStoreImpl
import agentica.platform.{AppDirs, StartupMaintenance}
import agentica.search.SearchIndexImpl
import agentica.secrets.{APIKeyService, APIKeySlugs}
import agentica.server.{Routes, SecretRoutes}
import agentica.session.{AgentTurnStore, MemoryStoreImpl, MessageStore, ProjectStore, RunStore, SessionStore}
import agentica.settings.{AppSettings, SettingsStore}
import agentica.shell.{CommandRegistry, SessionScratchpad, VirtualShell}
import agentica.skills.{ClasspathSkillSource, FilesystemSkillSource, SkillStore}
import agentica.doc.{DocFontLoader, DocToolDetector}
import agentica.tools.deps.DepsCheck
import agentica.tools.audio.{DocsTranscribeAudio, MediaTranscribeYoutube}
import agentica.tools.files.{FilesList, FilesRead, FilesReadDOCXToMarkdown, FilesReadImageToMarkdown, FilesReadPDFToMarkdown, FilesReadPPTXToMarkdown, FilesSearch, FilesStat, FilesWrite}
import agentica.tools.memory.{MemoryGet, MemoryList, MemorySet}
import agentica.tools.skills.{SkillsList, SkillsRead}
import agentica.tools.web.{WebFetch, WebSearch}
import agentica.workspace.{EphemeralWorkspaceCleanupTask, EphemeralWorkspaceStore}
import java.net.ServerSocket
import java.nio.file.{Path, Paths}

/** Application entry point for the Agentica local backend.
 *  Initialises the database, wires dependencies, prints the selected port,
 *  then starts the Cask HTTP server.
 */
object BackendServer extends cask.Main 
{
    // Required for HttpClient to send the Connection header (used by OpenAIProvider).
    // Must be set before any HttpClient is constructed; doing it here covers all launch modes
    // (mvn exec:java, fat-jar, tests) without relying on JVM command-line flags.
    System.setProperty("jdk.httpclient.allowRestrictedHeaders", "connection")

    // PDFBox uses AWT (Graphics2D) for page rendering. On a headless Linux server without
    // a display, AWT's font subsystem can hang indefinitely trying to connect to X11.
    // This must be set before any PDFBox or ImageIO class is loaded.
    System.setProperty("java.awt.headless", "true")

    // Eagerly initialise log4j's LogManager in a controlled context. PDFBox/POI reach
    // log4j indirectly through commons-logging's Log4jApiLogFactory, and Undertow's JBoss
    // Logging probes it during provider detection — in the fat-jar launch the first touch
    // otherwise happens inside third-party static initialisers, where the clinit fails and
    // the JVM permanently poisons the class (every later PDF conversion then dies with
    // "Could not initialize class org.apache.logging.log4j.LogManager"). Initialising it
    // here, before any of those paths run, initialises the class once and for all.
    // Failure is non-fatal: logging degrades, the server still starts.
    try
    {
        Class.forName("org.apache.logging.log4j.LogManager")
    }
    catch
    {
        case t @ (_: Exception | _: LinkageError) =>
            System.err.println(s"[startup] warning: log4j initialisation failed — PDF/DOCX conversion may be unavailable: $t")
    }

    /** Binds a [[java.net.ServerSocket]] on port 0 to let the OS pick a free port,
     *  then immediately releases the socket and returns the port number.
     */
    private def findFreePort(): Int =
    {
        val s = ServerSocket(0)
        val p = s.getLocalPort
        s.close()
        p
    }

    // --- Port selection + binding ---
    //override val port = sys.env.get("AGENTICA_PORT").flatMap(_.toIntOption).getOrElse(findFreePort())
    override val port = sys.env.getOrElse("AGENTICA_PORT", "11211").toInt
    override val host = sys.env.getOrElse("AGENTICA_HOST", "127.0.0.1")

    // --- Database setup ---
    val dbm  = agentica.dal.DBManager.forSqliteFile(AppDirs.dbPath.toString)
    val conn = () => dbm.dataSource.getConnection()

    val sessionStore   = SessionStore(dbm)
    val projectStore   = ProjectStore(dbm)
    val messageStore   = MessageStore(dbm)
    val runStore       = RunStore(dbm)
    val agentTurnStore = AgentTurnStore(dbm)
    val settingsStore  = SettingsStore(AppDirs.settingsPath)
    val apiKeyService  = APIKeyService.create(settingsStore)
    val memoryStore    = MemoryStoreImpl(dbm)
    val scopeStore     = ScopeStoreImpl(dbm)
    val searchIndex    = SearchIndexImpl(conn)
    val ephemeralWorkspaces = new EphemeralWorkspaceStore()
    val skillStore     = new SkillStore(List(
        new FilesystemSkillSource(AppDirs.skillsDir, "user"),
        new ClasspathSkillSource("skills", "skills/index.txt", "bundled")
    ))

    projectStore.init()
    sessionStore.init()
    messageStore.init()
    runStore.init()
    agentTurnStore.init()
    memoryStore.init()
    scopeStore.init()
    searchIndex.init()

    // --- Startup maintenance ---
    val startupMaintenance = new StartupMaintenance(Seq(
        new EphemeralWorkspaceCleanupTask(sessionStore, ephemeralWorkspaces)
    ))
    startupMaintenance.run()

    // --- Document tool detection + font registration ---
    DocToolDetector.status   // eagerly trigger detection; result is cached
    DocFontLoader.init()

    // --- Settings + Dependencies ---
    val settings        = apiKeyService.migrate(settingsStore.load())
    val effectiveSettings = apiKeyService.withResolvedKeys(settings)
    val llmProviderType = sys.env.getOrElse("LLM_PROVIDER", "openai")

    /**
     *  Constructs the primary [[LLMProvider]] from the given settings.
     *  When `LLM_PROVIDER=ollama`, uses [[OllamaProvider]] with env-supplied base URL and model.
     *  Otherwise defaults to [[OpenAIProvider]] using the settings' server URL, model, and API key.
     *  @param settings  Application settings to read server URL, model name, and API key from.
     *  @return   A freshly constructed [[LLMProvider]] instance.
     */
    def buildLLMProvider(settings: AppSettings): LLMProvider = llmProviderType match
    {
        case "ollama" =>
            val baseURL = sys.env.getOrElse("OLLAMA_BASE_URL", "http://localhost:11434")
            val model   = sys.env.getOrElse("OLLAMA_MODEL", "llama3.2")
            OllamaProvider(baseURL = baseURL, modelName = model)
        case _ =>
            val apiKey = apiKeyService.get(APIKeySlugs.LLM).getOrElse("lm-studio")
            OpenAIProvider(
                baseURL = settings.llm.serverURL,
                modelName = settings.llm.modelName,
                apiKey = apiKey
            )
    }

    /**
     *  Constructs an optional Vision [[LLMProvider]] from the given settings.
     *  Returns `Some` only when both `vlmServerURL` and `vlmModel` are non-empty.
     *  Falls back to the `VLM_API_KEY` environment variable when no API key is configured.
     *  Reasoning is always disabled for VLM calls (`reasoning_effort=none` plus
     *  `chat_template_kwargs.enable_thinking=false`) — transcription doesn't benefit
     *  from thinking and it multiplies latency several-fold.
     *  @param settings  Application settings to read VLM server URL, model name, and API key from.
     *  @return          `Some` [[OpenAIProvider]] configured for vision calls, or `None` if VLM is not configured.
     */
    def buildVLMProvider(settings: AppSettings): Option[LLMProvider] =
        val hasUrl   = settings.vlm.serverURL.nonEmpty
        val hasModel = settings.vlm.model.nonEmpty
        if (hasUrl && hasModel)
            val vlmAPIKey = apiKeyService.get(APIKeySlugs.VLM).getOrElse("lm-studio")
            Some(OpenAIProvider(
                baseURL = settings.vlm.serverURL,
                modelName = settings.vlm.model,
                apiKey = vlmAPIKey,
                reasoningEffort = Some("none")
            ))
        else
            if (hasUrl && !hasModel)
                TraceLogger.warn("-", "vlm_provider_partial_config",
                    Map("hasUrl" -> hasUrl.toString, "hasModel" -> hasModel.toString,
                        "vlmServerURL" -> settings.vlm.serverURL, "vlmModel" -> settings.vlm.model))
            None

    val llmProvider = buildLLMProvider(settings)
    val vlmProvider = buildVLMProvider(settings)
    val accounting    = TokenAccounting(runStore)

    val commandRegistry = CommandRegistry()
    commandRegistry.register(FilesRead)
    commandRegistry.register(FilesWrite)
    commandRegistry.register(FilesList)
    commandRegistry.register(FilesSearch)
    commandRegistry.register(FilesStat)
    commandRegistry.register(MemorySet)
    commandRegistry.register(MemoryGet)
    commandRegistry.register(MemoryList)
    commandRegistry.register(DepsCheck)
    commandRegistry.register(FilesReadPDFToMarkdown)
    commandRegistry.register(FilesReadDOCXToMarkdown)
    commandRegistry.register(FilesReadPPTXToMarkdown)
    commandRegistry.register(FilesReadImageToMarkdown)
    commandRegistry.register(new DocsTranscribeAudio())
    commandRegistry.register(new MediaTranscribeYoutube())
    commandRegistry.register(new WebSearch())
    commandRegistry.register(new WebFetch())
    commandRegistry.register(SkillsList)
    commandRegistry.register(SkillsRead)

    ContextManager.applyToolIndex(commandRegistry.helpIndex)
    ContextManager.applySkillIndex(skillStore.index())

    val virtualShell = VirtualShell(commandRegistry)
    val agentEngine  = AgentLoop(
        llmProvider,
        vlmProvider,
        messageStore,
        runStore,
        agentTurnStore,
        accounting,
        virtualShell,
        effectiveSettings,
        scopeStore,
        memoryStore,
        sessionStore,
        searchIndex,
        skillStore
    )

    // UI root: AGENTICA_UI_ROOT env var, or ../ui relative to the working directory
    val uiRoot: Path  = Paths.get(sys.env.getOrElse("AGENTICA_UI_ROOT", "../ui")).toAbsolutePath.normalize()

    // --- Logging startup ---
    TraceLogger.info("-", "backend_start", Map(
        "port"     -> port.toString,
        "db"       -> AppDirs.dbPath.toString,
        "provider" -> llmProviderType,
        "model"    -> llmProvider.modelName,
        "vlm"      -> vlmProvider.map(_.modelName).getOrElse("(using primary LLM)")
    ))

    // --- Announce selected port for launch scripts and future launchers ---
    println(s"Starting backend on PORT=$port")
    System.out.flush()

    // --- Start HTTP server ---
    val onSettingsSaved: AppSettings => Unit = s => {
        val effective = apiKeyService.withResolvedKeys(s)
        agentEngine.updateProviders(buildLLMProvider(effective), buildVLMProvider(effective))
        agentEngine.updateSettings(effective)
    }

    override val allRoutes = Seq(
        Routes(
            sessionStore    = sessionStore,
            projectStore    = projectStore,
            messageStore    = messageStore,
            runStore        = runStore,
            agentTurnStore  = agentTurnStore,
            settingsStore   = settingsStore,
            apiKeyService   = apiKeyService,
            memoryStore     = memoryStore,
            scopeStore      = scopeStore,
            commandRegistry = commandRegistry,
            agentEngine     = agentEngine,
            uiRoot          = uiRoot,
            ephemeralWorkspaces = ephemeralWorkspaces,
            onSettingsSaved = onSettingsSaved,
            searchIndex     = searchIndex
        ),
        SecretRoutes(
            settingsStore   = settingsStore,
            apiKeyService   = apiKeyService,
            onSettingsSaved = onSettingsSaved
        )
    )
    TraceLogger.info("-", "http_server_start", Map("port" -> port.toString))
}
