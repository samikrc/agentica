package agentica.audio

import java.io.{BufferedReader, InputStreamReader}
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 *  Captured result of one external process execution.
 *  @param exitCode   Process exit code, or `-1` when timed out/cancelled.
 *  @param stdout     Captured standard output.
 *  @param stderr     Captured standard error.
 *  @param timedOut   Whether the process exceeded its timeout.
 *  @param cancelled  Whether execution was cancelled via the flag.
 */
case class AudioProcessOutput(
    exitCode:  Int,
    stdout:    String,
    stderr:    String,
    timedOut:  Boolean,
    cancelled: Boolean
)

/** Runs external audio tools without a shell, with bounded output and timeout support. */
object AudioProcessRunner
{
    /**
     *  Runs one process and waits for completion or timeout/cancellation.
     *  @param command       Executable and arguments.
     *  @param timeoutSeconds Maximum wait time in seconds.
     *  @param cancelFlag    Cancellation flag checked while waiting.
     *  @param maxOutputChars Maximum retained characters per stream.
     *  @param onStderrLine  Optional callback invoked for each stderr line.
     *  @param onStdoutLine  Optional callback invoked for each stdout line.
     *  @return              Captured process output and termination status.
     */
    def run(
        command:        Seq[String],
        timeoutSeconds: Long = 300L,
        cancelFlag:     AtomicBoolean = new AtomicBoolean(false),
        maxOutputChars: Int = 200000,
        onStderrLine:   String => Unit = _ => (),
        onStdoutLine:   String => Unit = _ => ()
    ): AudioProcessOutput =
    {
        val process = ProcessBuilder(command*).start()
        val stdout  = new StringBuilder()
        val stderr  = new StringBuilder()

        val outThread = Thread.ofVirtual().start(() => drain(process.getInputStream, stdout, onStdoutLine, maxOutputChars))
        val errThread = Thread.ofVirtual().start(() => drain(process.getErrorStream, stderr, onStderrLine, maxOutputChars))

        val deadline  = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        var finished  = false
        var timedOut  = false
        var cancelled = false
        while (!finished)
        {
            if (process.waitFor(100L, TimeUnit.MILLISECONDS)) finished = true
            else if (cancelFlag.get())
            {
                cancelled = true
                process.destroyForcibly()
                finished = true
            }
            else if (System.nanoTime() >= deadline)
            {
                timedOut = true
                process.destroyForcibly()
                finished = true
            }
        }
        if (!process.waitFor(2L, TimeUnit.SECONDS)) process.destroyForcibly()
        outThread.join(2000L)
        errThread.join(2000L)
        val exitCode = if (timedOut || cancelled) -1 else process.exitValue()
        AudioProcessOutput(exitCode, stdout.toString(), stderr.toString(), timedOut, cancelled)
    }

    /**
     *  Reads a stream line-by-line into a bounded buffer.
     *  @param stream  Process stream.
     *  @param buffer  Destination string builder.
     *  @param onLine  Optional line callback.
     *  @param max     Maximum retained characters.
     */
    private def drain(
        stream: java.io.InputStream,
        buffer: StringBuilder,
        onLine: String => Unit,
        max:    Int
    ): Unit =
    {
        val reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))
        try
        {
            var line = reader.readLine()
            while (line != null)
            {
                onLine(line)
                if (buffer.length < max)
                {
                    val remaining = max - buffer.length
                    if (line.length <= remaining) buffer.append(line).append('\n')
                    else buffer.append(line.substring(0, remaining))
                }
                line = reader.readLine()
            }
        }
        catch
        {
            case _: Exception => ()
        }
        finally
        {
            try reader.close() catch case _: Exception => ()
        }
    }
}
