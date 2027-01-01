package agentica.settings

import upickle.default.*
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import scala.util.control.NonFatal

/** LLM API endpoint to use for inference calls. */
enum APIMode
{
    case ChatCompletions // Chat Completions — stateless, full context sent each turn (default)
    case Responses       // Responses API   — stateful, server retains context via response ID
}

object APIMode
{
    given ReadWriter[APIMode] = readwriter[String].bimap(
        mode => mode.toString.toLowerCase,
        str  => str.toLowerCase match
            case "responses" => Responses
            case _           => ChatCompletions
    )
}

/**
 *  General application and agent-loop settings from the General settings tab.
 *  @param theme                   UI theme identifier, currently `"light"` or `"dark"`.
 *  @param showStatusLine          Whether to show the status line at the bottom of the chat pane.
 *  @param debugMode               When true, page images sent to the VLM are saved alongside the source
 *                                 document in a `<stem>_debug/` subdirectory for inspection.
 *  @param allowedRoots            Workspace roots permitted for session `rootPath`, joined by the OS
 *                                 path separator (`:` on Linux/macOS, `;` on Windows). Empty means the
 *                                 OS user home directory. `AGENTICA_ALLOWED_ROOTS` overrides this.
 *  @param maxAgentLoopIterations  Maximum number of plan→act→observe loop iterations per agent run.
 *  @param contextBudgetTokens     Approximate token budget for the sliding context window.
 */
case class GeneralSettings(
    theme:                   String  = "light",
    showStatusLine:          Boolean = false,
    debugMode:               Boolean = false,
    allowedRoots:            String  = "",
    maxAgentLoopIterations:  Int     = 20,
    contextBudgetTokens:     Int     = 8000
) derives ReadWriter

/**
 *  Primary LLM provider settings from the LLM settings tab.
 *  @param serverURL  Base URL of the OpenAI-compatible LLM server.
 *  @param apiKey     API key for the LLM server (empty string means no auth / local server).
 *  @param modelName  Model identifier sent to the LLM server.
 *  @param apiMode    LLM API to use: [[APIMode.ChatCompletions]] (default) or [[APIMode.Responses]].
 */
case class LLMSettings(
    serverURL: String  = "http://172.23.64.1:1234",
    apiKey:    String  = "",
    modelName: String  = "google/gemma-4-12b-qat",
    apiMode:   APIMode = APIMode.ChatCompletions
) derives ReadWriter

/**
 *  Vision LLM provider settings from the VLM settings tab.
 *  @param serverURL    Base URL of the Vision LLM server (empty = use primary LLM).
 *  @param apiKey       API key for the VLM server (empty string means no auth / local server).
 *  @param model        Model identifier for Vision LLM calls (default `lfm3-vl-2b`; ignored when `serverURL` is empty).
 *  @param parallelism  Number of concurrent VLM calls when transcribing document pages (default 4).
 */
case class VLMSettings(
    serverURL:   String = "",
    apiKey:      String = "",
    model:       String = "lfm3-vl-2b",
    parallelism: Int    = 4
) derives ReadWriter

/**
 *  Web search and web fetch settings from the Web settings tab.
 *  @param searchProvider          Keyed web-search provider selection: `auto`, `brave`, `tavily`, `you`, or `serpapi`.
 *  @param braveAPIKey             Brave Search API key (empty means use `BRAVE_API_KEY` when present).
 *  @param tavilyAPIKey            Tavily Search API key (empty means use `TAVILY_API_KEY` when present).
 *  @param youAPIKey               You.com Search API key (empty means use `YDC_API_KEY`/`YOU_API_KEY` when present).
 *  @param serpAPIKey              SerpApi API key (empty means use `SERPAPI_KEY`/`SERPAPI_API_KEY` when present).
 *  @param fetchPDFTextFallback    Allow PDFBox text-layer fallback when no vision-capable provider exists.
 *  @param trustedDomains          User-configured domains that skip the first-seen-domain prompt.
 *  @param trustPopularDomains     Whether the embedded Tranco top-10,000 seed suppresses domain prompts.
 */
case class WebSettings(
    searchProvider:        String       = "auto",
    braveAPIKey:           String       = "",
    tavilyAPIKey:          String       = "",
    youAPIKey:             String       = "",
    serpAPIKey:            String       = "",
    fetchPDFTextFallback:  Boolean      = true,
    trustedDomains:        List[String] = Nil,
    trustPopularDomains:   Boolean      = true
) derives ReadWriter

/**
 *  Audio transcription settings from the Audio settings tab.
 *  @param provider             Audio transcription provider (`local` for now; server reserved).
 *  @param whisperExecutable    Explicit `whisper-cli` path; empty means auto-detect or managed.
 *  @param whisperVariant       Windows whisper.cpp variant: `auto`, `cpu`, `cuda118`, or `cuda124`.
 *  @param ffmpegExecutable     Explicit `ffmpeg` path; empty means auto-detect or managed.
 *  @param model                Whisper model identifier.
 *  @param modelPath            Explicit Whisper model path; empty means managed model path.
 *  @param useGPU               Whether to allow GPU acceleration in `whisper-cli`.
 *  @param ytDlpExecutable      Explicit `yt-dlp` path; empty means auto-detect or managed.
 */
