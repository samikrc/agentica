package agentica.audio

import agentica.llm.{LLMProvider, LLMResponse, ToolSpec}
import agentica.permissions.{GrantDecision, PermissionCoordinator, ScopeStore}
import agentica.session.{MemoryStore, Message, Session}
import agentica.shell.SessionScratchpad
import agentica.tools.{DataServices, ExecutionContext, ModelProviders, PermissionServices}
import org.scalatest.funsuite.AnyFunSuite
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable.ListBuffer

class AudioTranscriptionServiceTest extends AnyFunSuite
{
    private val isWindows = System.getProperty("os.name").toLowerCase.contains("win")

    /** Creates an executable shell script. */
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

    /** Minimal context used by transcript cleaner tests. */
    private def context(provider: LLMProvider): ExecutionContext =
    {
        val noGrants: ScopeStore = new ScopeStore {
            def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean = false
            def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit = ()
            def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
            def deleteForSession(sessionId: String): Unit = ()
        }
        ExecutionContext(
            session = Session("s1", "Test", "", "", "test-model", Some("/tmp")),
            traceId = "audio-test",
            onEvent = _ => (),
            permissions = PermissionServices(noGrants, new PermissionCoordinator("audio-test")),
            data = DataServices(SessionScratchpad(), MemoryStore.Empty),
            models = ModelProviders(provider, None)
        )
    }

    /** Fake LLM provider returning a fixed cleaned transcript. */
    private class FakeProvider(response: String) extends LLMProvider
    {
        val modelName: String = "fake-cleanup"
        var seenMessages: List[Message] = Nil

