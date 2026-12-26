package agentica.tools.audio

import agentica.audio.{AudioFailure, AudioLimits, AudioSegment, AudioTranscribeOptions, AudioTranscript, AudioTranscriptionService, ResolvedAudioTools, YtDlpManager}
import agentica.llm.{LLMProvider, LLMResponse, ToolSpec}
import agentica.permissions.{GrantDecision, PermissionCoordinator, ScopeStore}
import agentica.session.{MemoryStore, Message, Session}
import agentica.shell.SessionScratchpad
import agentica.tools.{DataServices, ExecutionContext, ModelProviders, PermissionServices, ToolBody, ToolRuntimeSettings, ToolStatus, UntrustedContent}
import agentica.tools.web.WebFetchConfig
import agentica.audio.AudioRuntimeSettings
import org.scalatest.funsuite.AnyFunSuite
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.atomic.AtomicBoolean

class AudioToolsTest extends AnyFunSuite
{
    private val noGrants: ScopeStore = new ScopeStore {
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean = false
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit = ()
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
        def deleteForSession(sessionId: String): Unit = ()
    }

    private val nullProvider: LLMProvider = new LLMProvider {
        val modelName: String = "null"
        /** Throws because chat completions are not used by this test double. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            throw UnsupportedOperationException("not used")
    }

    /** Creates a test context rooted at a temporary workspace. */
    private def context(root: Path, webFetch: WebFetchConfig = WebFetchConfig()): (ExecutionContext, SessionScratchpad) =
    {
        val scratchpad = SessionScratchpad()
        val ctx = ExecutionContext(
            session = Session("s1", "Test", "", "", "test-model", Some(root.toString)),
            traceId = "audio-tool-test",
            onEvent = _ => (),
            permissions = PermissionServices(noGrants, new PermissionCoordinator("audio-tool-test")),
            data = DataServices(scratchpad, MemoryStore.Empty),
            models = ModelProviders(nullProvider, None),
            runtimeSettings = ToolRuntimeSettings(
                audio = AudioRuntimeSettings(),
                webFetch = webFetch
            )
        )
        (ctx, scratchpad)
    }

    /** Fake transcription service returning a fixed transcript. */
    private class FakeService(transcript: AudioTranscript) extends AudioTranscriptionService(1)
    {
        /** Returns the fixed transcript without running processes. */
        override def transcribe(
            input: Path,
            tools: ResolvedAudioTools,
            options: AudioTranscribeOptions,
            useGPU: Boolean,
            threads: Int,
            maxContext: Int,
            onProgress: (String, Int, Int) => Unit,
            cancelFlag: AtomicBoolean
        ): Either[AudioFailure, AudioTranscript] = Right(transcript)
    }

    /** Fake yt-dlp manager writing a placeholder audio file. */
    private class FakeYtDlp(duration: Option[Long] = Some(60L)) extends YtDlpManager(1)
    {
        /** Returns the fixed duration used for guardrail tests. */
        override def probeDurationSeconds(ytDlp: Path, url: String, cancelFlag: AtomicBoolean): Option[Long] = duration

        /** Writes a placeholder file into the temporary directory. */
        override def downloadAudio(
            ytDlp: Path,
            url: String,
            tempDir: Path,
            onProgress: (String, Int, Int) => Unit,
            cancelFlag: AtomicBoolean,
            ffmpegPath: Option[Path]
        ): Either[AudioFailure, Path] =
        {
            val file = tempDir.resolve("audio.m4a")
            Files.writeString(file, "audio")
            Right(file)
        }
    }

    private val fixedTools = ResolvedAudioTools(
        Paths.get("/bin/whisper-cli"),
        Paths.get("/bin/ffmpeg"),
        Paths.get("/tmp/model.bin"),
        Some(Paths.get("/bin/yt-dlp")),
        "auto"
    )

    test("docs_transcribe_audio validates required and boolean arguments") {
        val tool = new DocsTranscribeAudio(new FakeService(AudioTranscript("x", Nil, Some("en"), 0, "x", "m")), (_, _, _) => Right(fixedTools))
        assert(tool.validate(Map.empty).isLeft)
        assert(tool.validate(Map("path" -> "a.mp3", "translate" -> "maybe")).isLeft)
        assert(tool.validate(Map("path" -> "a.mp3", "language" -> "hi", "translate" -> "true")).isRight)
    }

    test("docs_transcribe_audio renders transcript and stores it") {
        val root = Files.createTempDirectory("agentica-audio-tool-")
        try
        {
            Files.writeString(root.resolve("sample.mp3"), "audio")
            val transcript = AudioTranscript(
                "hello world",
                List(AudioSegment(0, 1000, "hello world")),
                Some("en"), 1000, "sample.mp3", "model"
            )
            val tool = new DocsTranscribeAudio(new FakeService(transcript), (_, _, _) => Right(fixedTools))
            val (ctx, scratchpad) = context(root)
            val result = tool.execute(tool.validate(Map("path" -> "sample.mp3")).toOption.get, ctx)
            assert(result.error.isEmpty)
            val rendered = tool.render(result, ctx)
            assert(rendered.status == ToolStatus.Ok)
            assert(rendered.body.exists(_.isInstanceOf[ToolBody.Inline]))
            assert(scratchpad.size == 1)
            assert(rendered.metadata("model") == "model")
        }
        finally deleteTree(root)
    }

    test("docs_transcribe_audio routes large transcripts to scratchpad") {
        val root = Files.createTempDirectory("agentica-audio-tool-large-")
        try
        {
            Files.writeString(root.resolve("sample.mp3"), "audio")
            val longText = "word " * 5000
            val transcript = AudioTranscript(
                longText,
                List(AudioSegment(0, 1000, longText)),
                Some("en"), 1000, "sample.mp3", "model"
            )
            val tool = new DocsTranscribeAudio(new FakeService(transcript), (_, _, _) => Right(fixedTools))
            val (ctx, scratchpad) = context(root)
            val result = tool.execute(tool.validate(Map("path" -> "sample.mp3")).toOption.get, ctx)
            val rendered = tool.render(result, ctx)
            assert(rendered.body.exists(_.isInstanceOf[ToolBody.ScratchRef]))
            assert(scratchpad.size == 1)
        }
        finally deleteTree(root)
    }

    test("media_transcribe_youtube validates hosts and permission targets") {
        val tool = new MediaTranscribeYoutube(new FakeService(AudioTranscript("x", Nil, None, 0, "x", "m")), new FakeYtDlp, (_, _, _) => Right(fixedTools))
        assert(tool.validate(Map("url" -> "https://example.com/video")).isLeft)
        assert(tool.validate(Map("url" -> "https://www.youtube.com/watch?v=abc")).isRight)
        val root = Files.createTempDirectory("agentica-youtube-tool-")
        try
        {
            val (ctx, _) = context(root, WebFetchConfig(trustPopularDomains = false))
            val input = tool.validate(Map("url" -> "https://www.youtube.com/watch?v=abc")).toOption.get
            assert(tool.permissionTarget(input, ctx).exists(_.displayPath.contains("youtube.com")))
            val (trustedCtx, _) = context(root, WebFetchConfig(trustPopularDomains = false, trustedDomains = Set("youtube.com")))
            assert(tool.permissionTarget(input, trustedCtx).isEmpty)
        }
        finally deleteTree(root)
    }


    test("media_transcribe_youtube rejects videos longer than the duration limit") {
        val root = Files.createTempDirectory("agentica-youtube-long-")
        try
        {
            val transcript = AudioTranscript("x", Nil, Some("en"), 0, "x", "model")
            val tool = new MediaTranscribeYoutube(
                new FakeService(transcript),
                new FakeYtDlp(Some(AudioLimits.MaxDurationSeconds + 60L)),
                (_, _, _) => Right(fixedTools)
            )
            val (ctx, _) = context(root)
            val input = tool.validate(Map("url" -> "https://www.youtube.com/watch?v=abc")).toOption.get
            val result = tool.execute(input, ctx)
            assert(result.error.exists(_.code == "audio_too_long"))
        }
        finally deleteTree(root)
    }

    test("media_transcribe_youtube rejects unknown duration before downloading") {
        val root = Files.createTempDirectory("agentica-youtube-unknown-")
        try
        {
            val transcript = AudioTranscript("x", Nil, Some("en"), 0, "x", "model")
            val tool = new MediaTranscribeYoutube(
                new FakeService(transcript),
                new FakeYtDlp(None),
                (_, _, _) => Right(fixedTools)
            )
            val (ctx, _) = context(root)
            val input = tool.validate(Map("url" -> "https://www.youtube.com/watch?v=abc")).toOption.get
            val result = tool.execute(input, ctx)
            assert(result.error.exists(_.code == "duration_unknown"))
        }
        finally deleteTree(root)
    }

    test("media_transcribe_youtube marks output untrusted") {
        val root = Files.createTempDirectory("agentica-youtube-exec-")
        try
        {
            val transcript = AudioTranscript(
                "youtube transcript",
                List(AudioSegment(0, 1000, "youtube transcript")),
                Some("en"), 1000, "https://www.youtube.com/watch?v=abc", "model"
            )
            val tool = new MediaTranscribeYoutube(new FakeService(transcript), new FakeYtDlp, (_, _, _) => Right(fixedTools))
            val (ctx, _) = context(root)
            val input = tool.validate(Map("url" -> "https://www.youtube.com/watch?v=abc")).toOption.get
            val result = tool.execute(input, ctx)
            assert(result.untrusted)
            val rendered = tool.render(result, ctx)
            assert(rendered.metadata.get(UntrustedContent.MetadataKey).contains("true"))
            rendered.body match
            {
                case Some(ToolBody.Inline(text)) => assert(text.startsWith(UntrustedContent.Marker))
                case other => fail(s"expected inline untrusted body, got $other")
            }
        }
        finally deleteTree(root)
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
}