case class AudioSettings(
    provider:          String  = "local",
    whisperExecutable: String  = "",
    whisperVariant:    String  = "auto",
    ffmpegExecutable:  String  = "",
    model:             String  = "large-v3-turbo",
    modelPath:         String  = "",
    useGPU:            Boolean = true,
    ytDlpExecutable:   String  = ""
) derives ReadWriter

/**
 *  User-configurable application settings persisted outside the SQLite database,
 *  grouped by Settings UI section.
 *  @param general  General application and agent-loop settings.
 *  @param llm      Primary LLM provider settings.
 *  @param vlm      Vision LLM provider settings.
 *  @param web      Web search and fetch settings.
 *  @param audio    Audio transcription settings.
 */
case class AppSettings(
    general: GeneralSettings = GeneralSettings(),
    llm:     LLMSettings     = LLMSettings(),
    vlm:     VLMSettings     = VLMSettings(),
    web:     WebSettings     = WebSettings(),
    audio:   AudioSettings   = AudioSettings()
)

object AppSettings:
    given ReadWriter[AppSettings] = macroRW[AppSettings]

    private val KnownSections = Set("general", "llm", "vlm", "web", "audio")

    /**
     *  Merges a partial settings JSON object over existing settings. Known nested
     *  sections are merged recursively, so omitted fields within a section retain
     *  their current values. Malformed JSON and type mismatches propagate the
     *  underlying parse failure.
     *  @param current   Currently persisted settings.
     *  @param patchText Partial JSON object submitted by the client.
     *  @return          Merged settings ready for normalization and persistence.
     *  @throws IllegalArgumentException When the patch is valid JSON but not an object.
     */
    def mergePatch(current: AppSettings, patchText: String): AppSettings =
    {
        val patch = ujson.read(patchText) match
        {
            case obj: ujson.Obj => obj
            case _              => throw new IllegalArgumentException("settings patch must be a JSON object")
        }
        val merged = writeJs(current) match
        {
            case obj: ujson.Obj => obj
            case _              => ujson.Obj()
        }
        mergeSection(merged, patch)
        read[AppSettings](ujson.write(merged))
    }

    /**
     *  Recursively merges known settings sections from a patch into a base JSON object.
     *  @param base   Base settings JSON object to update in place.
     *  @param patch  Patch JSON object.
     */
    private def mergeSection(base: ujson.Obj, patch: ujson.Obj): Unit =
    {
        patch.obj.foreach { case (key, value) =>
            (base.obj.get(key), value) match
            {
                case (Some(existing: ujson.Obj), incoming: ujson.Obj) if KnownSections.contains(key) =>
                    mergeSection(existing, incoming)
                case _ =>
                    base.obj(key) = value
            }
        }
    }

/**
 *  JSON-backed store for Agentica application settings.
 *  The settings file is stored under [[agentica.platform.AppDirs.dataDir]],
 *  next to the SQLite database, and is created with defaults on first read.
 *  @param path  Absolute path to the `settings.json` file.
 */
class SettingsStore(path: Path)
{
    private val defaultSettings = AppSettings()

    /**
     *  Loads settings from disk, creating a default file if none exists.
     *  Invalid or unreadable JSON falls back to default settings.
     *  @return  Persisted settings or defaults when the file is absent or invalid.
     */
    def load(): AppSettings =
    {
        this.synchronized {
            if (!Files.exists(path))
            {
                save(defaultSettings)
                defaultSettings
            }
            else
            {
                restrictPermissions()
                val text = Files.readString(path, StandardCharsets.UTF_8)
                try
                {
                    val parsed = read[AppSettings](text)
                    normalize(parsed)
                }
                catch
                {
                    case _: Exception => defaultSettings
                }
            }
        }
    }

    /**
     *  Persists settings to disk after normalizing supported values.
     *  Writes every field explicitly via ujson.Obj so the file is always
     *  self-documenting — upickle 4.x macroRW omits fields that equal their
     *  default value, which would produce an opaque {} for a default AppSettings.
     *  @param settings  Settings submitted by the caller.
     *  @return          The normalized settings that were written.
     */
    def save(settings: AppSettings): AppSettings =
    {
        this.synchronized {
            val normalized = normalize(settings)
            val json = SettingsStore.toJSON(normalized)
            Files.createDirectories(path.getParent)
            Files.writeString(
                path,
                ujson.write(json, 2),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            )
            restrictPermissions()
            normalized
        }
    }

    /** Applies owner-only permissions when the filesystem supports POSIX attributes. */
    private def restrictPermissions(): Unit =
    {
        try
        {
            if (Files.getFileAttributeView(path, classOf[java.nio.file.attribute.PosixFileAttributeView]) != null)
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
        }
        catch
        {
            case NonFatal(_) => ()
        }
    }

