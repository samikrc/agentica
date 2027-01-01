package agentica.desktop

import agentica.platform.AppDirs
import agentica.util.TokenGenerator
import java.net.{InetAddress, ServerSocket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path, Paths}
import java.time.Duration
import java.util.concurrent.TimeUnit
import scala.util.control.NonFatal

/**
 *  Resolved configuration for launching the desktop shell and its backend child.
 *
 *  @param port             Local backend port.
 *  @param token            Bearer token passed to the backend.
 *  @param url              WebView URL including the token fragment.
 *  @param uiRoot           Directory containing UI assets.
 *  @param backendJar       Fat jar to launch, when running from a packaged jar.
 *  @param classpath        Development classpath when no jar is available.
 *  @param javaExecutable   Java binary used for the backend child.
 *  @param workingDir       Working directory for the backend child.
 *  @param logFile          File receiving backend stdout/stderr.
 *  @param startupTimeoutMs Maximum time to wait for backend readiness.
 */
case class DesktopLaunchConfig(
    port: Int,
    token: String,
    url: String,
    uiRoot: Path,
    backendJar: Option[Path],
    classpath: String,
    javaExecutable: Path,
    workingDir: Path,
    logFile: Path,
    startupTimeoutMs: Long
)
{
    /**
     *  Builds the backend child arguments excluding the Java executable.
     *
     *  @return Arguments for starting [[agentica.BackendServer]].
     */
    def backendArguments: Seq[String] =
    {
        val base = Seq("-XX:+DisableAttachMechanism", "-Djava.awt.headless=true")
        backendJar match
        {
            case Some(jar) => base ++ Seq("-jar", jar.toString)
            case None      => base ++ Seq("-cp", classpath, "agentica.BackendServer")
        }
    }
}

/** Builds desktop launch configuration from environment and runtime paths. */
object DesktopLaunchConfig
{
    /** Default readiness timeout in milliseconds. */
    val DefaultStartupTimeoutMs: Long = 60000L

    /**
     *  Picks an available ephemeral local port.
     *
     *  @return Free TCP port bound to loopback.
     */
    def freePort(): Int =
    {
        val socket = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        try socket.getLocalPort
        finally socket.close()
    }

    /**
     *  Resolves desktop launch configuration from the environment.
     *
     *  @param env         Environment lookup function.
     *  @param javaHome    Java installation directory used for the child JVM.
     *  @param classpath   Current JVM classpath for development launches.
     *  @param codeSource  Location of the launcher classes or jar.
     *  @param workingDir  Launcher working directory.
     *  @param logFile     File for backend child output.
     *  @return            Resolved desktop launch configuration.
     */
    def fromEnvironment(
        env: String => Option[String] = sys.env.get,
        javaHome: Path = Paths.get(System.getProperty("java.home")),
        classpath: String = System.getProperty("java.class.path"),
        codeSource: Option[Path] = None,
        workingDir: Path = Paths.get(System.getProperty("user.dir")).toAbsolutePath.normalize(),
        logFile: Path = AppDirs.logsDir.resolve("desktop-backend.log")
    ): DesktopLaunchConfig =
    {
        val port = env("AGENTICA_PORT").flatMap(_.trim.toIntOption)
            .filter(p => p > 0 && p <= 65535)
            .getOrElse(freePort())
        val token = env("AGENTICA_TOKEN").map(_.trim).filter(_.nonEmpty).getOrElse(TokenGenerator.nextToken())
        val uiRoot = env("AGENTICA_UI_ROOT").map(path => Paths.get(path).toAbsolutePath.normalize())
            .orElse(Seq(workingDir.resolve("ui"), workingDir.resolve("..").resolve("ui"))
                .find(path => Files.isDirectory(path))
                .map(_.toAbsolutePath.normalize()))
            .getOrElse(workingDir.resolve("ui").toAbsolutePath.normalize())
        val backendJar = env("AGENTICA_BACKEND_JAR").map(path => Paths.get(path).toAbsolutePath.normalize())
            .orElse(codeSource.filter(path => path.getFileName.toString.endsWith(".jar")))
        val javaName = if (isWindows) "java.exe" else "java"
        val javaExecutable = javaHome.resolve("bin").resolve(javaName).toAbsolutePath.normalize()
        val timeout = env("AGENTICA_STARTUP_TIMEOUT_MS").flatMap(_.trim.toLongOption)
            .filter(_ > 0)
            .getOrElse(DefaultStartupTimeoutMs)
        DesktopLaunchConfig(
            port = port,
            token = token,
            url = s"http://127.0.0.1:$port/#token=$token",
            uiRoot = uiRoot,
            backendJar = backendJar,
            classpath = Option(classpath).getOrElse(""),
            javaExecutable = javaExecutable,
            workingDir = workingDir,
            logFile = logFile.toAbsolutePath.normalize(),
            startupTimeoutMs = timeout
        )
    }

