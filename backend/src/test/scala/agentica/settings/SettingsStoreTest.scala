package agentica.settings

import org.scalatest.funsuite.AnyFunSuite
import upickle.default.*

class SettingsStoreTest extends AnyFunSuite
{
    // ── APIMode serialisation ─────────────────────────────────────────────────

    test("APIMode.ChatCompletions serialises to \"chatcompletions\"") {
        assert(write[APIMode](APIMode.ChatCompletions) == "\"chatcompletions\"")
    }

    test("APIMode.Responses serialises to \"responses\"") {
        assert(write[APIMode](APIMode.Responses) == "\"responses\"")
    }

    test("APIMode round-trips ChatCompletions") {
        assert(read[APIMode]("\"chatcompletions\"") == APIMode.ChatCompletions)
    }

    test("APIMode round-trips Responses") {
        assert(read[APIMode]("\"responses\"") == APIMode.Responses)
    }

    test("APIMode unknown value falls back to ChatCompletions") {
        assert(read[APIMode]("\"unknown\"") == APIMode.ChatCompletions)
    }

    test("APIMode is case-insensitive on read") {
        assert(read[APIMode]("\"RESPONSES\"") == APIMode.Responses)
        assert(read[APIMode]("\"ChatCompletions\"") == APIMode.ChatCompletions)
    }

    // ── AppSettings JSON round-trip ───────────────────────────────────────────

    test("AppSettings default apiMode is ChatCompletions") {
        assert(AppSettings().llm.apiMode == APIMode.ChatCompletions)
    }

    test("AppSettings default VLM model is lfm3-vl-2b") {
        assert(AppSettings().vlm.model == "lfm3-vl-2b")
    }

    test("AppSettings serialises apiMode as lowercase string in settings file") {
        val path     = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store    = SettingsStore(path)
        val saved    = store.save(AppSettings(llm = LLMSettings(apiMode = APIMode.ChatCompletions)))
        val raw      = java.nio.file.Files.readString(path)
        val apiField = saved.llm.apiMode
        assert(raw.contains("chatcompletions"),
            s"Expected 'chatcompletions' in saved JSON but got: $raw (saved.llm.apiMode=$apiField)")
        path.toFile.delete()
    }

    test("AppSettings round-trips with apiMode = Responses") {
        val original = AppSettings(llm = LLMSettings(apiMode = APIMode.Responses))
        val json     = write(original)
        val parsed   = read[AppSettings](json)
        assert(parsed.llm.apiMode == APIMode.Responses)
    }

    test("AppSettings with missing apiMode field falls back to ChatCompletions") {
        val json   = """{"general":{"theme":"light"},"llm":{"serverURL":"http://localhost:1234","modelName":"test-model"}}"""
        val parsed = read[AppSettings](json)
        assert(parsed.llm.apiMode == APIMode.ChatCompletions)
    }

    // ── SettingsStore normalize ───────────────────────────────────────────────

