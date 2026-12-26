package agentica.audio

import agentica.platform.Platform
import org.scalatest.funsuite.AnyFunSuite
import java.nio.file.{Files, Path}

class AudioDependencyManagerTest extends AnyFunSuite
{
    /** Creates an executable shell script in a directory. */
    private def script(dir: Path, name: String, body: String): Path =
    {
        val path = dir.resolve(name)
        Files.writeString(path, s"#!/bin/sh\n$body\n")
        path.toFile.setExecutable(true)
        path
    }

    /** Deletes a temporary directory tree. */
    private def deleteTree(path: Path): Unit =
    {
        if (Files.exists(path))
        {
            val stream = Files.walk(path)
            try stream.sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))
            finally stream.close()
        }
    }

    test("Whisper model registry contains pinned default model") {
        val model = AudioArtifacts.defaultModel
        assert(model.id == "large-v3-turbo")
        assert(model.fileName == "ggml-large-v3-turbo.bin")
        assert(model.sizeBytes == 1624555275L)
        assert(model.sha256.length == 64)
        assert(AudioArtifacts.resolveModel("large-v3-turbo").id == "large-v3-turbo")
    }

    test("macOS common path detection finds existing executables") {
        val dataDir = Files.createTempDirectory("agentica-audio-data-")
        val binDir = Files.createTempDirectory("agentica-audio-bin-")
        try
        {
            script(binDir, "whisper-cli", "echo 'whisper.cpp version: test-whisper'")
            script(binDir, "ffmpeg", "echo 'ffmpeg version test-ffmpeg'")
            script(binDir, "yt-dlp", "echo '2026.12.12'")
            val manager = new AudioDependencyManager(
                dataDir = dataDir,
                platform = Platform("Mac OS X", "aarch64"),
                pathEnv = "",
                env = Map("HOME" -> dataDir.toString),
                commonDirs = List(binDir)
            )
            val status = manager.detect(AudioRuntimeSettings())
            assert(status.components.find(_.id == "whisper-cli").exists(_.available))
            assert(status.components.find(_.id == "ffmpeg").exists(_.available))
            assert(status.components.find(_.id == "yt-dlp").exists(_.available))
            assert(status.components.find(_.id == "whisper-cli").flatMap(_.version).exists(_.contains("test-whisper")))
            assert(manager.searchDirectories.contains(Path.of("/opt/homebrew/bin")))
            assert(manager.searchDirectories.contains(Path.of("/usr/local/bin")))
        }
        finally
        {
            deleteTree(dataDir)
            deleteTree(binDir)
        }
    }

    test("Windows search directories include common package-manager locations") {
        val dataDir = Files.createTempDirectory("agentica-audio-win-")
        try
        {
            val manager = new AudioDependencyManager(
                dataDir = dataDir,
                platform = Platform("Windows 11", "amd64"),
                pathEnv = "",
                env = Map(
                    "LOCALAPPDATA" -> "C:\\Users\\test\\AppData\\Local",
                    "USERPROFILE" -> "C:\\Users\\test",
                    "ProgramData" -> "C:\\ProgramData",
                    "ProgramFiles" -> "C:\\Program Files",
                    "SystemRoot" -> "C:\\Windows"
                )
            )
            val dirs = manager.searchDirectories.map(_.toString)
            assert(dirs.exists(_.contains("WinGet")))
            assert(dirs.exists(_.contains("scoop")))
            assert(dirs.exists(_.contains("chocolatey")))
            assert(dirs.exists(_.contains("System32")))
        }
        finally deleteTree(dataDir)
    }

    test("Windows CUDA variant selection follows GPU and driver") {
        val dataDir = Files.createTempDirectory("agentica-audio-variant-")
        try
        {
            val manager = new AudioDependencyManager(
                dataDir = dataDir,
                platform = Platform("Windows 11", "amd64"),
                pathEnv = "",
                env = Map.empty
            )
            val settings = AudioRuntimeSettings()
            val ada = AudioGpuInfo("RTX 4080 Laptop GPU", "596.58", "8.9", Some("13.0"))
            val old = AudioGpuInfo("GTX 1080", "522.06", "6.1", Some("11.8"))
            val blackwell = AudioGpuInfo("RTX 5090", "596.58", "12.0", Some("13.0"))
            assert(manager.selectVariant(settings, Some(ada)) == "cuda124")
            assert(manager.selectVariant(settings, Some(old)) == "cuda118")
            assert(manager.selectVariant(settings, Some(blackwell)) == "cpu")
            assert(manager.selectVariant(settings, None) == "cpu")
            assert(manager.selectVariant(settings.copy(whisperVariant = "cuda118"), Some(ada)) == "cuda118")
        }
        finally deleteTree(dataDir)
    }

    test("Windows setup plan selects CUDA 12.4 archive and pinned model") {
        val dataDir = Files.createTempDirectory("agentica-audio-plan-")
        try
        {
            val manager = new AudioDependencyManager(
                dataDir = dataDir,
                platform = Platform("Windows 11", "amd64"),
                pathEnv = "",
                env = Map.empty
            )
            val gpu = AudioGpuInfo("NVIDIA GeForce RTX 4080 Laptop GPU", "596.58", "8.9", Some("13.0"))
            val status = AudioDependencyStatus(
                components = List(
                    AudioComponentStatus("whisper-cli", "Whisper CLI", available = false),
                    AudioComponentStatus("ffmpeg", "FFmpeg", available = false),
                    AudioComponentStatus("model", "Whisper model", available = false),
                    AudioComponentStatus("yt-dlp", "yt-dlp", available = false)
                ),
                gpu = Some(gpu),
                variant = "cuda124",
                ready = false
            )
            val plan = manager.buildPlan(
                "docs_transcribe_audio",
                AudioRuntimeSettings(),
                status,
                Set("whisper-cli", "ffmpeg", "model")
            )
            assert(plan.items.map(_.component).toSet == Set("whisper-cli", "ffmpeg", "model"))
            assert(plan.items.find(_.component == "whisper-cli").exists(_.fileName == "whisper-bin-win-cuda-12.4.0-x64.zip"))
            assert(plan.items.find(_.component == "model").exists(_.fileName == "ggml-large-v3-turbo.bin"))
            assert(plan.totalBytes == plan.items.map(_.sizeBytes).sum)
            assert(plan.manualSteps.isEmpty)
            assert(plan.variant == "cuda124")
        }
        finally deleteTree(dataDir)
    }

    test("macOS setup plan includes Homebrew manual steps and auto model") {
        val dataDir = Files.createTempDirectory("agentica-audio-plan-mac-")
        try
        {
            val manager = new AudioDependencyManager(
                dataDir = dataDir,
                platform = Platform("Mac OS X", "aarch64"),
                pathEnv = "",
                env = Map.empty
            )
            val status = AudioDependencyStatus(
                components = List(
                    AudioComponentStatus("whisper-cli", "Whisper CLI", available = false),
                    AudioComponentStatus("ffmpeg", "FFmpeg", available = false),
                    AudioComponentStatus("model", "Whisper model", available = false),
                    AudioComponentStatus("yt-dlp", "yt-dlp", available = false)
                ),
                variant = "auto",
                ready = false
            )
            val plan = manager.buildPlan(
                "media_transcribe_youtube",
                AudioRuntimeSettings(),
                status,
                Set("whisper-cli", "ffmpeg", "model", "yt-dlp")
            )
            assert(plan.items.map(_.component).toSet == Set("model", "yt-dlp"))
            assert(plan.manualSteps.map(_.component).toSet == Set("whisper-cli", "ffmpeg"))
            assert(plan.manualSteps.exists(_.command == "brew install whisper.cpp"))
            assert(plan.manualSteps.exists(_.command == "brew install ffmpeg"))
        }
        finally deleteTree(dataDir)
    }
    test("audio runtime defaults use 60% CPU threads and fixed zero max context") {
        val expectedThreads = math.max(1, math.round(Runtime.getRuntime.availableProcessors() * 0.6).toInt)
        assert(AudioRuntimeSettings.defaultThreads == expectedThreads)
        val settings = AudioRuntimeSettings()
        assert(settings.threads == expectedThreads)
        assert(settings.maxContext == 0)
    }

    test("invalid explicit executable path is not offered a managed download") {
        val dataDir = Files.createTempDirectory("agentica-audio-explicit-")
        try
        {
            val manager = new AudioDependencyManager(
                dataDir = dataDir,
                platform = Platform("Windows 11", "amd64"),
                pathEnv = "",
                env = Map.empty
            )
            val status = AudioDependencyStatus(
                components = List(
                    AudioComponentStatus("whisper-cli", "Whisper CLI", available = false),
                    AudioComponentStatus("ffmpeg", "FFmpeg", available = false)
                ),
                variant = "cpu",
                ready = false
            )
            val settings = AudioRuntimeSettings(
                whisperExecutable = "/missing/whisper-cli",
                ffmpegExecutable = "/missing/ffmpeg"
            )
            val plan = manager.buildPlan("docs_transcribe_audio", settings, status, Set("whisper-cli", "ffmpeg"))
            assert(plan.items.isEmpty)
            assert(plan.manualSteps.map(_.component).toSet == Set("whisper-cli", "ffmpeg"))
            assert(plan.manualSteps.exists(_.detail.contains("Configured path")))
        }
        finally deleteTree(dataDir)
    }

}
