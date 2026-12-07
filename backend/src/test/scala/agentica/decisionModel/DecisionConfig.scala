package agentica.decisionModel

import agentica.platform.AppDirs
import agentica.testutil.LocalConf
import java.nio.file.{Files, Path}

/**
 *  One configured decision provider, mirroring the `providers` entries of
 *  `eval-config.json`: a `label` for output naming, an engine selector, and the
 *  model/endpoint/key triple.
 *
 *  @param label                Unique label used in output file names.
 *  @param engine               `local` (embedded ONNX folder) or `hosted` (Valar API).
 *  @param model                Local model folder under `AppDirs.modelsDir`, or hosted model id.
 *  @param baseURL              Hosted base URL; ignored for local engines.
 *  @param apiKey               Hosted bearer token, typically `${VALAR_API_KEY}`.
 *  @param completionWindow     Hosted completion window: `asap`, `priority` or `standard`.
 *  @param requestTimeoutSeconds Hosted per-request timeout.
 *  @param skip                 When true the provider stays configured but is not run.
 *  @param limit                Optional cap on cases per corpus/variant, for cost control.
 */
case class DecisionProvider(
    label:                 String,
    engine:                String,
    model:                 String,
    baseURL:               Option[String] = None,
    apiKey:                Option[String] = None,
    completionWindow:      Option[String] = None,
    requestTimeoutSeconds: Option[Int]    = None,
    skip:                  Boolean        = false,
    limit:                 Option[Int]    = None
)
{

    /**
     *  Opens the decider this provider describes.
     *  @return A ready [[Decider]]; callers own closing it.
     *  @throws IllegalArgumentException on an unknown engine or a hosted provider without a key.
     */
    def open(): Decider = engine match
    {
        case "local" =>
            InternalDecisionModel.load(AppDirs.modelsDir.resolve(model))
        case "hosted" =>
            new HostedDecisionModel(
                baseURL               = baseURL.getOrElse(HostedDecisionModel.DefaultBaseURL),
                modelName             = model,
                apiKey                = apiKey.getOrElse(throw new IllegalArgumentException(
                    s"provider '$label': hosted engine requires apiKey (set " + HostedDecisionModel.ApiKeyEnv + ")")),
                requestTimeoutSeconds = requestTimeoutSeconds.getOrElse(60),
                completionWindow      = completionWindow.getOrElse("standard")
            )
        case other =>
            throw new IllegalArgumentException(s"provider '$label': unknown engine '$other' — use local or hosted")
    }
}

/**
 *  Frozen-sample settings for the judge backtest.
 *
 *  @param path             Sample JSON location; defaults to `decision-judge/sample.json` under the data dir.
 *  @param rebuild          Rebuild the sample from eval artifacts instead of reusing the existing file.
 *  @param runs             Number of most-recent eval runs to harvest when building.
 *  @param target           Number of cases to sample when building.
 *  @param judgeModelPrefix Judge model prefix a sweep's manifest must match (e.g. `qwen`).
 */
case class DecisionSampleConfig(
    path:             Option[Path] = None,
    rebuild:          Boolean      = false,
    runs:             Int          = 25,
    target:           Int          = 100,
    judgeModelPrefix: String       = "qwen"
)

/**
 *  Decision-model benchmark configuration, loaded from `decision-config.json` under
 *  `src/test/resources/decisionModel/` (see the committed example beside it). Shares
 *  the shape of `eval-config.json`: `providers` plus a document-like input list
 *  (`corpora`), with `${VAR}` interpolation supported in string values.
 *
 *  @param providers Configured decision providers in file order.
 *  @param corpora   Corpus paths (classpath resource or filesystem) for the bake-off.
 *  @param variants  Optional subset of judge-backtest variant names; all when absent.
 *  @param sample    Frozen-sample settings for the judge backtest.
 */
case class DecisionConfig(
    providers: List[DecisionProvider],
    corpora:   List[String],
    variants:  Option[List[String]],
    sample:    DecisionSampleConfig
)