    test("SettingsStore normalize clamps unknown theme to light") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        val saved = store.save(AppSettings(general = GeneralSettings(theme = "neon")))
        assert(saved.general.theme == "light")
        path.toFile.delete()
    }

    test("SettingsStore persists and reloads apiMode = Responses") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        store.save(AppSettings(llm = LLMSettings(apiMode = APIMode.Responses)))
        val loaded = store.load()
        assert(loaded.llm.apiMode == APIMode.Responses)
        path.toFile.delete()
    }

    test("SettingsStore creates default file when missing") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        java.nio.file.Files.delete(path)
        val store  = SettingsStore(path)
        val loaded = store.load()
        assert(loaded == AppSettings())
        assert(java.nio.file.Files.exists(path))
        path.toFile.delete()
    }

    test("SettingsStore persists and reloads web-search provider and keys explicitly") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        store.save(AppSettings(web = WebSettings(
            searchProvider = "tavily",
            braveAPIKey = "brave-secret",
            tavilyAPIKey = "tavily-secret",
            youAPIKey = "you-secret",
            serpAPIKey = "serpapi-secret"
        )))
        val raw = java.nio.file.Files.readString(path)
        assert(raw.contains("webSearchProvider") || raw.contains("searchProvider"))
        assert(raw.contains("braveAPIKey"))
        assert(raw.contains("tavilyAPIKey"))
        assert(raw.contains("youAPIKey"))
        assert(raw.contains("serpAPIKey"))

        val loaded = store.load()
        assert(loaded.web.searchProvider == "tavily")
        assert(loaded.web.braveAPIKey == "brave-secret")
        assert(loaded.web.tavilyAPIKey == "tavily-secret")
        assert(loaded.web.youAPIKey == "you-secret")
        assert(loaded.web.serpAPIKey == "serpapi-secret")
        path.toFile.delete()
    }

    test("SettingsStore normalizes unknown web-search provider to auto and trims keys") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        val saved = store.save(AppSettings(web = WebSettings(
            searchProvider = "serper",
            braveAPIKey = "  brave-secret  ",
            serpAPIKey = "  serpapi-secret  "
        )))
        assert(saved.web.searchProvider == "auto")
        assert(saved.web.braveAPIKey == "brave-secret")
        assert(saved.web.serpAPIKey == "serpapi-secret")
        path.toFile.delete()
    }

    test("SettingsStore accepts serpapi as an explicit web-search provider") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        val saved = store.save(AppSettings(web = WebSettings(searchProvider = " SerpApi ")))
        assert(saved.web.searchProvider == "serpapi")
        path.toFile.delete()
    }

    test("SettingsStore persists and reloads web-fetch PDF text fallback") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        store.save(AppSettings(web = WebSettings(fetchPDFTextFallback = false)))
        val raw = java.nio.file.Files.readString(path)
        assert(raw.contains("fetchPDFTextFallback"))
        assert(!store.load().web.fetchPDFTextFallback)
        path.toFile.delete()
    }

    test("SettingsStore persists trusted web domains and popular-domain trust") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        store.save(AppSettings(web = WebSettings(
            trustedDomains = List(" Sec.Gov ", "arxiv.org", "sec.gov", ""),
            trustPopularDomains = false
        )))
        val loaded = store.load()
        assert(loaded.web.trustedDomains == List("sec.gov", "arxiv.org"))
        assert(!loaded.web.trustPopularDomains)
        path.toFile.delete()
    }

    test("SettingsStore defaults popular-domain trust on for files missing web fields") {
        val path = java.nio.file.Files.createTempFile("settings-test", ".json")
        java.nio.file.Files.writeString(path, """{"general":{"theme":"dark"},"llm":{"modelName":"legacy-model"}}""")
        val loaded = SettingsStore(path).load()
        assert(loaded.web.trustPopularDomains)
        assert(loaded.web.trustedDomains.isEmpty)
        path.toFile.delete()
    }

    test("SettingsStore defaults web-fetch PDF text fallback to true for files missing web fields") {
        val path = java.nio.file.Files.createTempFile("settings-test", ".json")
        java.nio.file.Files.writeString(path, """{"general":{"theme":"dark"},"llm":{"modelName":"legacy-model"}}""")
        val loaded = SettingsStore(path).load()
        assert(loaded.web.fetchPDFTextFallback)
        path.toFile.delete()
    }

    test("SettingsStore preserves existing nested settings when serpAPIKey is absent") {
        val path = java.nio.file.Files.createTempFile("settings-test", ".json")
        java.nio.file.Files.writeString(path, """{"general":{"theme":"dark"},"llm":{"modelName":"legacy-model"},"web":{"searchProvider":"brave","braveAPIKey":"legacy-brave"}}""")
        val loaded = SettingsStore(path).load()
        assert(loaded.general.theme == "dark")
        assert(loaded.llm.modelName == "legacy-model")
        assert(loaded.web.searchProvider == "brave")
        assert(loaded.web.braveAPIKey == "legacy-brave")
        assert(loaded.web.serpAPIKey.isEmpty)
        path.toFile.delete()
    }

    test("settings patch preserves hidden fields absent from the request body") {
        val current = AppSettings(
            general = GeneralSettings(
                theme = "dark",
                maxAgentLoopIterations = 40,
                contextBudgetTokens = 16000
            )
        )
        val merged = AppSettings.mergePatch(current, """{"general":{"theme":"light"}}""")
        assert(merged.general.theme == "light")
        assert(merged.general.maxAgentLoopIterations == 40)
        assert(merged.general.contextBudgetTokens == 16000)
    }

    test("settings patch updates hidden fields when they are present") {
        val merged = AppSettings.mergePatch(
            AppSettings(general = GeneralSettings(maxAgentLoopIterations = 40, contextBudgetTokens = 16000)),
            """{"general":{"maxAgentLoopIterations":7,"contextBudgetTokens":12000}}"""
        )
        assert(merged.general.maxAgentLoopIterations == 7)
        assert(merged.general.contextBudgetTokens == 12000)
    }

    test("settings patch recursively preserves sibling fields within sections") {
        val current = AppSettings(
            audio = AudioSettings(model = "tiny", whisperExecutable = "/opt/whisper"),
            web = WebSettings(searchProvider = "brave", braveAPIKey = "secret")
        )
        val merged = AppSettings.mergePatch(current, """{"audio":{"model":"base"},"web":{"tavilyAPIKey":"tavily-secret"}}""")
        assert(merged.audio.model == "base")
        assert(merged.audio.whisperExecutable == "/opt/whisper")
        assert(merged.web.searchProvider == "brave")
        assert(merged.web.braveAPIKey == "secret")
        assert(merged.web.tavilyAPIKey == "tavily-secret")
    }

    test("settings patch rejects a non-object body") {
        assertThrows[IllegalArgumentException] {
            AppSettings.mergePatch(AppSettings(), """["theme"]""")
        }
    }

    test("SettingsStore ignores the removed legacy iteration key in older files") {
        val path = java.nio.file.Files.createTempFile("settings-test", ".json")
        java.nio.file.Files.writeString(path, """{"general":{"theme":"dark","maxIterations":40},"llm":{"modelName":"legacy-model"}}""")
        val loaded = SettingsStore(path).load()
        assert(loaded.general.theme == "dark")
        assert(loaded.llm.modelName == "legacy-model")
        assert(loaded.general.maxAgentLoopIterations == 20)
        path.toFile.delete()
    }

    test("SettingsStore writes only the renamed iteration setting") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        store.save(AppSettings(general = GeneralSettings(maxAgentLoopIterations = 40)))
        val raw = java.nio.file.Files.readString(path)
        assert(raw.contains("\"maxAgentLoopIterations\""))
        assert(!raw.contains("\"maxIterations\""))
        path.toFile.delete()
    }

    test("saved settings patch preserves hidden values through normalization") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        store.save(AppSettings(general = GeneralSettings(maxAgentLoopIterations = 40, contextBudgetTokens = 16000)))
        val merged = AppSettings.mergePatch(store.load(), """{"general":{"theme":"neon"},"vlm":{"parallelism":99}}""")
        val saved = store.save(merged)
        assert(saved.general.theme == "light")
        assert(saved.vlm.parallelism == 32)
        assert(saved.general.maxAgentLoopIterations == 40)
        assert(saved.general.contextBudgetTokens == 16000)
        assert(store.load().general.maxAgentLoopIterations == 40)
        assert(store.load().general.contextBudgetTokens == 16000)
        path.toFile.delete()
    }

    test("SettingsStore persists and normalizes audio settings") {
        val path  = java.nio.file.Files.createTempFile("settings-test", ".json")
        val store = SettingsStore(path)
        val saved = store.save(AppSettings(audio = AudioSettings(
            provider = "SERVER",
            whisperExecutable = " /opt/whisper-cli ",
            whisperVariant = " CUDA124 ",
            ffmpegExecutable = " /opt/ffmpeg ",
            model = " large-v3-turbo ",
            modelPath = " /models/custom.bin ",
            useGPU = false,
            ytDlpExecutable = " /opt/yt-dlp "
        )))
        assert(saved.audio.provider == "server")
        assert(saved.audio.whisperExecutable == "/opt/whisper-cli")
        assert(saved.audio.whisperVariant == "cuda124")
        assert(saved.audio.ffmpegExecutable == "/opt/ffmpeg")
        assert(saved.audio.model == "large-v3-turbo")
        assert(saved.audio.modelPath == "/models/custom.bin")
        assert(!saved.audio.useGPU)
        assert(saved.audio.ytDlpExecutable == "/opt/yt-dlp")
        val loaded = store.load()
        assert(loaded.audio.whisperExecutable == "/opt/whisper-cli")
        assert(loaded.audio.whisperVariant == "cuda124")
        assert(loaded.audio.ytDlpExecutable == "/opt/yt-dlp")
        path.toFile.delete()
    }


    test("SettingsStore restricts settings file permissions to owner read/write when supported") {
        val path  = java.nio.file.Files.createTempFile("settings-perms-", ".json")
        val store = SettingsStore(path)
        store.save(AppSettings())
        if (java.nio.file.Files.getFileAttributeView(path, classOf[java.nio.file.attribute.PosixFileAttributeView]) != null)
        {
            val perms = java.nio.file.Files.getPosixFilePermissions(path)
            assert(perms.toString.contains("OWNER_READ"))
            assert(perms.toString.contains("OWNER_WRITE"))
            assert(!perms.toString.contains("GROUP_READ"))
            assert(!perms.toString.contains("OTHERS_READ"))
        }
        path.toFile.delete()
    }
}
