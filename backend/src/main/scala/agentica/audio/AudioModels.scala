package agentica.audio

import agentica.settings.AppSettings
import upickle.default.*

/**
 *  Runtime audio-transcription settings snapshot for one agent run.
 *  @param provider          Selected provider (`local` for now).
 *  @param whisperExecutable Explicit `whisper-cli` path; empty means auto-detect or managed.
 *  @param whisperVariant    Windows whisper.cpp variant: `auto`, `cpu`, `cuda118`, or `cuda124`.
 *  @param ffmpegExecutable  Explicit `ffmpeg` path; empty means auto-detect or managed.
 *  @param model             Whisper model identifier.
 *  @param modelPath         Explicit Whisper model path; empty means managed model path.
 *  @param useGPU            Whether to allow GPU acceleration in `whisper-cli`.
 *  @param threads           Computed thread count passed to `whisper-cli` (60% of CPU count).
 *  @param maxContext        Maximum past-text context tokens passed as `-mc` (always 0 to avoid repetition).
 *  @param ytDlpExecutable   Explicit `yt-dlp` path; empty means auto-detect or managed.
 */
case class AudioRuntimeSettings(
    provider:          String  = "local",
    whisperExecutable: String  = "",
    whisperVariant:    String  = "auto",
    ffmpegExecutable:  String  = "",
    model:             String  = "large-v3-turbo",
    modelPath:         String  = "",
    useGPU:            Boolean = true,
    threads:           Int     = AudioRuntimeSettings.defaultThreads,
    maxContext:        Int     = AudioRuntimeSettings.DefaultMaxContext,
    ytDlpExecutable:   String  = ""
)

object AudioRuntimeSettings
{
    /** Fixed whisper-cli max-context value; 0 avoids repeated text toward the end of long audio. */
    val DefaultMaxContext: Int = 0

    /**
     *  Computes the default thread count as approximately 60% of available CPUs.
     *  @return Thread count, at least 1.
     */
    def defaultThreads: Int =
        math.max(1, math.round(Runtime.getRuntime.availableProcessors() * 0.6).toInt)

    /**
     *  Builds an audio runtime snapshot from persisted application settings.
     *  @param settings  Persisted application settings.
     *  @return          Audio-specific runtime settings snapshot.
     */
    def fromAppSettings(settings: AppSettings): AudioRuntimeSettings =
        AudioRuntimeSettings(
            provider          = settings.audio.provider,
            whisperExecutable = settings.audio.whisperExecutable,
            whisperVariant    = settings.audio.whisperVariant,
            ffmpegExecutable  = settings.audio.ffmpegExecutable,
            model             = settings.audio.model,
            modelPath         = settings.audio.modelPath,
            useGPU            = settings.audio.useGPU,
            threads           = AudioRuntimeSettings.defaultThreads,
            maxContext        = AudioRuntimeSettings.DefaultMaxContext,
            ytDlpExecutable   = settings.audio.ytDlpExecutable
        )
}

/** Hardcoded audio processing guardrails. */
object AudioLimits
{
    /** Maximum accepted audio duration in minutes. */
    val MaxDurationMinutes: Int = 180

    /** Maximum accepted audio duration in seconds. */
    val MaxDurationSeconds: Long = MaxDurationMinutes.toLong * 60L

    /** Maximum transcript characters eligible for optional LLM cleanup. */
    val MaxCleanupChars: Int = 200000

    /**
     *  Builds a failure when an audio duration exceeds the hardcoded limit.
     *  @param seconds  Audio duration in seconds.
     *  @return         Structured `audio_too_long` failure, or `None` when within limit.
     */
    def durationFailure(seconds: Long): Option[AudioFailure] =
        if (seconds > MaxDurationSeconds)
            Some(AudioFailure(
                code = "audio_too_long",
                message = s"Audio duration ${formatDuration(seconds)} exceeds the $MaxDurationMinutes-minute limit",
                hints = List("Trim or split the audio into shorter files, then retry.")
            ))
        else None

    /**
     *  Formats a duration in seconds as a readable string.
     *  @param seconds  Duration in seconds.
     *  @return         Formatted duration.
     */
    private def formatDuration(seconds: Long): String =
    {
        val hours = seconds / 3600L
        val minutes = (seconds % 3600L) / 60L
        val remaining = seconds % 60L
        if (hours > 0) s"${hours}h ${minutes}m ${remaining}s"
        else s"${minutes}m ${remaining}s"
    }
}

/**
 *  One timestamped transcript segment.
 *  @param startMs  Segment start time in milliseconds.
 *  @param endMs    Segment end time in milliseconds.
 *  @param text     Segment text.
 */
case class AudioSegment(startMs: Long, endMs: Long, text: String) derives ReadWriter

/**
 *  Result of transcribing one audio input.
 *  @param text       Plain transcript text, before presentation formatting.
 *  @param segments   Timestamped segments returned by whisper.cpp.
 *  @param language   Detected or requested source language.
 *  @param durationMs Audio duration in milliseconds.
 *  @param source     Source path or URL label.
 *  @param model      Whisper model identifier.
 *  @param warnings   Non-fatal warnings collected during transcription.
 *  @param untrusted  Whether the transcript should be marked as untrusted content.
 */
