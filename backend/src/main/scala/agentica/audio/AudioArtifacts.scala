package agentica.audio

import agentica.platform.{Platform, PlatformOS}
import java.nio.charset.StandardCharsets
import java.util.Locale
import upickle.default.*

/**
 *  One downloadable artifact entry in the audio artifacts manifest.
 *  @param platform     Target platform (`windows`, `macos`, or `linux`).
 *  @param arch         Target architecture (`x64`, `arm64`, or `any`).
 *  @param variant      Optional whisper.cpp Windows variant.
 *  @param id           Stable artifact identifier.
 *  @param component    Owning component identifier.
 *  @param label        Human-readable label.
 *  @param url          Pinned download URL.
 *  @param fileName     Downloaded archive or file name.
 *  @param sizeBytes    Expected file size in bytes.
 *  @param sha256       Expected SHA-256 hex digest.
 *  @param archive      Whether the downloaded file is a zip archive.
 *  @param destination  Destination directory relative to Agentica's data directory.
 *  @param version      Pinned version/build identifier.
 */
case class ManifestArtifact(
    platform:    String,
    arch:        String,
    variant:     Option[String] = None,
    id:          String,
    component:   String,
    label:       String,
    url:         String,
    fileName:    String,
    sizeBytes:   Long,
    sha256:      String,
    archive:     Boolean,
    destination: String,
    version:     String
) derives ReadWriter

/**
 *  One Whisper model entry in the audio artifacts manifest.
 *  @param id           Model identifier.
 *  @param label        Human-readable model label.
 *  @param fileName     Expected GGML model file name.
 *  @param url          Pinned model download URL.
 *  @param sizeBytes    Expected file size in bytes.
 *  @param sha256       Expected SHA-256 hex digest.
 *  @param multilingual Whether the model supports non-English languages.
 */
case class ManifestModel(
    id:           String,
    label:        String,
    fileName:     String,
    url:          String,
    sizeBytes:    Long,
    sha256:       String,
    multilingual: Boolean = true
) derives ReadWriter

/**
 *  Root audio artifacts manifest loaded from the classpath.
 *  @param artifacts Downloadable tool artifacts.
 *  @param models    Downloadable Whisper models.
 */
case class AudioArtifactManifest(
    artifacts: List[ManifestArtifact],
    models:    List[ManifestModel]
) derives ReadWriter

/** Pinned audio tool/model manifest loader and artifact selector. */
object AudioArtifacts
{
    private val ResourcePath = "/audio/artifacts.json"

    /** Default model identifier for audio transcription. */
    val DefaultModelId: String = "large-v3-turbo"

    private lazy val manifest: AudioArtifactManifest =
    {
        val stream = Option(getClass.getResourceAsStream(ResourcePath)).getOrElse {
            throw new IllegalStateException(s"Missing audio artifacts manifest: $ResourcePath")
        }
        try
        {
            val text = new String(stream.readAllBytes(), StandardCharsets.UTF_8)
            read[AudioArtifactManifest](text)
        }
        finally stream.close()
    }

    /** All pinned tool artifacts from the manifest. */
    val artifacts: List[ManifestArtifact] = manifest.artifacts

    /** All pinned Whisper models from the manifest. */
    val models: List[ManifestModel] = manifest.models

    private val modelsById: Map[String, ManifestModel] = models.map(model => model.id -> model).toMap

    /**
     *  Looks up a model specification by identifier.
     *  @param id  Model identifier.
     *  @return    Matching model specification, if known.
     */
    def findModel(id: String): Option[ManifestModel] =
        modelsById.get(Option(id).map(_.trim).getOrElse("").stripPrefix("ggml-").stripSuffix(".bin"))

    /**
     *  Returns the default model specification.
     *  @return Default model specification.
     */
    def defaultModel: ManifestModel = modelsById(DefaultModelId)

    /**
     *  Resolves the requested model or falls back to the default.
     *  @param id  Requested model identifier.
     *  @return    Known model specification.
     */
    def resolveModel(id: String): ManifestModel =
        findModel(id).getOrElse(defaultModel)