    /** Restricts settings values to supported options. */
    private def normalize(settings: AppSettings): AppSettings =
    {
        val general = settings.general.copy(
            theme = settings.general.theme.toLowerCase match
            {
                case "dark" => "dark"
                case _      => "light"
            }
        )
        val vlm = settings.vlm.copy(
            parallelism = settings.vlm.parallelism.max(1).min(32)
        )
        val webSearchProvider = settings.web.searchProvider.trim.toLowerCase match
        {
            case "brave" | "tavily" | "you" | "serpapi" => settings.web.searchProvider.trim.toLowerCase
            case _                                      => "auto"
        }
        val web = settings.web.copy(
            searchProvider = webSearchProvider,
            braveAPIKey = settings.web.braveAPIKey.trim,
            tavilyAPIKey = settings.web.tavilyAPIKey.trim,
            youAPIKey = settings.web.youAPIKey.trim,
            serpAPIKey = settings.web.serpAPIKey.trim,
            trustedDomains = settings.web.trustedDomains
                .map(_.trim.toLowerCase)
                .filter(_.nonEmpty)
                .distinct
        )
        val audioProvider = settings.audio.provider.trim.toLowerCase match
        {
            case "server" => "server"
            case _        => "local"
        }
        val audioWhisperVariant = settings.audio.whisperVariant.trim.toLowerCase match
        {
            case "cpu" | "cuda118" | "cuda124" => settings.audio.whisperVariant.trim.toLowerCase
            case _                             => "auto"
        }
        val audioModel = Option(settings.audio.model.trim).filter(_.nonEmpty).getOrElse("large-v3-turbo")
        val audio = settings.audio.copy(
            provider = audioProvider,
            whisperExecutable = settings.audio.whisperExecutable.trim,
            whisperVariant = audioWhisperVariant,
            ffmpegExecutable = settings.audio.ffmpegExecutable.trim,
            model = audioModel,
            modelPath = settings.audio.modelPath.trim,
            ytDlpExecutable = settings.audio.ytDlpExecutable.trim
        )
        settings.copy(general = general, vlm = vlm, web = web, audio = audio)
    }
}

/**
 *  JSON rendering helpers for [[AppSettings]].
 */
object SettingsStore
{
    /**
     *  Renders all settings fields explicitly so the persisted/API shape stays
     *  self-documenting even when fields equal their defaults.
     *
     *  @param settings  Settings to render.
     *  @return          Complete JSON object representation.
     */
    def toJSON(settings: AppSettings): ujson.Obj =
        ujson.Obj(
            "general" -> ujson.Obj(
                "theme"                  -> ujson.Str(settings.general.theme),
                "showStatusLine"         -> ujson.Bool(settings.general.showStatusLine),
                "debugMode"              -> ujson.Bool(settings.general.debugMode),
                "allowedRoots"           -> ujson.Str(settings.general.allowedRoots),
                "maxAgentLoopIterations" -> ujson.Num(settings.general.maxAgentLoopIterations),
                "contextBudgetTokens"    -> ujson.Num(settings.general.contextBudgetTokens)
            ),
            "llm" -> ujson.Obj(
                "serverURL" -> ujson.Str(settings.llm.serverURL),
                "apiKey"    -> ujson.Str(settings.llm.apiKey),
                "modelName" -> ujson.Str(settings.llm.modelName),
                "apiMode"   -> ujson.Str(settings.llm.apiMode.toString.toLowerCase)
            ),
            "vlm" -> ujson.Obj(
                "serverURL"   -> ujson.Str(settings.vlm.serverURL),
                "apiKey"      -> ujson.Str(settings.vlm.apiKey),
                "model"       -> ujson.Str(settings.vlm.model),
                "parallelism" -> ujson.Num(settings.vlm.parallelism)
            ),
            "web" -> ujson.Obj(
                "searchProvider"       -> ujson.Str(settings.web.searchProvider),
                "braveAPIKey"          -> ujson.Str(settings.web.braveAPIKey),
                "tavilyAPIKey"         -> ujson.Str(settings.web.tavilyAPIKey),
                "youAPIKey"            -> ujson.Str(settings.web.youAPIKey),
                "serpAPIKey"           -> ujson.Str(settings.web.serpAPIKey),
                "fetchPDFTextFallback" -> ujson.Bool(settings.web.fetchPDFTextFallback),
                "trustedDomains"       -> ujson.Arr(settings.web.trustedDomains.map(ujson.Str(_))*),
                "trustPopularDomains"  -> ujson.Bool(settings.web.trustPopularDomains)
            ),
            "audio" -> ujson.Obj(
                "provider"          -> ujson.Str(settings.audio.provider),
                "whisperExecutable" -> ujson.Str(settings.audio.whisperExecutable),
                "whisperVariant"    -> ujson.Str(settings.audio.whisperVariant),
                "ffmpegExecutable"  -> ujson.Str(settings.audio.ffmpegExecutable),
                "model"             -> ujson.Str(settings.audio.model),
                "modelPath"         -> ujson.Str(settings.audio.modelPath),
                "useGPU"            -> ujson.Bool(settings.audio.useGPU),
                "ytDlpExecutable"   -> ujson.Str(settings.audio.ytDlpExecutable)
            )
        )
}
