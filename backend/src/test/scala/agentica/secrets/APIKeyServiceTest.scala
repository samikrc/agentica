package agentica.secrets

import agentica.settings.{AppSettings, LLMSettings, SettingsStore, VLMSettings, WebSettings}
import agentica.testutil.FakeKeyring
import org.scalatest.funsuite.AnyFunSuite
import java.nio.file.Files

/** Unit tests for provider key resolution, keychain fallback, migration, and masking. */
class APIKeyServiceTest extends AnyFunSuite
{
    /**
     *  Builds a service with injected env/fake settings.
     *
     *  @param settingsStore  Temporary settings store.
     *  @param fake           Fake keychain backend.
     *  @param env            Environment lookup.
     *  @param timeoutMs      Keychain probe timeout.
     *  @return               Configured service.
     */
    private def serviceFor(
        settingsStore: SettingsStore,
        fake: FakeKeyring,
        env: String => Option[String] = _ => None,
        timeoutMs: Long = 200L
    ): APIKeyService =
    {
        new APIKeyService(settingsStore, new KeychainAPIKeyStore("Agentica", timeoutMs, fake.keyring()), env)
    }

    test("resolution order is environment, then keychain, then settings") {
        val path   = Files.createTempFile("api-key-order-", ".json")
        val store  = SettingsStore(path)
        val fake = new FakeKeyring()
        fake.values("Agentica:llm") = "keychain-llm"
        fake.values("Agentica:brave") = "keychain-brave"
        store.save(AppSettings(
            llm = LLMSettings(apiKey = "config-llm"),
            vlm = VLMSettings(apiKey = "config-vlm"),
            web = WebSettings(braveAPIKey = "config-brave", serpAPIKey = "config-serp")
        ))
        val service = serviceFor(store, fake, env = {
            case "LLM_API_KEY" => Some("env-llm")
            case _             => None
        })
        assert(service.resolve(APIKeySlugs.LLM) == ResolvedAPIKey("env-llm", APIKeySource.Env))
        assert(service.resolve(APIKeySlugs.Brave) == ResolvedAPIKey("keychain-brave", APIKeySource.Keychain))
        assert(service.resolve(APIKeySlugs.SerpApi) == ResolvedAPIKey("config-serp", APIKeySource.Config))
        assert(service.resolve(APIKeySlugs.VLM) == ResolvedAPIKey("config-vlm", APIKeySource.Config))
        Files.deleteIfExists(path)
    }

    test("You and SerpApi environment aliases are recognized") {
        val path    = Files.createTempFile("api-key-aliases-", ".json")
        val store   = SettingsStore(path)
        val fake = new FakeKeyring()
        val service = serviceFor(store, fake, env = {
            case "YDC_API_KEY"       => Some("ydc")
            case "SERPAPI_API_KEY"   => Some("serp-alias")
            case _                   => None
        })
        assert(service.resolve(APIKeySlugs.You) == ResolvedAPIKey("ydc", APIKeySource.Env))
        assert(service.resolve(APIKeySlugs.SerpApi) == ResolvedAPIKey("serp-alias", APIKeySource.Env))
        Files.deleteIfExists(path)
    }

    test("keychain write clears plaintext config fallback") {
        val path    = Files.createTempFile("api-key-write-", ".json")
        val store   = SettingsStore(path)
        val fake = new FakeKeyring()
        store.save(AppSettings(web = WebSettings(braveAPIKey = "old-config")))
        val service = serviceFor(store, fake)
        val source  = service.put(APIKeySlugs.Brave, " new-secret ")
        assert(source == APIKeySource.Keychain)
        assert(fake.values("Agentica:brave") == "new-secret")
        assert(store.load().web.braveAPIKey.isEmpty)
        assert(service.resolve(APIKeySlugs.Brave) == ResolvedAPIKey("new-secret", APIKeySource.Keychain))
        Files.deleteIfExists(path)
    }

