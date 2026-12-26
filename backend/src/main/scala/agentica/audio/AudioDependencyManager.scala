package agentica.audio

import agentica.observability.TraceLogger
import agentica.platform.{Platform, PlatformOS}
import java.nio.file.{Files, Path, Paths}
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 *  Detects audio tooling, GPUs, and models, and builds setup plans.
 *  @param dataDir       Agentica runtime data directory.
 *  @param platform      Host platform details.
 *  @param pathEnv       PATH value used for executable lookup.
 *  @param env           Environment map used for platform-specific common paths.
 *  @param commonDirs    Additional directories searched after PATH.
 */
class AudioDependencyManager(
    val dataDir: Path = agentica.platform.AppDirs.dataDir,
    val platform: Platform = Platform.current,
    val pathEnv: String = sys.env.getOrElse("PATH", ""),
    val env: Map[String, String] = sys.env,
    val commonDirs: List[Path] = Nil
)
{
    private val toolsDir = dataDir.resolve("tools")
    private val modelsDir = dataDir.resolve("models")

    /**
     *  Detects all audio components and the selected GPU variant.
     *  @param settings  Audio runtime settings.
     *  @return          Dependency status for UI, tools, and setup planning.
     */
    def detect(settings: AudioRuntimeSettings): AudioDependencyStatus =
    {
        val gpu = detectGPU()
        val variant = selectVariant(settings, gpu)
        val whisper = detectExecutable(
            component = "whisper-cli",
            label = "Whisper CLI",
            explicitPath = settings.whisperExecutable,
            versionArgs = List("--version"),
            downloadAvailable = AudioArtifacts.whisperCLI(platform, variant).isDefined,
            manualHint = manualHint("whisper-cli")
        )
        val ffmpeg = detectExecutable(
            component = "ffmpeg",
            label = "FFmpeg",
            explicitPath = settings.ffmpegExecutable,
            versionArgs = List("-version"),
            downloadAvailable = AudioArtifacts.ffmpeg(platform).isDefined,
            manualHint = manualHint("ffmpeg")
        )
        val ytDlp = detectExecutable(
            component = "yt-dlp",
            label = "yt-dlp",
            explicitPath = settings.ytDlpExecutable,
            versionArgs = List("--version"),
            downloadAvailable = AudioArtifacts.ytDlp(platform).isDefined,
            manualHint = Some("Install yt-dlp from https://github.com/yt-dlp/yt-dlp/releases or set audioYtDlpExecutable.")
        )
        val model = detectModel(settings)
        val components = List(whisper, ffmpeg, model, ytDlp)
        val ready = List(whisper, ffmpeg, model).forall(_.available)
        AudioDependencyStatus(
            components = components,
            gpu = gpu,
            modelPath = model.path,
            variant = variant,
            ready = ready
        )
    }

    /**
     *  Builds a setup plan containing only the missing requested components.
     *  @param tool      Tool requesting setup.
     *  @param settings  Audio runtime settings.
     *  @param status    Current dependency status.
     *  @param needs     Components required by the tool call.
     *  @return          Download items and manual steps needed to proceed.
     */
    def buildPlan(
        tool: String,
        settings: AudioRuntimeSettings,
        status: AudioDependencyStatus,
        needs: Set[String]
    ): AudioSetupPlan =
    {
        val missing = status.components.filter(c => needs.contains(c.id) && !c.available)
        val items = missing.flatMap { component =>
            component.id match
            {
                case "whisper-cli" =>
                    if (Option(settings.whisperExecutable).map(_.trim).exists(_.nonEmpty))
                        None
                    else
                        AudioArtifacts.whisperCLI(platform, status.variant)
                case "ffmpeg" =>
                    if (Option(settings.ffmpegExecutable).map(_.trim).exists(_.nonEmpty))
                        None
                    else
                        AudioArtifacts.ffmpeg(platform)
                case "model"       => if (settings.modelPath.trim.isEmpty) AudioArtifacts.model(resolveModelId(settings)) else None
                case "yt-dlp" =>
                    if (Option(settings.ytDlpExecutable).map(_.trim).exists(_.nonEmpty))
                        None
                    else
                        AudioArtifacts.ytDlp(platform)
                case _             => None
            }
        }
        val manual = missing.flatMap { component =>
            if (items.exists(_.component == component.id)) Nil
            else manualStepsFor(component.id, settings)
        }
        AudioSetupPlan(
            tool = tool,
            detected = status.components,
            items = items,
            manualSteps = manual,
            totalBytes = items.map(_.sizeBytes).sum,
            destination = dataDir.toAbsolutePath.normalize().toString,
            gpu = status.gpu,
            variant = status.variant
        )
    }

    /**
     *  Resolves ready tool paths for transcription.
     *  @param settings  Audio runtime settings.
     *  @param status    Current dependency status.
     *  @return          Resolved paths or a structured setup error.
     */
    def resolveTools(
        settings: AudioRuntimeSettings,
        status: AudioDependencyStatus
    ): Either[AudioFailure, ResolvedAudioTools] =
    {
        val whisper = status.components.find(_.id == "whisper-cli").flatMap(_.path)
        val ffmpeg = status.components.find(_.id == "ffmpeg").flatMap(_.path)
        val model = status.components.find(_.id == "model").flatMap(_.path)
        val ytDlp = status.components.find(_.id == "yt-dlp").flatMap(_.path)
        (whisper, ffmpeg, model) match
        {
            case (Some(w), Some(f), Some(m)) =>
                Right(ResolvedAudioTools(Paths.get(w), Paths.get(f), Paths.get(m), ytDlp.map(Paths.get(_)), status.variant))
            case _ =>
                Left(AudioFailure(
                    code = "setup_required",
                    message = "Audio transcription dependencies are not ready",
                    hints = status.components.filterNot(_.available).flatMap(_.manualHint)
                ))
        }
    }

    /**
     *  Returns the paths searched for platform-specific tools.
     *  @return Ordered common search directories.
     */
    def searchDirectories: List[Path] =
    {
        val home = env.get("USERPROFILE").orElse(env.get("HOME")).map(Paths.get(_))
        val platformDirs: List[Path] =
            if (platform.os == PlatformOS.MacOS)
                List(
                    Paths.get("/opt/homebrew/bin"),
                    Paths.get("/usr/local/bin"),
                    Paths.get("/opt/local/bin"),
                    Paths.get("/usr/bin")
                ) ++ home.toList.map(_.resolve(".local/bin"))
            else if (platform.os == PlatformOS.Windows)
                List(
                    env.get("LOCALAPPDATA").map(v => Paths.get(v, "Microsoft", "WinGet", "Links")),
                    env.get("USERPROFILE").map(v => Paths.get(v, "scoop", "shims")),
                    env.get("ProgramData").map(v => Paths.get(v, "chocolatey", "bin")),
                    env.get("ProgramFiles").map(v => Paths.get(v, "ffmpeg", "bin")),
                    env.get("SystemRoot").map(v => Paths.get(v, "System32")),
                    Some(Paths.get("C:\\ffmpeg\\bin"))
                ).flatten
            else
                List(
                    Paths.get("/usr/local/bin"),
                    Paths.get("/usr/bin")
                ) ++ home.toList.map(_.resolve(".local/bin"))
        (platformDirs ++ commonDirs).map(_.toAbsolutePath.normalize()).distinct
    }

    /**
     *  Detects the NVIDIA GPU and driver details through `nvidia-smi`.
     *  @return Detected GPU info when `nvidia-smi` is available.
     */
    def detectGPU(): Option[AudioGpuInfo] =
    {
        val smi = findExecutable("nvidia-smi", "") match
        {
            case Some(path) => path
            case None       => return None
        }
        val query = Try(AudioProcessRunner.run(
            Seq(smi.toString, "--query-gpu=name,driver_version,compute_cap", "--format=csv,noheader,nounits"),
            timeoutSeconds = 5L
        )).toOption
        val queryLine = query.toList.flatMap(_.stdout.linesIterator.map(_.trim)).find(_.nonEmpty)
        val defaultRun = Try(AudioProcessRunner.run(Seq(smi.toString), timeoutSeconds = 5L)).toOption
        val cudaVersion = defaultRun.flatMap(run => parseCudaVersion(run.stdout + "\n" + run.stderr))
        queryLine.flatMap { line =>
            val parts = line.split(",", -1).map(_.trim)
            if (parts.length >= 3 && parts(0).nonEmpty)
                Some(AudioGpuInfo(parts(0), parts(1), parts(2), cudaVersion))
            else None
        }
    }

    /**
     *  Selects the Windows whisper.cpp variant from the configured value and GPU.
     *  @param settings  Audio runtime settings.
     *  @param gpu       Detected GPU info.
     *  @return          Selected variant identifier.
     */
    def selectVariant(settings: AudioRuntimeSettings, gpu: Option[AudioGpuInfo]): String =
    {
        val requested = Option(settings.whisperVariant).map(_.trim.toLowerCase(Locale.ROOT)).getOrElse("auto")
        if (platform.os != PlatformOS.Windows) "auto"
        else if (requested == "cpu" || requested == "cuda118" || requested == "cuda124") requested
        else if (platform.architecture != "x64") "cpu"
        else gpu match
        {
            case None => "cpu"
            case Some(info) =>
                val major = info.computeCapability.split("\\.", -1).headOption.flatMap(_.toIntOption).getOrElse(0)
                if (major < 5 || major >= 10) "cpu"
                else
                {
                    val cuda = info.cudaVersion.flatMap(parseVersion)
                    val driver = parseVersion(info.driverVersion)
                    if (cuda.exists(v => atLeast(v, 12, 4)) || (cuda.isEmpty && driver.exists(v => atLeast(v, 551, 61)))) "cuda124"
                    else if (cuda.exists(v => atLeast(v, 11, 8)) || driver.exists(v => atLeast(v, 522, 6))) "cuda118"
                    else "cpu"
                }
        }
    }

    /**
     *  Detects one executable component.
     *  @param component         Component identifier.
     *  @param label             Human-readable label.
     *  @param explicitPath      Configured override path.
     *  @param versionArgs       Arguments used to query the version.
     *  @param downloadAvailable Whether a managed artifact exists.
     *  @param manualHint        Manual setup hint.
     *  @return                  Component status.
     */
    private def detectExecutable(
        component:         String,
        label:             String,
        explicitPath:      String,
        versionArgs:       List[String],
        downloadAvailable: Boolean,
        manualHint:        Option[String]
    ): AudioComponentStatus =
    {
        val explicit = Option(explicitPath).map(_.trim).getOrElse("")
        val resolved = findExecutable(component, explicit)
        resolved match
        {
            case Some(path) =>
                val version = readVersion(path, versionArgs)
                AudioComponentStatus(
                    id = component,
                    label = label,
                    available = true,
                    path = Some(path.toString),
                    version = version,
                    managed = path.toAbsolutePath.normalize().startsWith(toolsDir.toAbsolutePath.normalize()),
                    downloadAvailable = downloadAvailable,
                    manualHint = manualHint
                )
            case None =>
                AudioComponentStatus(
                    id = component,
                    label = label,
                    available = false,
                    detail = if (explicit.nonEmpty) Some(s"Configured path not found or not executable: $explicit") else None,
                    downloadAvailable = downloadAvailable,
                    manualHint = manualHint
                )
        }
    }

    /**
     *  Detects the Whisper model file.
     *  @param settings  Audio runtime settings.
     *  @return          Model component status.
     */
    private def detectModel(settings: AudioRuntimeSettings): AudioComponentStatus =
    {
        val explicit = Option(settings.modelPath).map(_.trim).getOrElse("")
        val modelId = resolveModelId(settings)
        val known = AudioArtifacts.findModel(modelId)
        val fileName = known.map(_.fileName).getOrElse(s"ggml-$modelId.bin")
        val candidate =
            if (explicit.nonEmpty) Try(Paths.get(explicit).toAbsolutePath.normalize()).toOption
            else Some(modelsDir.resolve(fileName).toAbsolutePath.normalize())
        candidate match
        {
            case Some(path) if Files.isRegularFile(path) =>
                AudioComponentStatus(
                    id = "model",
                    label = "Whisper model",
                    available = true,
                    path = Some(path.toString),
                    version = Some(modelId),
                    managed = path.startsWith(modelsDir.toAbsolutePath.normalize()),
                    downloadAvailable = explicit.isEmpty && AudioArtifacts.model(modelId).isDefined
                )
            case Some(path) =>
                AudioComponentStatus(
                    id = "model",
                    label = "Whisper model",
                    available = false,
                    path = Some(path.toString),
                    detail = if (explicit.nonEmpty) Some(s"Configured model not found: $explicit") else None,
                    downloadAvailable = explicit.isEmpty && AudioArtifacts.model(modelId).isDefined
                )
            case None =>
                AudioComponentStatus("model", "Whisper model", available = false)
        }
    }

    /**
     *  Resolves one executable by explicit path, managed directory, PATH, or common directories.
     *  @param component    Component identifier.
     *  @param explicitPath Configured override path.
     *  @return             Resolved executable path.
     */
    private def findExecutable(component: String, explicitPath: String): Option[Path] =
    {
        if (explicitPath.nonEmpty)
        {
            val path = Try(Paths.get(explicitPath).toAbsolutePath.normalize()).toOption
            return path.filter(isExecutable)
        }
        val exeNames = executableNames(component)
        managedSearch(component, exeNames)
            .orElse(pathSearch(exeNames))
            .orElse(commonSearch(exeNames))
    }

    /**
     *  Searches Agentica's managed tools directory.
     *  @param component  Component identifier.
     *  @param exeNames   Accepted executable names.
     *  @return           Newest matching managed executable.
     */
    private def managedSearch(component: String, exeNames: List[String]): Option[Path] =
    {
        val componentDir = toolsDir.resolve(component)
        if (!Files.isDirectory(componentDir)) None
        else
        {
            try
            {
                val stream = Files.walk(componentDir, 5)
                try
                {
                    stream.iterator().asScala
                        .filter(p => Files.isRegularFile(p) && isExecutable(p) && exeNames.contains(p.getFileName.toString))
                        .toList
                        .sortBy(p => Try(Files.getLastModifiedTime(p).toMillis).getOrElse(0L))
                        .lastOption
                }
                finally stream.close()
            }
            catch
            {
                case _: Exception => None
            }
        }
    }

    /**
     *  Searches PATH directories.
     *  @param exeNames Accepted executable names.
     *  @return         First executable found.
     */
    private def pathSearch(exeNames: List[String]): Option[Path] =
    {
        val dirs = pathEnv.split(java.io.File.pathSeparator).iterator.map(_.trim).filter(_.nonEmpty)
        dirs.flatMap(dir => exeNames.iterator.map(name => Paths.get(dir, name))).map(_.toAbsolutePath.normalize())
            .find(isExecutable)
    }

    /**
     *  Searches platform-specific common directories.
     *  @param exeNames Accepted executable names.
     *  @return         First executable found.
     */
    private def commonSearch(exeNames: List[String]): Option[Path] =
        searchDirectories.iterator.flatMap(dir => exeNames.iterator.map(name => dir.resolve(name)))
            .find(isExecutable)

    /**
     *  Returns accepted executable names for a component.
     *  @param component  Component identifier.
     *  @return           Candidate file names.
     */
    private def executableNames(component: String): List[String] =
    {
        val base = component match
        {
            case "whisper-cli" => "whisper-cli"
            case "ffmpeg"      => "ffmpeg"
            case "yt-dlp"      => "yt-dlp"
            case other         => other
        }
        if (platform.os == PlatformOS.Windows) List(s"$base.exe", base) else List(base)
    }

    /**
     *  Checks whether a path is a usable executable.
     *  @param path  Candidate path.
     *  @return      Whether the path is usable.
     */
    private def isExecutable(path: Path): Boolean =
        Files.isRegularFile(path) && (platform.os == PlatformOS.Windows || Files.isExecutable(path))

    /**
     *  Reads an executable's version output.
     *  @param path        Executable path.
     *  @param versionArgs Version arguments.
     *  @return            First non-empty output line.
     */
    private def readVersion(path: Path, versionArgs: List[String]): Option[String] =
        Try(AudioProcessRunner.run(Seq(path.toString) ++ versionArgs, timeoutSeconds = 5L)).toOption
            .flatMap(output => (output.stdout + "\n" + output.stderr).linesIterator.map(_.trim).find(_.nonEmpty))

    /**
     *  Returns a manual hint for one component.
     *  @param component  Component identifier.
     *  @return           Platform-appropriate hint.
     */
    private def manualHint(component: String): Option[String] =
        AudioArtifacts.manualSteps(platform).find(_.component == component).map { step =>
            if (step.command.nonEmpty) s"Run: ${step.command}" else step.detail
        }.orElse(Some(s"Install $component and set its path in Settings → Audio."))

    /**
     *  Returns manual steps for one missing component.
     *  @param component  Component identifier.
     *  @param settings   Audio runtime settings.
     *  @return           Manual steps, if available.
     */
    private def manualStepsFor(component: String, settings: AudioRuntimeSettings): List[AudioManualStep] =
    {
        val fromPlatform = AudioArtifacts.manualSteps(platform).filter(_.component == component)
        if (fromPlatform.nonEmpty) fromPlatform
        else component match
        {
            case "model" =>
                List(AudioManualStep(
                    component = "model",
                    title = "Provide a Whisper model",
                    command = "",
                    url = Some("https://huggingface.co/ggerganov/whisper.cpp/tree/main"),
                    detail = "Set audioModelPath to a local GGML model file or clear it to use a managed download."
                ))
            case _ =>
                val explicit = component match
                {
                    case "whisper-cli" => Option(settings.whisperExecutable).map(_.trim).getOrElse("")
                    case "ffmpeg"      => Option(settings.ffmpegExecutable).map(_.trim).getOrElse("")
                    case "yt-dlp"      => Option(settings.ytDlpExecutable).map(_.trim).getOrElse("")
                    case _             => ""
                }
                val url = component match
                {
                    case "ffmpeg" => Some("https://ffmpeg.org/download.html")
                    case "yt-dlp" => Some("https://github.com/yt-dlp/yt-dlp/releases")
                    case _        => Some("https://github.com/ggml-org/whisper.cpp")
                }
                val detail =
                    if (explicit.nonEmpty)
                        s"Configured path '$explicit' was not found or is not executable; fix it or clear the field to use managed downloads."
                    else s"Install $component and configure its path in Settings → Audio."
                List(AudioManualStep(
                    component = component,
                    title = s"Install $component manually",
                    command = "",
                    url = url,
                    detail = detail
                ))
        }
    }

    /**
     *  Parses a CUDA version from `nvidia-smi` output.
     *  @param text  Combined output.
     *  @return      Driver-supported CUDA version.
     */
    private def parseCudaVersion(text: String): Option[String] =
    {
        val pattern = "(?i)CUDA Version:\\s*([0-9]+(?:\\.[0-9]+)?)".r
        pattern.findFirstMatchIn(text).map(_.group(1))
    }

    /**
     *  Parses a numeric major/minor version.
     *  @param value  Version string.
     *  @return       Parsed tuple.
     */
    private def parseVersion(value: String): Option[(Int, Int)] =
    {
        val parts = value.trim.split("[^0-9]+", -1).filter(_.nonEmpty)
        if (parts.length >= 2) for a <- parts(0).toIntOption; b <- parts(1).toIntOption yield (a, b)
        else parts.headOption.flatMap(_.toIntOption).map((_, 0))
    }
    /**
     *  Reports whether a parsed version is at least a required major/minor pair.
     *  @param version  Parsed version.
     *  @param major    Required major version.
     *  @param minor    Required minor version.
     *  @return         Whether the version satisfies the requirement.
     */
    private def atLeast(version: (Int, Int), major: Int, minor: Int): Boolean =
        version._1 > major || (version._1 == major && version._2 >= minor)

    /**
     *  Resolves the configured model identifier, falling back to the default.
     *  @param settings  Audio runtime settings.
     *  @return          Normalized model identifier.
     */
    private def resolveModelId(settings: AudioRuntimeSettings): String =
    {
        val raw = Option(settings.model).map(_.trim).filter(_.nonEmpty).getOrElse(AudioArtifacts.DefaultModelId)
        AudioArtifacts.findModel(raw).map(_.id).getOrElse(raw)
    }

}