/**
 *  Loader for [[DecisionConfig]], mirroring `EvalConfig`: one fixed path, read fresh
 *  from disk every run. A missing file is an error — there is deliberately no
 *  example or classpath fallback, since sample settings would make a run look
 *  configured when it is not.
 */
object DecisionConfig
{

    /** Configuration path, relative to the `backend/` working directory. */
    val ConfigFile: Path = Path.of("src", "test", "resources", "decisionModel", "decision-config.json")

    /**
     *  Loads the configuration file.
     *  @return Parsed configuration.
     *  @throws IllegalArgumentException when the file is missing or a provider is malformed.
     */
    def load(): DecisionConfig =
    {
        require(Files.exists(ConfigFile), s"decision config not found at $ConfigFile — create it (see decisionModel/decision-config.json.example)")
        parse(ujson.read(Files.readString(ConfigFile)))
    }

    /**
     *  Parses a configuration document.
     *  @param json Parsed JSON root.
     *  @return Parsed configuration.
     */
    private def parse(json: ujson.Value): DecisionConfig =
    {
        def optStr(v: ujson.Value, key: String): Option[String] =
            v.obj.get(key).filter(_ != ujson.Null).map(x => interp(x.str))
        def optInt(v: ujson.Value, key: String): Option[Int] =
            v.obj.get(key).filter(_ != ujson.Null).map(_.num.toInt)
        def optBool(v: ujson.Value, key: String): Boolean =
            v.obj.get(key).filter(_ != ujson.Null).exists(_.bool)

        val providers = json.obj.get("providers").filter(_ != ujson.Null).map(_.arr.toList).getOrElse(Nil).map { p =>
            val label  = optStr(p, "label").getOrElse(throw new IllegalArgumentException("provider entry missing label"))
            val engine = optStr(p, "engine").getOrElse("local")
            val model  = optStr(p, "model").getOrElse(throw new IllegalArgumentException(s"provider '$label' missing model"))
            DecisionProvider(
                label                 = label,
                engine                = engine,
                model                 = model,
                baseURL               = optStr(p, "baseURL"),
                apiKey                = optStr(p, "apiKey"),
                completionWindow      = optStr(p, "completionWindow"),
                requestTimeoutSeconds = optInt(p, "requestTimeoutSeconds"),
                skip                  = optBool(p, "skip"),
                limit                 = optInt(p, "limit")
            )
        }
        require(providers.nonEmpty, "decision config must define at least one provider")
        require(providers.map(_.label).distinct.size == providers.size, "provider labels must be distinct")

        val corpora  = json.obj.get("corpora").filter(_ != ujson.Null).map(_.arr.map(x => interp(x.str)).toList).getOrElse(Nil)
        val variants = json.obj.get("variants").filter(_ != ujson.Null).map(_.arr.map(_.str).toList)
        val sample   = json.obj.get("sample").filter(_ != ujson.Null) match
        {
            case None => DecisionSampleConfig()
            case Some(s) =>
                DecisionSampleConfig(
                    path             = optStr(s, "path").map(Path.of(_)),
                    rebuild          = optBool(s, "rebuild"),
                    runs             = optInt(s, "runs").getOrElse(25),
                    target           = optInt(s, "target").getOrElse(100),
                    judgeModelPrefix = optStr(s, "judgeModelPrefix").getOrElse("qwen")
                )
        }
        DecisionConfig(providers, corpora, variants, sample)
    }

    /**
     *  Expands `${VAR}` placeholders from the environment or local.conf, mirroring
     *  the eval-config interpolation.
     *  @param s Input string.
     *  @return String with known placeholders replaced; unknown placeholders are left intact.
     */
    private def interp(s: String): String =
        "\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}".r.replaceAllIn(s,
            m => java.util.regex.Matcher.quoteReplacement(LocalConf.get(m.group(1)).getOrElse(m.matched)))
}