case class AudioTranscript(
    text:       String,
    segments:   List[AudioSegment],
    language:   Option[String],
    durationMs: Long,
    source:     String,
    model:      String,
    warnings:   List[String] = Nil,
    untrusted:  Boolean = false
)

/**
 *  Structured audio failure.
 *  @param code     Stable error code.
 *  @param message  Human-readable failure message.
 *  @param hints    Optional recovery hints.
 */
case class AudioFailure(
    code:    String,
    message: String,
    hints:   List[String] = Nil
)

/**
 *  Detected NVIDIA GPU details on Windows.
 *  @param name                GPU display name.
 *  @param driverVersion       Installed NVIDIA driver version.
 *  @param computeCapability   Compute capability from `nvidia-smi`.
 *  @param cudaVersion         Driver-supported CUDA version, when available.
 */
case class AudioGpuInfo(
    name:              String,
    driverVersion:     String,
    computeCapability: String,
    cudaVersion:       Option[String] = None
) derives ReadWriter

/**
 *  Detection status for one audio dependency component.
 *  @param id                 Component identifier (`whisper-cli`, `ffmpeg`, `model`, `yt-dlp`).
 *  @param label              Human-readable component name.
 *  @param available          Whether the component is ready to use.
 *  @param path               Resolved executable or model path.
 *  @param version            Detected version string.
 *  @param managed            Whether the path is under Agentica's managed tools directory.
 *  @param detail             Additional diagnostic detail.
 *  @param downloadAvailable  Whether Agentica can download this component automatically.
 *  @param manualHint         Manual setup command or guidance when auto-download is unavailable.
 */
case class AudioComponentStatus(
    id:                String,
    label:             String,
    available:         Boolean,
    path:              Option[String] = None,
    version:           Option[String] = None,
    managed:           Boolean = false,
    detail:            Option[String] = None,
    downloadAvailable: Boolean = false,
    manualHint:        Option[String] = None
) derives ReadWriter

/**
 *  Overall audio dependency status.
 *  @param components  Detection status for every audio component.
 *  @param gpu         Detected NVIDIA GPU details.
 *  @param modelPath   Resolved model path.
 *  @param variant     Selected Windows whisper.cpp variant.
 *  @param ready       Whether all local-transcription dependencies are ready.
 */
case class AudioDependencyStatus(
    components: List[AudioComponentStatus],
    gpu:        Option[AudioGpuInfo] = None,
    modelPath:  Option[String] = None,
    variant:    String = "auto",
    ready:      Boolean = false
) derives ReadWriter

/**
 *  One downloadable audio dependency artifact.
 *  @param id             Stable artifact identifier.
 *  @param component      Owning component identifier.
 *  @param label          Human-readable download label.
 *  @param url            Pinned download URL.
 *  @param fileName       Downloaded archive or file name.
 *  @param sizeBytes      Expected file size in bytes.
 *  @param sha256         Expected SHA-256 hex digest.
 *  @param archive        Whether the downloaded file is a zip archive to extract.
 *  @param destination    Destination directory relative to Agentica's data directory.
 *  @param version        Pinned version/build identifier.
 */
case class AudioDownloadItem(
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
 *  One manual setup step required on a platform without a managed binary.
 *  @param component  Component identifier.
 *  @param title      Short step title.
 *  @param command    Copyable command, when applicable.
 *  @param url        Reference URL, when applicable.
 *  @param detail     Additional explanation.
 */
case class AudioManualStep(
    component: String,
    title:     String,
    command:   String,
    url:       Option[String] = None,
    detail:    String = ""
) derives ReadWriter

/**
 *  Complete audio setup plan shown to the user before downloads begin.
 *  @param tool         Tool requesting setup.
 *  @param detected     Detection status for all components.
 *  @param items        Automatic downloads included in this plan.
 *  @param manualSteps  Manual setup steps required for missing components.
 *  @param totalBytes   Total automatic download size in bytes.
 *  @param destination  Managed data directory displayed in the approval modal.
 *  @param gpu          Detected GPU details.
 *  @param variant      Selected Windows whisper.cpp variant.
 */
case class AudioSetupPlan(
    tool:        String,
    detected:    List[AudioComponentStatus],
    items:       List[AudioDownloadItem],
    manualSteps: List[AudioManualStep],
    totalBytes:  Long,
    destination: String,
    gpu:         Option[AudioGpuInfo] = None,
    variant:     String = "auto"
) derives ReadWriter

/**
 *  Resolved executable and model paths ready for transcription.
 *  @param whisperPath  Resolved `whisper-cli` executable.
 *  @param ffmpegPath   Resolved `ffmpeg` executable.
 *  @param modelPath    Resolved Whisper model file.
 *  @param ytDlpPath    Resolved `yt-dlp` executable when available.
 *  @param variant      Selected Windows whisper.cpp variant.
 */
case class ResolvedAudioTools(
    whisperPath: java.nio.file.Path,
    ffmpegPath:  java.nio.file.Path,
    modelPath:   java.nio.file.Path,
    ytDlpPath:   Option[java.nio.file.Path],
    variant:     String
)
