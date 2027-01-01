package agentica.observability

import agentica.platform.AppDirs
import java.io.{FileWriter, PrintWriter}
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import ujson.Obj

/**
 *  Structured JSON-lines logger.
 *  Thread-safe; rotates log file when it exceeds maxBytes.
 *  Output: one JSON object per line with at minimum {ts, level, traceId, msg}.
 */
object TraceLogger
{

    private val lock     = ReentrantLock()
    private val maxBytes = 10L * 1024 * 1024  // 10 MB rotation threshold
    private var writer: PrintWriter = openWriter()

    /**
     *  In-process observer of emitted events, keyed arguments as `(traceId, msg, extra)`.
     *  Eval harnesses use it to join execution-level detail (e.g. search pass
     *  counts) with model-visible tool outputs without parsing the log file.
     *  Invoked under the emitter lock, so per-trace ordering is preserved; a
     *  listener must never log itself or it deadlocks.
     */
    @volatile private var listener: Option[(String, String, Map[String, String]) => Unit] = None

    /**
     *  Installs or clears the in-process event listener.
     *  @param l  Listener callback, or `None` to detach.
     */
    def setListener(l: Option[(String, String, Map[String, String]) => Unit]): Unit =
    {
        listener = l
    }

    /**
     *  Opens (or re-opens) the log file in append mode and returns a flushing [[PrintWriter]].
     */
    private def openWriter(): PrintWriter =
    {
        PrintWriter(FileWriter(AppDirs.logFile.toFile, true), true)
    }

    /**
     *  Rotates the active log file: closes the current writer, archives the file with a
     *  millisecond timestamp suffix, then opens a fresh writer on the canonical log path.
     */
    private def rotate(): Unit =
    {
        writer.close()
        val archive = AppDirs.logsDir.resolve(s"agentica-${Instant.now().toEpochMilli}.log")
        Files.move(AppDirs.logFile, archive)
        writer = openWriter()
    }

    /**
     *  Formats and writes a single JSON-lines log record, rotating the file first if necessary.
     *  Acquires [[lock]] for the duration; safe to call from any thread.
     *  @param level    Log level string: "INFO", "WARN", or "ERROR".
     *  @param traceId  Trace identifier associated with the event.
     *  @param msg      Event name or free-form message.
     *  @param extra    Additional string fields merged into the JSON object.
     */
    private def emit(level: String, traceId: String, msg: String, extra: Map[String, String] = Map.empty, logToStdErr: Boolean = false): Unit =
    {
        lock.lock()
        try
        {
            if (AppDirs.logFile.toFile.exists() && AppDirs.logFile.toFile.length() > maxBytes) rotate()
            val obj = ujson.Obj(
                "ts"      -> Instant.now().toString,
                "level"   -> level,
                "traceId" -> traceId,
                "msg"     -> msg
            )
            extra.foreach { case (k, v) => obj(k) = Option(v).getOrElse("null") }
            val line = obj.render()
            writer.println(line)
            if (logToStdErr)
                System.err.println(line)
            listener.foreach(l => l(traceId, msg, extra))
        }
        finally
        {
            lock.unlock()
        }
    }

    /**
     *  Emits an informational structured log line.
     *  @param traceId  Trace identifier associated with the event.
     *  @param msg      Event name or message.
     *  @param extra    Additional string fields to include in the JSON line.
     */
    def info(traceId: String, msg: String, extra: Map[String, String] = Map.empty): Unit =
    {
        emit("INFO", traceId, msg, extra)
    }

    /**
     *  Emits an informational structured log line to both the log file and stderr.
     *
     *  @param traceId  Trace identifier associated with the event.
     *  @param msg      Event name or message.
     *  @param extra    Additional string fields to include in the JSON line.
     */
    def infoToStdErr(traceId: String, msg: String, extra: Map[String, String] = Map.empty): Unit =
    {
        emit("INFO", traceId, msg, extra, logToStdErr = true)
    }

    /**
     *  Emits a warning structured log line.
     *  @param traceId  Trace identifier associated with the event.
     *  @param msg      Event name or message.
     *  @param extra    Additional string fields to include in the JSON line.
     */
    def warn(traceId: String, msg: String, extra: Map[String, String] = Map.empty): Unit =
    {
        emit("WARN", traceId, msg, extra)
    }

    /**
     *  Emits a warning structured log line to both the log file and stderr.
     *
     *  @param traceId  Trace identifier associated with the event.
     *  @param msg      Event name or message.
     *  @param extra    Additional string fields to include in the JSON line.
     */
    def warnToStdErr(traceId: String, msg: String, extra: Map[String, String] = Map.empty): Unit =
    {
        emit("WARN", traceId, msg, extra, logToStdErr = true)
    }

    /**
     *  Emits an error structured log line.
     *  @param traceId  Trace identifier associated with the event.
     *  @param msg      Event name or message.
     *  @param extra    Additional string fields to include in the JSON line.
     */
    def error(traceId: String, msg: String, extra: Map[String, String] = Map.empty): Unit =
    {
        emit("ERROR", traceId, msg, extra)
    }

    /**
     *  Emits a debug structured log line.
     *  @param traceId  Trace identifier associated with the event.
     *  @param msg      Event name or message.
     *  @param extra    Additional string fields to include in the JSON line.
     */
    def debug(traceId: String, msg: String, extra: Map[String, String] = Map.empty): Unit =
    {
        emit("DEBUG", traceId, msg, extra, logToStdErr = true)
    }

    /**
     *  Formats a throwable as a compact single-line summary for structured logging:
     *  the exception type and message of every element in the cause chain, followed
     *  by the leading stack frames of the outermost throwable. Class-initialization
     *  failures (`ExceptionInInitializerError`, `NoClassDefFoundError`) are only
     *  diagnosable from the originating cause, which `getMessage` alone discards.
     *  @param t         Throwable to summarize.
     *  @param maxFrames Maximum number of leading stack frames included.
     *  @return Single-line `type: message <- cause… | at frame <- frame…` summary.
     */
    def throwableSummary(t: Throwable, maxFrames: Int = 10): String =
    {
        val chain = Iterator.iterate(Option(t))(_.flatMap(x => Option(x.getCause)))
            .takeWhile(_.isDefined).flatten.take(10)
            .map(x => s"${x.getClass.getName}: ${Option(x.getMessage).getOrElse("")}")
            .mkString(" <- ")
        val frames = t.getStackTrace.take(maxFrames).map(f =>
            s"${f.getClassName}.${f.getMethodName}(${f.getFileName}:${f.getLineNumber})").mkString(" at ", " <- ", "")
        chain + " |" + frames
    }
}