    /** Returns whether the current OS is Windows. */
    private def isWindows: Boolean =
        System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
}

/**
 *  Manages the backend child process for the desktop launcher.
 *
 *  @param config  Launch configuration.
 */
class DesktopBackend(val config: DesktopLaunchConfig)
{
    private var process: Option[Process] = None
    private val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build()

    /**
     *  Starts the backend child process.
     *
     *  @return Started process.
     *  @throws IllegalStateException when the backend is already running or the jar is missing.
     */
    def start(): Process = synchronized {
        if (process.exists(_.isAlive))
            throw IllegalStateException("Agentica backend is already running")
        config.backendJar.foreach { jar =>
            if (!Files.isRegularFile(jar))
                throw IllegalStateException(s"Backend jar not found: $jar")
        }
        Files.createDirectories(config.logFile.getParent)
        val command = config.javaExecutable.toString +: config.backendArguments
        val builder = new ProcessBuilder(command*)
        builder.directory(config.workingDir.toFile)
        builder.redirectErrorStream(true)
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(config.logFile.toFile))
        val env = builder.environment()
        env.put("AGENTICA_PORT", config.port.toString)
        env.put("AGENTICA_TOKEN", config.token)
        env.put("AGENTICA_UI_ROOT", config.uiRoot.toString)
        Seq("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH", "LD_PRELOAD", "LD_LIBRARY_PATH")
            .foreach(env.remove)
        env.keySet().removeIf((name: String) => name.startsWith("DYLD_"))
        val started = builder.start()
        process = Some(started)
        started
    }

    /**
     *  Waits until the backend health endpoint responds or startup times out.
     *
     *  @return `Right(())` when ready, or `Left` with a diagnostic message.
     */
    def waitForReady(): Either[String, Unit] =
    {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.startupTimeoutMs)
        var lastError: Option[String] = None
        while (System.nanoTime() < deadline)
        {
            process match
            {
                case Some(running) if !running.isAlive =>
                    return Left(s"Backend exited during startup with code ${running.exitValue()}. See ${config.logFile}")
                case _ =>
            }
            checkHealth() match
            {
                case Right(_) => return Right(())
                case Left(error) => lastError = Some(error)
            }
            try Thread.sleep(200L)
            catch
            {
                case _: InterruptedException =>
                    Thread.currentThread().interrupt()
                    return Left("Interrupted while waiting for backend startup")
            }
        }
        Left(s"Backend did not become ready within ${config.startupTimeoutMs}ms: ${lastError.getOrElse("health check failed")}. See ${config.logFile}")
    }

    /**
     *  Stops the backend child process, terminating it if it does not exit promptly.
     *
     *  @return `true` when the backend process is no longer alive.
     */
    def stop(): Boolean = synchronized {
        process match
        {
            case None => true
            case Some(running) =>
                if (!running.isAlive)
                {
                    process = None
                    true
                }
                else
                {
                    running.destroy()
                    var stopped = waitForExit(running, 5L)
                    if (!stopped)
                    {
                        running.destroyForcibly()
                        stopped = waitForExit(running, 5L)
                    }
                    if (stopped) process = None
                    stopped
                }
        }
    }

    /**
     *  Waits for a process to exit for up to the given timeout.
     *
     *  @param running  Process to wait for.
     *  @param seconds  Maximum wait in seconds.
     *  @return         `true` when the process exited before the timeout.
     */
    private def waitForExit(running: Process, seconds: Long): Boolean =
    {
        try running.waitFor(seconds, TimeUnit.SECONDS)
        catch
        {
            case _: InterruptedException =>
                Thread.currentThread().interrupt()
                false
        }
    }

    /**
     *  Reports whether the backend child process is still running.
     *
     *  @return `true` when the child process is alive.
     */
    def isRunning: Boolean = process.exists(_.isAlive)

    /**
     *  Checks the backend health endpoint once.
     *
     *  @return `Right(())` on HTTP 200, or `Left` with the failure reason.
     */
    private def checkHealth(): Either[String, Unit] =
    {
        val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${config.port}/health"))
            .timeout(Duration.ofMillis(500))
            .GET()
            .build()
        try
        {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.discarding())
            if (response.statusCode() == 200) Right(())
            else Left(s"HTTP ${response.statusCode()}")
        }
        catch
        {
            case NonFatal(t) => Left(Option(t.getMessage).getOrElse(t.getClass.getSimpleName))
        }
    }
}
