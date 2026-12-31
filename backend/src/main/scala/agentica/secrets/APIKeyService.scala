package agentica.secrets

import agentica.observability.TraceLogger
import agentica.settings.{AppSettings, SettingsStore}
import com.github.javakeyring.{Keyring, PasswordAccessException}
import java.util.concurrent.{Callable, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.util.control.NonFatal

/** Stable provider key slugs shared by the UI, keychain, settings, search, and eval code. */
object APIKeySlugs
{
    /** Primary LLM provider slug. */
    val LLM = "llm"
    /** Vision LLM provider slug. */
    val VLM = "vlm"
    /** Brave Search API key slug. */
    val Brave = "brave"
    /** Tavily Search API key slug. */
    val Tavily = "tavily"
    /** You.com Search API key slug. */
    val You = "you"
    /** SerpApi Search API key slug. */
    val SerpApi = "serpapi"
    /** Valar hosted provider slug. */
    val Valar = "valar"
    /** OpenAI hosted provider slug. */
    val OpenAI = "openai"
    /** Anthropic hosted provider slug. */
    val Anthropic = "anthropic"

    /** Slugs exposed as settings fields in the UI and settings API. */
    val UISlugs: List[String] = List(LLM, VLM, Brave, Tavily, You, SerpApi)

    /** All recognized slugs, including host-derived eval provider slugs. */
    val All: List[String] = UISlugs ++ List(Valar, OpenAI, Anthropic)

    private val EnvNames: Map[String, List[String]] = Map(
        LLM       -> List("LLM_API_KEY"),
        VLM       -> List("VLM_API_KEY"),
        Brave     -> List("BRAVE_API_KEY"),
        Tavily    -> List("TAVILY_API_KEY"),
        You       -> List("YDC_API_KEY", "YOU_API_KEY"),
        SerpApi   -> List("SERPAPI_KEY", "SERPAPI_API_KEY"),
        Valar     -> List("VALAR_API_KEY"),
        OpenAI    -> List("OPENAI_API_KEY"),
        Anthropic -> List("ANTHROPIC_API_KEY")
    )

    /**
     *  Returns environment-variable aliases for a slug, in lookup order.
     *
     *  @param slug  Provider slug.
     *  @return      Environment variable names, or empty for unknown slugs.
     */
    def envNames(slug: String): List[String] = EnvNames.getOrElse(slug, Nil)

    /**
     *  Returns whether a slug is recognized by the key store.
     *
     *  @param slug  Candidate provider slug.
     *  @return      `true` when the slug is supported.
     */
    def isValid(slug: String): Boolean = All.contains(slug)

    /**
     *  Infers a keychain slug from a provider base URL host.
     *
     *  @param baseURL  Provider base URL.
     *  @return         Host-derived slug for known hosted providers, otherwise `None`.
     */
    def fromHost(baseURL: String): Option[String] =
    {
        val lower = Option(baseURL).getOrElse("").toLowerCase(java.util.Locale.ROOT)
        if (lower.contains("valarhq")) Some(Valar)
        else if (lower.contains("openai.com")) Some(OpenAI)
        else if (lower.contains("anthropic.com")) Some(Anthropic)
        else None
    }
}

/** Source that supplied a resolved provider API key. */
enum APIKeySource
{
    case Env
    case Keychain
    case Config
    case None
}

object APIKeySource
{
    /**
     *  Stable lowercase label used by the settings API and UI.
     *
     *  @return  `env`, `keychain`, `config`, or `none`.
     */
    extension (source: APIKeySource) def label: String = source match
    {
        case APIKeySource.Env      => "env"
        case APIKeySource.Keychain => "keychain"
        case APIKeySource.Config   => "config"
        case APIKeySource.None     => "none"
    }
}

/**
 *  Resolved key value together with where it came from.
 *
 *  @param value   Effective key value, or empty when unset.
 *  @param source  Source that supplied the value.
 */
case class ResolvedAPIKey(value: String, source: APIKeySource)

/**
 *  Keychain backend with a one-time bounded capability probe.
 *
 *  If probing fails or times out, the keychain is marked unavailable for the
 *  lifetime of the process and javakeyring is never called again.
 *
 *  @param serviceName     Keychain service name.
 *  @param probeTimeoutMs  Maximum time to wait for the capability probe.
 */
class KeychainAPIKeyStore(
    serviceName: String = "Agentica",
    probeTimeoutMs: Long = 2000L
)
{
    private var instance: Keyring = null

    /**
     *  Test-only constructor injecting a prepared javakeyring client.
     *
     *  @param serviceName     Keychain service name.
     *  @param probeTimeoutMs  Maximum time to wait for the capability probe.
     *  @param injected        Preconstructed keyring client.
     */
    private[agentica] def this(serviceName: String, probeTimeoutMs: Long, injected: Keyring) =
    {
        this(serviceName, probeTimeoutMs)
        this.instance = injected
    }

    private case class Availability(available: Boolean, reason: Option[String])

    private lazy val availability: Availability = probeBackend()

    /** Lazily creates and caches the javakeyring client. */
    private def keyring(): Keyring = this.synchronized {
        if (instance == null) instance = Keyring.create()
        instance
    }

    /** Probes the OS credential store with a read of a synthetic account. */
    private def probeKeyring(): Unit =
    {
        try keyring().getPassword(serviceName, "__agentica_probe__")
        catch
        {
            case _: PasswordAccessException => ()
        }
    }

    /**
     *  Runs the capability probe on a daemon thread with a bounded wait.
     *
     *  @return  Availability and optional failure reason.
     */
    private def probeBackend(): Availability =
    {
        val counter = new AtomicInteger(0)
        val executor = Executors.newSingleThreadExecutor(runnable => {
            val thread = new Thread(runnable, s"agentica-keychain-probe-${counter.incrementAndGet()}")
            thread.setDaemon(true)
            thread
        })
        try
        {
            val future = executor.submit(new Callable[Unit]
            {
                def call(): Unit = probeKeyring()
            })
            future.get(probeTimeoutMs, TimeUnit.MILLISECONDS)
            Availability(true, None)
        }
        catch
        {
            case _: java.util.concurrent.TimeoutException =>
                Availability(false, Some(s"OS keychain probe timed out after ${probeTimeoutMs}ms"))
            case NonFatal(t) =>
                Availability(false, Some(s"OS keychain unavailable: ${Option(t.getMessage).getOrElse(t.getClass.getSimpleName)}"))
        }
        finally
        {
            executor.shutdownNow()
        }
    }

    /**
     *  Returns whether the OS keychain passed its startup probe.
     *
     *  @return  `true` when keychain reads/writes are available.
     */
    def available: Boolean = availability.available

    /**
     *  Returns the reason the keychain is unavailable, if any.
     *
     *  @return  Diagnostic reason, or `None` when available.
     */
    def unavailableReason: Option[String] = availability.reason

    /**
     *  Reads a key from the OS keychain when available.
     *
     *  @param slug  Provider slug.
     *  @return      Stored key, or `None` when unavailable/absent.
     */
    def get(slug: String): Option[String] =
        if (!available) None
        else
            try Option(keyring().getPassword(serviceName, slug)).map(_.trim).filter(_.nonEmpty)
            catch
            {
                case _: PasswordAccessException => None
                case NonFatal(_)                => None
            }

    /**
     *  Writes a key to the OS keychain.
     *
     *  @param slug   Provider slug.
     *  @param value  Key value.
     *  @throws IllegalStateException when the keychain is unavailable.
     */
    def put(slug: String, value: String): Unit =
        if (!available)
            throw IllegalStateException(unavailableReason.getOrElse("OS keychain unavailable"))
        else
            keyring().setPassword(serviceName, slug, value)

    /**
     *  Deletes a key from the OS keychain when available.
     *
     *  @param slug  Provider slug.
     */
    def delete(slug: String): Unit =
        if (available)
            try keyring().deletePassword(serviceName, slug)
            catch
            {
                case _: PasswordAccessException => ()
                case NonFatal(_)                => ()
            }
}

/**
 *  Application key service: resolves, writes, migrates, and masks provider keys.
 *
 *  @param settingsStore  Settings store for config fallback and migration.
 *  @param keychain       Concrete OS keychain store.
 *  @param env            Environment lookup function, injectable for tests.
 */
class APIKeyService(
    val settingsStore: SettingsStore,
    private val keychain: KeychainAPIKeyStore,
    private val env: String => Option[String] = sys.env.get
)
{
    /**
     *  Resolves a provider key through env → keychain → settings fallback.
     *
     *  @param slug  Provider slug.
     *  @return      Effective value and source.
     */
    def resolve(slug: String): ResolvedAPIKey =
    {
        val readers: List[(APIKeySource, String => Option[String])] = List(
            APIKeySource.Env -> envValue,
            APIKeySource.Keychain -> keychainValue,
            APIKeySource.Config -> configValue
        )
        readers.iterator
            .flatMap { case (source, read) => read(slug).map(value => ResolvedAPIKey(value, source)) }
            .nextOption()
            .getOrElse(ResolvedAPIKey("", APIKeySource.None))
    }

    /**
     *  Returns the effective key value, if any.
     *
     *  @param slug  Provider slug.
     *  @return      Effective key value.
     */
    def get(slug: String): Option[String] = Option(resolve(slug).value).filter(_.nonEmpty)

    /**
     *  Writes a provider key, validating the slug.
     *
     *  @param slug   Provider slug.
     *  @param value  Key value.
     *  @return       Backend that received the write.
     *  @throws IllegalArgumentException when the slug is unknown or value is blank.
     */
    def put(slug: String, value: String): APIKeySource =
    {
        validateSlug(slug)
        val trimmed = Option(value).getOrElse("").trim
        require(trimmed.nonEmpty, s"API key value for '$slug' must not be empty")
        if (keychain.available)
        {
            keychain.put(slug, trimmed)
            setConfigValue(slug, "")
            APIKeySource.Keychain
        }
        else
        {
            setConfigValue(slug, trimmed)
            APIKeySource.Config
        }
    }

    /**
     *  Deletes a provider key from keychain and config fallback.
     *
     *  @param slug  Provider slug.
     *  @throws IllegalArgumentException when the slug is unknown.
     */
    def delete(slug: String): Unit =
    {
        validateSlug(slug)
        if (keychain.available) keychain.delete(slug)
        setConfigValue(slug, "")
    }

    /**
     *  Returns whether the OS keychain is available.
     *
     *  @return  `true` when keychain is available.
     */
    def keychainAvailable: Boolean = keychain.available

    /**
     *  Returns the keychain unavailable diagnostic, if any.
     *
     *  @return  Diagnostic reason, or `None`.
     */
    def keychainWarning: Option[String] = keychain.unavailableReason

    /**
     *  Migrates plaintext settings keys into the keychain when available.
     *  Keys are left in settings when the keychain is unavailable or a write fails.
     *
     *  @param settings  Settings loaded from disk.
     *  @return          Settings after any successful migration.
     */
    def migrate(settings: AppSettings): AppSettings =
    {
        if (!keychainAvailable)
        {
            TraceLogger.info("-", "api_key_migration_skipped", Map("reason" -> keychainWarning.getOrElse("keychain unavailable")))
            settings
        }
        else
        {
            var updated = settings
            var changed = false
            APIKeySlugs.UISlugs.foreach { slug =>
                Option(configField(updated, slug)).map(_.trim).filter(_.nonEmpty).foreach { value =>
                    try
                    {
                        keychain.put(slug, value)
                        updated = setConfigField(updated, slug, "")
                        changed = true
                        TraceLogger.info("-", "api_key_migrated", Map("slug" -> slug))
                    }
                    catch
                    {
                        case NonFatal(t) =>
                            TraceLogger.warn("-", "api_key_migration_failed",
                                Map("slug" -> slug, "error" -> t.getClass.getSimpleName))
                    }
                }
            }
            if (changed) settingsStore.save(updated) else updated
        }
    }

    /**
     *  Returns a settings copy with all effective keys materialized for runtime use.
     *  The returned value is not persisted and should not be sent to the UI.
     *
     *  @param settings  Base settings.
     *  @return          Copy containing resolved secret values.
     */
    def withResolvedKeys(settings: AppSettings): AppSettings =
        APIKeySlugs.UISlugs.foldLeft(settings) { (acc, slug) =>
            val value = resolve(slug).value
            if (value.nonEmpty) setConfigField(acc, slug, value) else acc
        }

    /**
     *  Produces the masked settings JSON returned by the settings API.
     *  Secret values are blanked and replaced with set/source metadata.
     *
     *  @param settings  Current settings.
     *  @return          Masked JSON object.
     */
    def maskedSettings(settings: AppSettings): ujson.Obj =
    {
        val json = SettingsStore.toJSON(settings)
        def applyMeta(section: String, field: String, setField: String, sourceField: String, slug: String): Unit =
        {
            val obj = json.obj(section).obj
            val resolved = resolve(slug)
            obj(field) = ujson.Str("")
            obj(setField) = ujson.Bool(resolved.value.nonEmpty)
            obj(sourceField) = ujson.Str(resolved.source.label)
        }
        applyMeta("llm", "apiKey", "apiKeySet", "apiKeySource", APIKeySlugs.LLM)
        applyMeta("vlm", "apiKey", "apiKeySet", "apiKeySource", APIKeySlugs.VLM)
        applyMeta("web", "braveAPIKey", "braveAPIKeySet", "braveAPIKeySource", APIKeySlugs.Brave)
        applyMeta("web", "tavilyAPIKey", "tavilyAPIKeySet", "tavilyAPIKeySource", APIKeySlugs.Tavily)
        applyMeta("web", "youAPIKey", "youAPIKeySet", "youAPIKeySource", APIKeySlugs.You)
        applyMeta("web", "serpAPIKey", "serpAPIKeySet", "serpAPIKeySource", APIKeySlugs.SerpApi)
        json("keychainAvailable") = ujson.Bool(keychainAvailable)
        json("keychainWarning") = keychainWarning.map(ujson.Str(_)).getOrElse(ujson.Null)
        json
    }

    /**
     *  Resolves a key for an eval endpoint using env → keychain → configured fallback.
     *
     *  @param baseURL     Provider base URL used to infer a hosted-provider slug.
     *  @param configured  Configured key value after env/placeholder interpolation.
     *  @return            Effective key value, if any.
     */
    def resolveEvalKey(baseURL: String, configured: Option[String]): Option[String] =
    {
        val configuredValue = configured.map(_.trim).filter(_.nonEmpty)
        APIKeySlugs.fromHost(baseURL) match
        {
            case Some(slug) =>
                val resolved = resolve(slug).value
                if (resolved.nonEmpty) Some(resolved) else configuredValue
            case None => configuredValue
        }
    }

    /** Validates that a slug is recognized. */
    private def validateSlug(slug: String): Unit =
    {
        if (!APIKeySlugs.isValid(slug))
            throw IllegalArgumentException(s"Unknown API key slug: $slug")
    }

    /**
     *  Looks up the first non-empty environment alias for a slug.
     *
     *  @param slug  Provider slug.
     *  @return      Trimmed environment value, or `None`.
     */
    private def envValue(slug: String): Option[String] =
        APIKeySlugs.envNames(slug).iterator
            .flatMap(env)
            .map(_.trim)
            .find(_.nonEmpty)

    /**
     *  Reads a key from the keychain when the capability probe passed.
     *
     *  @param slug  Provider slug.
     *  @return      Stored key, or `None`.
     */
    private def keychainValue(slug: String): Option[String] =
        if (keychain.available) keychain.get(slug) else None

    /**
     *  Reads a key from the persisted settings fallback fields.
     *
     *  @param slug  Provider slug.
     *  @return      Trimmed key value, or `None`.
     */
    private def configValue(slug: String): Option[String] =
        Option(configField(settingsStore.load(), slug)).map(_.trim).filter(_.nonEmpty)

    /**
     *  Writes or clears one settings fallback field and persists settings.
     *
     *  @param slug   Provider slug.
     *  @param value  Replacement value.
     */
    private def setConfigValue(slug: String, value: String): Unit =
    {
        val updated = setConfigField(settingsStore.load(), slug, value.trim)
        settingsStore.save(updated)
    }

    /**
     *  Reads the settings fallback field for a slug.
     *
     *  @param settings  Application settings.
     *  @param slug      Provider slug.
     *  @return          Field value, or empty for unsupported slugs.
     */
    private def configField(settings: AppSettings, slug: String): String = slug match
    {
        case APIKeySlugs.LLM     => settings.llm.apiKey
        case APIKeySlugs.VLM     => settings.vlm.apiKey
        case APIKeySlugs.Brave   => settings.web.braveAPIKey
        case APIKeySlugs.Tavily  => settings.web.tavilyAPIKey
        case APIKeySlugs.You     => settings.web.youAPIKey
        case APIKeySlugs.SerpApi => settings.web.serpAPIKey
        case _                   => ""
    }

    /**
     *  Returns settings with one fallback key field replaced.
     *
     *  @param settings  Application settings.
     *  @param slug      Provider slug.
     *  @param value     Replacement value.
     *  @return          Updated settings.
     */
    private def setConfigField(settings: AppSettings, slug: String, value: String): AppSettings = slug match
    {
        case APIKeySlugs.LLM     => settings.copy(llm = settings.llm.copy(apiKey = value))
        case APIKeySlugs.VLM     => settings.copy(vlm = settings.vlm.copy(apiKey = value))
        case APIKeySlugs.Brave   => settings.copy(web = settings.web.copy(braveAPIKey = value))
        case APIKeySlugs.Tavily  => settings.copy(web = settings.web.copy(tavilyAPIKey = value))
        case APIKeySlugs.You     => settings.copy(web = settings.web.copy(youAPIKey = value))
        case APIKeySlugs.SerpApi => settings.copy(web = settings.web.copy(serpAPIKey = value))
        case _                   => settings
    }
}

object APIKeyService
{
    /**
     *  Builds the default service with javakeyring and settings fallback.
     *
     *  @param settingsStore   Settings store for config fallback/migration.
     *  @param probeTimeoutMs  Keychain capability probe timeout.
     *  @return                Configured key service.
     */
    def create(
        settingsStore: SettingsStore,
        probeTimeoutMs: Long = 2000L
    ): APIKeyService =
        new APIKeyService(settingsStore, new KeychainAPIKeyStore("Agentica", probeTimeoutMs))
}
