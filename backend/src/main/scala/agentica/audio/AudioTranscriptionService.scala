package agentica.audio

import agentica.platform.{Platform, PlatformOS}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 *  Options controlling one local audio transcription.
 *  @param language   Whisper language code or `auto`.
 *  @param translate  Whether to translate the transcript to English.
 *  @param cleanup    Whether the caller requested an LLM cleanup pass.
 *  @param timestamps Whether deterministic formatting should include timestamps.
 */
case class AudioTranscribeOptions(
    language:   String = "auto",
    translate:  Boolean = false,
    cleanup:    Boolean = false,
    timestamps: Boolean = false
)

/**
 *  Runs ffmpeg decoding and whisper-cli transcription.
 *  @param timeoutSeconds Maximum timeout for each external process.
 */
class AudioTranscriptionService(timeoutSeconds: Long = 1800L)
{
    private val progressPattern = """progress\s*=\s*(\d+)%""".r
    private val durationPattern = """Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)""".r

    /**
     *  Transcribes a local audio or video file.
     *  @param input       Input audio/video path.
     *  @param tools       Resolved ffmpeg/whisper-cli/model paths.
     *  @param options     Transcription options.
     *  @param useGPU      Whether to allow GPU usage in whisper-cli.
     *  @param threads     Optional thread count for whisper-cli.
     *  @param maxContext  Maximum past-text context tokens for whisper-cli (`-mc`).
     *  @param onProgress  Progress callback `(message, current, total)`.
     *  @param cancelFlag  Cancellation flag.
     *  @return            Parsed transcript or structured failure.
     */
    def transcribe(
        input:       Path,
        tools:       ResolvedAudioTools,
        options:     AudioTranscribeOptions,
        useGPU:      Boolean,
        threads:     Int,
        maxContext:  Int,
        onProgress:  (String, Int, Int) => Unit,
        cancelFlag:  AtomicBoolean
    ): Either[AudioFailure, AudioTranscript] =
    {
        val tempDir = Files.createTempDirectory("agentica-audio-")
        try
        {
            val wav = tempDir.resolve("audio.wav")
            onProgress("Checking audio duration...", 0, 100)
            val probedDuration = probeDurationSeconds(input, tools, cancelFlag)
            probedDuration.flatMap(AudioLimits.durationFailure) match
            {
                case Some(error) => return Left(error)
                case None        => ()
            }
            val effectiveTimeout = probedDuration.map(duration => math.max(timeoutSeconds, duration * 3L)).getOrElse(timeoutSeconds)
            val maxWavBytes = AudioLimits.MaxDurationSeconds * 32000L + 44L
            onProgress("Decoding audio...", 0, 100)
            val decode = AudioProcessRunner.run(
                Seq(
                    tools.ffmpegPath.toString,
                    "-nostdin", "-v", "error", "-y",
                    "-i", input.toAbsolutePath.toString,
                    "-vn", "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le",
                    "-fs", maxWavBytes.toString,
                    wav.toAbsolutePath.toString
                ),
                timeoutSeconds = effectiveTimeout,
                cancelFlag = cancelFlag
            )
            if (decode.cancelled) return Left(AudioFailure("cancelled", "Audio transcription was cancelled"))
            if (decode.timedOut) return Left(AudioFailure("decode_timeout", "ffmpeg timed out while decoding audio"))
            if (decode.exitCode != 0 || !Files.isRegularFile(wav))
                return Left(AudioFailure("decode_failed", s"ffmpeg failed to decode audio: ${tail(decode.stderr)}"))

            val wavSize = Try(Files.size(wav)).getOrElse(0L)
            val decodedDuration =
                if (wavSize > maxWavBytes) Some(AudioLimits.MaxDurationSeconds + 1L)
                else wavDurationSeconds(wav)
            decodedDuration.flatMap(AudioLimits.durationFailure) match
            {
                case Some(error) => return Left(error)
                case None        => ()
            }
            val runTimeout = decodedDuration.map(duration => math.max(timeoutSeconds, duration * 3L)).getOrElse(effectiveTimeout)

            val outputPrefix = tempDir.resolve("result").toAbsolutePath.toString
            val command = scala.collection.mutable.ListBuffer(
                tools.whisperPath.toString,
                "-m", tools.modelPath.toAbsolutePath.toString,
                "-f", wav.toAbsolutePath.toString,
                "-l", options.language,
                "-oj", "-of", outputPrefix, "-pp"
            )
            if (options.translate) command += "-tr"
            if (!useGPU) command += "-ng"
            if (threads > 0) { command += "-t"; command += threads.toString }
            if (maxContext >= 0) { command += "-mc"; command += maxContext.toString }

            onProgress("Transcribing audio...", 0, 100)
            val run = AudioProcessRunner.run(
                command.toList,
                timeoutSeconds = runTimeout,
                cancelFlag = cancelFlag,
                onStderrLine = line =>
                {
                    progressPattern.findFirstMatchIn(line).foreach { m =>
                        val pct = m.group(1).toIntOption.getOrElse(0).max(0).min(100)
                        onProgress(s"Transcribing audio ${pct}%", pct, 100)
                    }
                }
            )
            if (run.cancelled) return Left(AudioFailure("cancelled", "Audio transcription was cancelled"))
            if (run.timedOut) return Left(AudioFailure("transcription_timeout", "whisper-cli timed out while transcribing"))
            if (run.exitCode != 0)
                return Left(AudioFailure("transcription_failed", s"whisper-cli failed: ${tail(run.stderr)}"))

            val jsonPath = tempDir.resolve("result.json")
            if (!Files.isRegularFile(jsonPath))
                return Left(AudioFailure("transcription_failed", "whisper-cli did not produce JSON output"))
            parseJson(jsonPath, input.toString, tools, options)
        }
        catch
        {
            case ex: Exception =>
                Left(AudioFailure("transcription_failed", s"Audio transcription failed: ${Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)}"))
        }
        finally deleteRecursively(tempDir)
    }