    test("unavailable keychain falls back to settings writes with visible source") {
        val path    = Files.createTempFile("api-key-fallback-", ".json")
        val store   = SettingsStore(path)
        val fake = new FakeKeyring()
        fake.probeAction = () => throw RuntimeException("no Secret Service")
        val service = serviceFor(store, fake)
        assert(!service.keychainAvailable)
        assert(service.keychainWarning.exists(_.contains("OS keychain unavailable")))
        val source = service.put(APIKeySlugs.Brave, "fallback-secret")
        assert(source == APIKeySource.Config)
        assert(store.load().web.braveAPIKey == "fallback-secret")
        val masked = service.maskedSettings(store.load())
        assert(masked("web")("braveAPIKey").str.isEmpty)
        assert(masked("web")("braveAPIKeySet").bool)
        assert(masked("web")("braveAPIKeySource").str == "config")
        assert(masked("keychainAvailable").bool == false)
        assert(!masked.render().contains("fallback-secret"))
        Files.deleteIfExists(path)
    }

    test("probe timeout marks keychain unavailable for process lifetime") {
        val fake = new FakeKeyring()
        fake.probeAction = () => Thread.sleep(5000L)
        val keychain = new KeychainAPIKeyStore("Agentica", probeTimeoutMs = 25L, fake.keyring())
        assert(!keychain.available)
        assert(keychain.unavailableReason.exists(_.contains("timed out")))
        assert(keychain.get(APIKeySlugs.LLM).isEmpty)
        assertThrows[IllegalStateException](keychain.put(APIKeySlugs.LLM, "value"))
        assert(keychain.get(APIKeySlugs.LLM).isEmpty)
        assert(fake.probeCalls == 1)
        assert(fake.getCalls == 0)
    }

    test("migration moves plaintext keys into keychain and blanks settings") {
        val path    = Files.createTempFile("api-key-migrate-", ".json")
        val store   = SettingsStore(path)
        val fake = new FakeKeyring()
        val initial = AppSettings(
            llm = LLMSettings(apiKey = "llm-secret"),
            vlm = VLMSettings(apiKey = "vlm-secret"),
            web = WebSettings(braveAPIKey = "brave-secret", serpAPIKey = "serp-secret")
        )
        store.save(initial)
        val service = serviceFor(store, fake)
        val migrated = service.migrate(initial)
        assert(migrated.llm.apiKey.isEmpty)
        assert(migrated.vlm.apiKey.isEmpty)
        assert(migrated.web.braveAPIKey.isEmpty)
        assert(migrated.web.serpAPIKey.isEmpty)
        assert(fake.values("Agentica:llm") == "llm-secret")
        assert(fake.values("Agentica:vlm") == "vlm-secret")
        assert(fake.values("Agentica:brave") == "brave-secret")
        assert(fake.values("Agentica:serpapi") == "serp-secret")
        val raw = Files.readString(path)
        assert(!raw.contains("llm-secret") && !raw.contains("brave-secret"))
        Files.deleteIfExists(path)
    }

    test("migration leaves plaintext keys untouched when keychain is unavailable") {
        val path    = Files.createTempFile("api-key-migrate-fallback-", ".json")
        val store   = SettingsStore(path)
        val fake = new FakeKeyring()
        fake.probeAction = () => throw RuntimeException("unavailable")
        val initial = AppSettings(web = WebSettings(braveAPIKey = "keep-me"))
        store.save(initial)
        val service = serviceFor(store, fake)
        val result  = service.migrate(initial)
        assert(result.web.braveAPIKey == "keep-me")
        assert(store.load().web.braveAPIKey == "keep-me")
        Files.deleteIfExists(path)
    }

    test("delete clears both keychain and settings fallback") {
        val path    = Files.createTempFile("api-key-delete-", ".json")
        val store   = SettingsStore(path)
        val fake = new FakeKeyring()
        fake.values("Agentica:brave") = "keychain-value"
        store.save(AppSettings(web = WebSettings(braveAPIKey = "config-value")))
        val service = serviceFor(store, fake)
        service.delete(APIKeySlugs.Brave)
        assert(!fake.values.contains("Agentica:brave"))
        assert(store.load().web.braveAPIKey.isEmpty)
        assert(service.resolve(APIKeySlugs.Brave).source == APIKeySource.None)
        Files.deleteIfExists(path)
    }

    test("unknown slug is rejected") {
        val path    = Files.createTempFile("api-key-unknown-", ".json")
        val store   = SettingsStore(path)
        val service = serviceFor(store, new FakeKeyring())
        assertThrows[IllegalArgumentException](service.put("not-a-slug", "value"))
        assertThrows[IllegalArgumentException](service.delete("not-a-slug"))
        Files.deleteIfExists(path)
    }
}
