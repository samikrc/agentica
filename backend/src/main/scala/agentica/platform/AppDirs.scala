package agentica.platform

import java.nio.file.{Files, Path, Paths}

/** 
 *  Resolves Agentica's OS-standard data, log, database, and settings locations.
 *  The base data directory can be overridden with `AGENTICA_DATA_DIR`.
 */
object AppDirs
{

    private val appName = "Agentica"

    /** 
     *  Returns the OS-standard application data directory for Agentica.
     *  Windows : %APPDATA%\Agentica
     *  macOS   : ~/Library/Application Support/Agentica
     *  Linux   : ~/.local/share/Agentica
     */
    val dataDir: Path =
    {
        val base = sys.env.get("AGENTICA_DATA_DIR") match
        {
            case Some(override_) => Paths.get(override_)
            case None =>
                Platform.os match
                {
                    case PlatformOS.Windows =>
                        Paths.get(sys.env.getOrElse("APPDATA", sys.props("user.home")), appName)
                    case PlatformOS.MacOS =>
                        Paths.get(sys.props("user.home"), "Library", "Application Support", appName)
                    case _ =>
                        Paths.get(sys.props("user.home"), ".local", "share", appName)
                }
        }
        try Files.createDirectories(base)
        catch
        {
            // On WSL2, the path may exist as a symlink to a directory; createDirectories
            // throws FileAlreadyExistsException in that case. Treat it as success if the
            // resolved path is an existing directory.
            case ex: java.nio.file.FileAlreadyExistsException =>
                if (!Files.isDirectory(base))
                    throw ex
        }
        base
    }

    /** Absolute path to the application SQLite database file. */
    val dbPath: Path  = dataDir.resolve("agentica.db")

    /** Absolute path to the JSON settings file. */
    val settingsPath: Path = dataDir.resolve("settings.json")

    /** Directory containing Agentica log files. */
    val logsDir: Path = Files.createDirectories(dataDir.resolve("logs"))

    /** Directory where locally-cached model artifacts (ONNX graphs, tokenizers) live. */
    val modelsDir: Path = Files.createDirectories(dataDir.resolve("models"))

    /** Directory where Agentica-managed executable tools (whisper-cli, ffmpeg, yt-dlp) live. */
    val toolsDir: Path = Files.createDirectories(dataDir.resolve("tools"))

    /** Default backend log file path. */
    val logFile: Path = logsDir.resolve("agentica.log")

    /**
     *  Returns the OS-standard application state directory for Agentica.
     *  This is intended for logs, evaluation history, and other runtime state
     *  that should persist across reboots but is not user data.
     *
     *  Windows : %APPDATA%\Agentica\state
     *  macOS   : ~/Library/Application Support/Agentica/state
     *  Linux   : ~/.local/state/Agentica
     */
    val stateDir: Path =
    {
        val base = sys.env.get("AGENTICA_STATE_DIR") match
        {
            case Some(override_) => Paths.get(override_)
            case None =>
                Platform.os match
                {
                    case PlatformOS.Windows =>
                        Paths.get(sys.env.getOrElse("APPDATA", sys.props("user.home")), appName, "state")
                    case PlatformOS.MacOS =>
                        Paths.get(sys.props("user.home"), "Library", "Application Support", appName, "state")
                    case _ =>
                        Paths.get(sys.props("user.home"), ".local", "state", appName)
                }
        }
        try Files.createDirectories(base)
        catch
        {
            case ex: java.nio.file.FileAlreadyExistsException =>
                if (!Files.isDirectory(base))
                    throw ex
        }
        base
    }

    /** Directory where evaluation runs and their artifacts are persisted. */
    val evalsDir: Path = Files.createDirectories(stateDir.resolve("evals"))

    /** Directory holding Agentica-owned temporary session workspaces. */
    val ephemeralWorkspacesDir: Path =
    {
        val path = sys.env.get("AGENTICA_EPHEMERAL_WORKSPACES_DIR")
            .map(Paths.get(_))
            .getOrElse(stateDir.resolve("ephemeral-workspaces"))
        Files.createDirectories(path)
        path
    }

    /** Directory containing user-installed Agent Skills. */
    val skillsDir: Path =
    {
        val path = sys.env.get("AGENTICA_SKILLS_DIR")
            .map(Paths.get(_))
            .getOrElse(dataDir.resolve("skills"))
        Files.createDirectories(path)
        path
    }
}