    /**
     *  Probes local audio duration with ffprobe when available, otherwise with ffmpeg metadata output.
     *  @param input      Input audio/video path.
     *  @param tools      Resolved external tool paths.
     *  @param cancelFlag Cancellation flag.
     *  @return           Duration in seconds, when it can be determined.
     */
    private def probeDurationSeconds(input: Path, tools: ResolvedAudioTools, cancelFlag: AtomicBoolean): Option[Long] =
    {
        val probePath = Option(tools.ffmpegPath.getParent)
            .map(_.resolve(if (Platform.current.os == PlatformOS.Windows) "ffprobe.exe" else "ffprobe"))
            .filter(Files.isRegularFile(_))
        val fromProbe = probePath.flatMap { probe =>
            Try(AudioProcessRunner.run(
                Seq(
                    probe.toString,
                    "-v", "error",
                    "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    input.toAbsolutePath.toString
                ),
                timeoutSeconds = 15L,
                cancelFlag = cancelFlag
            )).toOption
                .filter(run => run.exitCode == 0 && !run.cancelled && !run.timedOut)
                .flatMap(run => run.stdout.linesIterator.map(_.trim).flatMap(_.toDoubleOption).toList.lastOption.map(_.toLong))
        }
        fromProbe.orElse {
            Try(AudioProcessRunner.run(
                Seq(tools.ffmpegPath.toString, "-hide_banner", "-i", input.toAbsolutePath.toString),
                timeoutSeconds = 15L,
                cancelFlag = cancelFlag
            )).toOption
                .filter(run => !run.cancelled && !run.timedOut)
                .flatMap(run => parseDuration(run.stderr))
        }
    }

    /**
     *  Estimates decoded WAV duration from its 16 kHz mono PCM size.
     *  @param wav  Decoded WAV path.
     *  @return     Duration in seconds, when the file looks like a WAV.
     */
    private def wavDurationSeconds(wav: Path): Option[Long] =
        Try(Files.size(wav)).toOption.filter(_ > 44).map(size => (size - 44) / 32000L)

    /**
     *  Parses a duration from ffmpeg metadata output.
     *  @param text  ffmpeg stderr text.
     *  @return      Duration in seconds, when present.
     */
    private def parseDuration(text: String): Option[Long] =
        durationPattern.findFirstMatchIn(Option(text).getOrElse("")).flatMap { matched =>
            for
                hours <- matched.group(1).toLongOption
                minutes <- matched.group(2).toLongOption
                seconds <- matched.group(3).toDoubleOption
            yield hours * 3600L + minutes * 60L + seconds.toLong
        }

    /**
     *  Parses whisper-cli JSON output.
     *  @param jsonPath  Path to result JSON.
     *  @param source    Source path label.
     *  @param tools     Resolved tool paths.
     *  @param options   Transcription options.
     *  @return          Parsed transcript or failure.
     */
    private def parseJson(
        jsonPath: Path,
        source:   String,
        tools:    ResolvedAudioTools,
        options:  AudioTranscribeOptions
    ): Either[AudioFailure, AudioTranscript] =
    {
        try
        {
            val root = ujson.read(Files.readString(jsonPath, StandardCharsets.UTF_8))
            val language = root.obj.get("result").flatMap(_.obj.get("language")).flatMap(_.strOpt)
                .orElse(if (options.language != "auto") Some(options.language) else None)
            val rawSegments = root.obj.get("transcription").flatMap(_.arrOpt).toList.flatten
            val segments = rawSegments.flatMap { value =>
                value.objOpt.flatMap { obj =>
                    val offsets = obj.get("offsets").flatMap(_.objOpt)
                    val start = offsets.flatMap(_.get("from")).flatMap(_.numOpt).map(_.toLong).getOrElse(0L)
                    val end = offsets.flatMap(_.get("to")).flatMap(_.numOpt).map(_.toLong).getOrElse(start)
                    obj.get("text").flatMap(_.strOpt).map(text => AudioSegment(start, end, text.trim))
                }
            }
            val text = segments.map(_.text).filter(_.nonEmpty).mkString(" ").trim
            val duration = segments.lastOption.map(_.endMs).getOrElse(0L)
            Right(AudioTranscript(
                text = text,
                segments = segments,
                language = language,
                durationMs = duration,
                source = source,
                model = tools.modelPath.getFileName.toString
            ))
        }
        catch
        {
            case ex: Exception =>
                Left(AudioFailure("invalid_output", s"Failed to parse whisper-cli JSON: ${Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)}"))
        }
    }

    /**
     *  Returns a bounded tail of an external process error stream.
     *  @param text  Error stream text.
     *  @return      Last non-empty lines, capped.
     */
    private def tail(text: String): String =
    {
        val lines = Option(text).toList.flatMap(_.linesIterator.map(_.trim).filter(_.nonEmpty).toList)
        lines.takeRight(8).mkString(" | ").take(800)
    }

    /**
     *  Recursively deletes a temporary directory.
     *  @param path  Directory path.
     */
    private def deleteRecursively(path: Path): Unit =
    {
        if (Files.exists(path))
        {
            try
            {
                val stream = Files.walk(path)
                try stream.iterator().asScala.toList.sortBy(_.getNameCount).reverse.foreach(p => Try(Files.deleteIfExists(p)))
                finally stream.close()
            }
            catch case _: Exception => ()
        }
    }
}