    /**
     *  Returns the managed Windows `whisper-cli` artifact for a variant.
     *  @param platform  Host platform.
     *  @param variant   Selected variant (`cpu`, `cuda118`, `cuda124`).
     *  @return          Download item when a managed Windows build exists.
     */
    def whisperCLI(platform: Platform, variant: String): Option[AudioDownloadItem] =
    {
        if (platform.os != PlatformOS.Windows) None
        else
        {
            val effective = if (variant == "auto") "cpu" else variant
            findArtifact("whisper-cli", platform, Some(effective))
        }
    }

    /**
     *  Returns the managed Windows FFmpeg artifact.
     *  @param platform  Host platform.
     *  @return          Download item for Windows x64, otherwise `None`.
     */
    def ffmpeg(platform: Platform): Option[AudioDownloadItem] =
        if (platform.os == PlatformOS.Windows && platform.architecture == "x64") findArtifact("ffmpeg", platform, None)
        else None

    /**
     *  Returns the pinned `yt-dlp` artifact for the host platform.
     *  @param platform  Host platform.
     *  @return          Download item when a standalone binary is available.
     */
    def ytDlp(platform: Platform): Option[AudioDownloadItem] =
        findArtifact("yt-dlp", platform, None)

    /**
     *  Returns a downloadable artifact for a known Whisper model.
     *  @param modelId  Model identifier.
     *  @return         Download item when the model is in the manifest.
     */
    def model(modelId: String): Option[AudioDownloadItem] =
        findModel(modelId).map { model =>
            AudioDownloadItem(
                id = s"model-${model.id}",
                component = "model",
                label = s"Whisper model ${model.id} (${model.label})",
                url = model.url,
                fileName = model.fileName,
                sizeBytes = model.sizeBytes,
                sha256 = model.sha256,
                archive = false,
                destination = "models",
                version = model.id
            )
        }

    /**
     *  Returns the manual setup steps for missing macOS components.
     *  @param platform  Host platform.
     *  @return          Manual steps for macOS, otherwise empty.
     */
    def manualSteps(platform: Platform): List[AudioManualStep] =
    {
        if (platform.os == PlatformOS.MacOS)
            List(
                AudioManualStep(
                    component = "whisper-cli",
                    title = "Install whisper.cpp with Homebrew",
                    command = "brew install whisper.cpp",
                    url = Some("https://formulae.brew.sh/formula/whisper.cpp"),
                    detail = "Installs whisper-cli with Metal support into Homebrew's bin directory."
                ),
                AudioManualStep(
                    component = "ffmpeg",
                    title = "Install FFmpeg with Homebrew",
                    command = "brew install ffmpeg",
                    url = Some("https://formulae.brew.sh/formula/ffmpeg"),
                    detail = "Installs FFmpeg with VideoToolbox support."
                )
            )
        else Nil
    }

    /**
     *  Finds one manifest artifact matching component, platform, architecture, and optional variant.
     *  @param component  Component identifier.
     *  @param platform   Host platform.
     *  @param variant    Optional required variant.
     *  @return           Matching download item.
     */
    private def findArtifact(component: String, platform: Platform, variant: Option[String]): Option[AudioDownloadItem] =
    {
        val platformName = platform.os match
        {
            case PlatformOS.Windows => "windows"
            case PlatformOS.MacOS   => "macos"
            case PlatformOS.Linux   => "linux"
            case PlatformOS.Other   => platform.osName.toLowerCase(Locale.ROOT)
        }
        val arch = platform.architecture
        artifacts.find { artifact =>
            artifact.component == component &&
                artifact.platform == platformName &&
                (artifact.arch == "any" || artifact.arch == arch) &&
                variant.forall(value => artifact.variant.contains(value))
        }.map { artifact =>
            AudioDownloadItem(
                id = artifact.id,
                component = artifact.component,
                label = artifact.label,
                url = artifact.url,
                fileName = artifact.fileName,
                sizeBytes = artifact.sizeBytes,
                sha256 = artifact.sha256,
                archive = artifact.archive,
                destination = artifact.destination,
                version = artifact.version
            )
        }
    }
}
