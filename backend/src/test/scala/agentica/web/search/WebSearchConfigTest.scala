package agentica.web.search

import org.scalatest.funsuite.AnyFunSuite

/** Unit tests for web-search configuration resolution. */
class WebSearchConfigTest extends AnyFunSuite
{

    test("environment values take precedence over settings fallbacks") {
        val config = WebSearchConfig.fromSettings(
            selectedEngine = "auto",
            braveAPIKey = "settings-brave",
            tavilyAPIKey = "",
            youAPIKey = "",
            serpAPIKey = "",
            env = {
                case "BRAVE_API_KEY"  => Some("env-brave")
                case "TAVILY_API_KEY" => Some("env-tavily")
                case "SERPAPI_KEY"    => Some("env-serpapi")
                case _                => None
            }
        )
        assert(config.braveAPIKey == "env-brave")
        assert(config.tavilyAPIKey == "env-tavily")
        assert(config.serpAPIKey == "env-serpapi")
        val settingsOnly = WebSearchConfig.fromSettings(
            selectedEngine = "auto",
            braveAPIKey = "settings-brave",
            tavilyAPIKey = "",
            youAPIKey = "",
            serpAPIKey = "",
            env = _ => None
        )
        assert(settingsOnly.braveAPIKey == "settings-brave")
    }

    test("You.com accepts YDC_API_KEY and YOU_API_KEY aliases in priority order") {
        val ydc = WebSearchConfig.fromSettings("auto", "", "", "", env = {
            case "YDC_API_KEY" => Some("ydc")
            case "YOU_API_KEY" => Some("you")
            case _             => None
        })
        assert(ydc.youAPIKey == "ydc")

        val you = WebSearchConfig.fromSettings("auto", "", "", "", env = {
            case "YOU_API_KEY" => Some("you")
            case _             => None
        })
        assert(you.youAPIKey == "you")
    }

    test("SerpApi accepts SERPAPI_KEY and SERPAPI_API_KEY aliases in priority order") {
        val primary = WebSearchConfig.fromSettings("auto", "", "", "", env = {
            case "SERPAPI_KEY"     => Some("primary")
            case "SERPAPI_API_KEY" => Some("alias")
            case _                 => None
        })
        assert(primary.serpAPIKey == "primary")
        assert(primary.keyFor("serpapi").contains("primary"))

        val alias = WebSearchConfig.fromSettings("auto", "", "", "", env = {
            case "SERPAPI_API_KEY" => Some("alias")
            case _                 => None
        })
        assert(alias.serpAPIKey == "alias")
    }

    test("blank keys are treated as unavailable") {
        val config = WebSearchConfig(braveAPIKey = "  ", serpAPIKey = "  ")
        assert(config.keyFor("brave").isEmpty)
        assert(config.keyFor("serpapi").isEmpty)
        assert(!config.hasKeyedEngine)
    }
}
