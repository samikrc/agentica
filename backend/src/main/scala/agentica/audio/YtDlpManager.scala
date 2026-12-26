package agentica.audio

import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*

/**
 *  Downloads audio from YouTube using yt-dlp.
 *  @param timeoutSeconds Maximum download timeout in seconds.
 */
class YtDlpManager(timeoutSeconds: Long = 1800L)
{
    private val progressPattern = """\[download\]\s+(\d+(?:\.\d+)?)%""".r

    /**
     *  Probes YouTube video duration without downloading media.
     *  @param ytDlp       Resolved yt-dlp executable.
     *  @param url         Validated YouTube URL.
     *  @param cancelFlag  Cancellation flag.
     *  @return            Duration in seconds, when reported by yt-dlp.
     */
    def probeDurationSeconds(ytDlp: Path, url: String, cancelFlag: AtomicBoolean): Option[Long] =
    {
        scala.util.Try(AudioProcessRunner.run(
            Seq(
                ytDlp.toString,
                "--no-config",
                "--no-playlist",
                "--skip-download",
                "--print", "duration",
                url
            ),
            timeoutSeconds = 60L,
            cancelFlag = cancelFlag
        )).toOption
            .filter(run => run.exitCode == 0 && !run.cancelled && !run.timedOut)
            .flatMap(run => run.stdout.linesIterator.map(_.trim).flatMap(_.toDoubleOption).toList.lastOption.map(_.toLong))
    }

    /**
     *  Downloads the best available audio stream into a temporary directory.
     *  @param ytDlp       Resolved yt-dlp executable.
     *  @param url         Validated YouTube URL.
     *  @param tempDir     Destination temporary directory.
     *  @param onProgress  Progress callback `(message, current, total)`.
     *  @param cancelFlag  Cancellation flag.
     *  @param ffmpegPath  Resolved ffmpeg executable for yt-dlp post-processing.
     *  @return            Downloaded audio path or structured failure.
     */
    def downloadAudio(
        ytDlp:      Path,
        url:        String,
        tempDir:    Path,
        onProgress: (String, Int, Int) => Unit,
        cancelFlag: AtomicBoolean,
        ffmpegPath: Option[Path] = None
    ): Either[AudioFailure, Path] =
    {
        val outputTemplate = tempDir.resolve("%(id)s.%(ext)s").toAbsolutePath.toString
        onProgress("Downloading YouTube audio...", 0, 100)
        def report(line: String): Unit =
            progressPattern.findFirstMatchIn(line).foreach { m =>
                val pct = m.group(1).toDoubleOption.map(d => d.toInt.max(0).min(100)).getOrElse(0)
                onProgress(s"Downloading YouTube audio ${pct}%", pct, 100)
            }
        val ffmpegArgs = ffmpegPath.toList.flatMap(path =>
            List("--ffmpeg-location", path.toAbsolutePath.toString))
        val run = AudioProcessRunner.run(
            Seq(
                ytDlp.toString,
                "--no-config",
                "--no-playlist",
                "--newline",
                "-f", "bestaudio/best"
            ) ++ ffmpegArgs ++ Seq(
                "-o", outputTemplate,
                url
            ),
            timeoutSeconds = timeoutSeconds,
            cancelFlag = cancelFlag,
            onStderrLine = report,
            onStdoutLine = report
        )
        if (run.cancelled) Left(AudioFailure("cancelled", "YouTube download was cancelled"))
        else if (run.timedOut) Left(AudioFailure("download_timeout", "yt-dlp timed out while downloading audio"))
        else if (run.exitCode != 0)
            Left(AudioFailure("download_failed", s"yt-dlp failed: ${tail(run.stderr)}"))
        else
        {
            val files =
                try
                {
                    val stream = Files.list(tempDir)
                    try stream.iterator().asScala
                        .filter(p => Files.isRegularFile(p) && !p.getFileName.toString.endsWith(".part"))
                        .toList
                        .sortBy(p => scala.util.Try(Files.getLastModifiedTime(p).toMillis).getOrElse(0L))
                    finally stream.close()
                }
                catch case _: Exception => Nil
            files.lastOption match
            {
                case Some(path) => Right(path)
                case None       => Left(AudioFailure("download_failed", "yt-dlp did not produce an audio file"))
            }
        }
    }

    /**
     *  Returns a bounded tail of process error output.
     *  @param text  Error stream text.
     *  @return      Bounded diagnostic tail.
     */
    private def tail(text: String): String =
    {
        val lines = Option(text).toList.flatMap(_.linesIterator.map(_.trim).filter(_.nonEmpty).toList)
        lines.takeRight(8).mkString(" | ").take(800)
    }
}