        /** Records messages and streams the fixed response. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
        {
            seenMessages = messages
            onToken(response)
            LLMResponse(modelName, 10, 5, 1L)
        }
    }

    test("transcribes with ffmpeg and whisper-cli and parses JSON") {
        assume(!isWindows, "shell-script process fakes require a POSIX shell")
        val dir = Files.createTempDirectory("agentica-transcription-test-")
        try
        {
            val ffmpeg = script(dir, "ffmpeg", "for last; do :; done\nprintf 'fake-wav' > \"$last\"")
            val whisper = script(dir, "whisper-cli", """
                |prefix=""
                |while [ $# -gt 0 ]; do
                |  if [ "$1" = "-of" ]; then shift; prefix="$1"; fi
                |  shift
                |done
                |printf 'whisper_print_progress_callback: progress =  50%%\n' >&2
                |printf '{"result":{"language":"hi"},"transcription":[{"offsets":{"from":0,"to":1500},"text":"नमस्ते hello"},{"offsets":{"from":1500,"to":3000},"text":"world."}]}' > "${prefix}.json"
                |""".stripMargin)
            val model = dir.resolve("model.bin")
            Files.writeString(model, "model")
            val input = dir.resolve("input.mp3")
            Files.writeString(input, "audio")
            val tools = ResolvedAudioTools(whisper, ffmpeg, model, None, "auto")
            val progress = ListBuffer.empty[(String, Int, Int)]
            val result = new AudioTranscriptionService(10).transcribe(
                input,
                tools,
                AudioTranscribeOptions(language = "hi", translate = false),
                useGPU = true,
                threads = 2,
                maxContext = 0,
                onProgress = (m, c, t) => progress += ((m, c, t)),
                cancelFlag = new AtomicBoolean(false)
            )
            assert(result.isRight)
            val transcript = result.toOption.get
            assert(transcript.language.contains("hi"))
            assert(transcript.segments.size == 2)
            assert(transcript.text == "नमस्ते hello world.")
            assert(transcript.durationMs == 3000L)
            assert(progress.exists(_._1 == "Decoding audio..."))
            assert(progress.exists(_._1.contains("Transcribing audio 50%")))
        }
        finally deleteTree(dir)
    }

    test("passes translate flag for Hinglish-to-English requests") {
        assume(!isWindows, "shell-script process fakes require a POSIX shell")
        val dir = Files.createTempDirectory("agentica-translation-test-")
        try
        {
            val ffmpeg = script(dir, "ffmpeg", "for last; do :; done\nprintf 'fake-wav' > \"$last\"")
            val whisper = script(dir, "whisper-cli", """
                |prefix=""
                |translate=0
                |while [ $# -gt 0 ]; do
                |  if [ "$1" = "-of" ]; then shift; prefix="$1"; fi
                |  if [ "$1" = "-tr" ]; then translate=1; fi
                |  shift
                |done
                |if [ "$translate" = "1" ]; then text="translated hello"; else text="नमस्ते hello"; fi
                |printf '{"result":{"language":"hi"},"transcription":[{"offsets":{"from":0,"to":1500},"text":"%s"}]}' "$text" > "${prefix}.json"
                |""".stripMargin)
            val model = dir.resolve("model.bin")
            Files.writeString(model, "model")
            val input = dir.resolve("input.mp3")
            Files.writeString(input, "audio")
            val tools = ResolvedAudioTools(whisper, ffmpeg, model, None, "auto")
            val result = new AudioTranscriptionService(10).transcribe(
                input,
                tools,
                AudioTranscribeOptions(language = "hi", translate = true),
                useGPU = true,
                threads = 0,
                maxContext = 0,
                onProgress = (_, _, _) => (),
                cancelFlag = new AtomicBoolean(false)
            )
            assert(result.isRight)
            assert(result.toOption.get.text == "translated hello")
        }
        finally deleteTree(dir)
    }


    test("rejects audio longer than the hardcoded duration limit before decoding") {
        assume(!isWindows, "shell-script process fakes require a POSIX shell")
        val dir = Files.createTempDirectory("agentica-duration-test-")
        try
        {
            val ffmpeg = script(dir, "ffmpeg", """
                |if [ "$1" = "-hide_banner" ]; then
                |  printf '  Duration: 04:00:00.00, start: 0.000000, bitrate: 1 kb/s\n' >&2
                |  exit 1
                |fi
                |for last; do :; done
                |printf 'fake-wav' > "$last"
                |""".stripMargin)
            val whisper = script(dir, "whisper-cli", "exit 0")
            val model = dir.resolve("model.bin")
            Files.writeString(model, "model")
            val input = dir.resolve("long.mp3")
            Files.writeString(input, "audio")
            val tools = ResolvedAudioTools(whisper, ffmpeg, model, None, "auto")
            val result = new AudioTranscriptionService(10).transcribe(
                input,
                tools,
                AudioTranscribeOptions(language = "en"),
                useGPU = true,
                threads = 2,
                maxContext = 0,
                onProgress = (_, _, _) => (),
                cancelFlag = new AtomicBoolean(false)
            )
            assert(result.left.toOption.exists(_.code == "audio_too_long"))
        }
        finally deleteTree(dir)
    }

    test("LLM cleanup skips transcripts above the hardcoded cleanup limit") {
        val provider = new FakeProvider("Cleaned transcript.")
        val longText = "a" * (AudioLimits.MaxCleanupChars + 1)
        val result = TranscriptUtilities.clean(longText, translate = false, provider, None, context(provider), "docs_transcribe_audio")
        assert(!result.applied)
        assert(result.text == longText)
        assert(result.warnings.exists(_.contains("too long")))
    }

    test("deterministic formatter creates paragraphs and timestamps") {
        val transcript = AudioTranscript(
            text = "Hello. World. Next.",
            segments = List(
                AudioSegment(0, 1000, "Hello."),
                AudioSegment(1000, 2000, "World."),
                AudioSegment(4000, 5000, "Next.")
            ),
            language = Some("en"),
            durationMs = 5000,
            source = "test",
            model = "test"
        )
        assert(TranscriptUtilities.format(transcript, timestamps = false) == "Hello. World.\n\nNext.")
        assert(TranscriptUtilities.format(transcript, timestamps = true) == "[00:00] Hello. World.\n\n[00:04] Next.")
        assert(TranscriptUtilities.formatTimestamp(3661000L) == "01:01:01")
    }

    test("LLM cleanup sends translation prompt and returns cleaned text") {
        val provider = new FakeProvider("Cleaned English transcript.")
        val result = TranscriptUtilities.clean(
            "one.\n\ntwo.",
            translate = true,
            provider,
            tokenAccounting = None,
            context(provider),
            "docs_transcribe_audio"
        )
        assert(result.applied)
        assert(result.text == "Cleaned English transcript.")
        assert(provider.seenMessages.head.content.contains("Translate"))
        assert(provider.seenMessages.size == 2)
    }

    test("LLM cleanup falls back to original text on provider failure") {
        val provider = new LLMProvider {
            val modelName: String = "failing"
            /** Fails the cleanup call intentionally. */
            def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                      tools: List[ToolSpec] = Nil): LLMResponse =
                throw new RuntimeException("boom")
        }
        val result = TranscriptUtilities.clean("original text", translate = false, provider, None, context(provider), "docs_transcribe_audio")
        assert(!result.applied)
        assert(result.text == "original text")
        assert(result.warnings.exists(_.contains("boom")))
    }

    test("transcript chunking respects max size") {
        val chunks = TranscriptUtilities.splitChunks("one. two. three. four.", 10)
        assert(chunks.nonEmpty)
        assert(chunks.forall(_.length <= 10))
    }
    test("passes the standard whisper-cli flags including threads, max context, and txt/json output") {
        assume(!isWindows, "shell-script process fakes require a POSIX shell")
        val dir = Files.createTempDirectory("agentica-flags-test-")
        try
        {
            val ffmpeg = script(dir, "ffmpeg", "for last; do :; done\nprintf 'fake-wav' > \"$last\"")
            val whisper = script(dir, "whisper-cli", """
                |prefix=""
                |lang=""
                |threads=""
                |mc=""
                |while [ $# -gt 0 ]; do
                |  case "$1" in
                |    -of) shift; prefix="$1" ;;
                |    -l) shift; lang="$1" ;;
                |    -t) shift; threads="$1" ;;
                |    -mc) shift; mc="$1" ;;
                |  esac
                |  shift
                |done
                |if [ "$lang" != "en" ] || [ "$threads" != "10" ] || [ "$mc" != "0" ]; then
                |  echo "unexpected whisper-cli flags" >&2
                |  exit 2
                |fi
                |printf '{"result":{"language":"en"},"transcription":[{"offsets":{"from":0,"to":1000},"text":"ok"}]}' > "${prefix}.json"
                |""".stripMargin)
            val model = dir.resolve("model.bin")
            Files.writeString(model, "model")
            val input = dir.resolve("input.mp4")
            Files.writeString(input, "video")
            val tools = ResolvedAudioTools(whisper, ffmpeg, model, None, "auto")
            val result = new AudioTranscriptionService(10).transcribe(
                input,
                tools,
                AudioTranscribeOptions(language = "en"),
                useGPU = true,
                threads = 10,
                maxContext = 0,
                onProgress = (_, _, _) => (),
                cancelFlag = new AtomicBoolean(false)
            )
            assert(result.isRight)
            assert(result.toOption.get.text == "ok")
        }
        finally deleteTree(dir)
    }

}
