package agentica.desktop

import org.scalatest.funsuite.AnyFunSuite
import java.nio.file.Files
import java.nio.file.Paths

/** Unit tests for desktop launcher configuration and backend command construction. */
class DesktopLaunchConfigTest extends AnyFunSuite
{
    test("freePort returns a valid ephemeral local port") {
        val port = DesktopLaunchConfig.freePort()
        assert(port > 0 && port <= 65535)
    }

    test("environment overrides port, token, timeout, UI root, and backend jar") {
        val temp = Files.createTempDirectory("desktop-config-")
        val ui = Files.createDirectories(temp.resolve("ui"))
        val jar = temp.resolve("custom-backend.jar")
        val javaHome = temp.resolve("jdk")
        val logFile = temp.resolve("logs/desktop-backend.log")
        val env = Map(
            "AGENTICA_PORT" -> "4567",
            "AGENTICA_TOKEN" -> "fixed-token",
            "AGENTICA_STARTUP_TIMEOUT_MS" -> "1234",
            "AGENTICA_UI_ROOT" -> ui.toString,
            "AGENTICA_BACKEND_JAR" -> jar.toString
        )
        val config = DesktopLaunchConfig.fromEnvironment(
            env = env.get,
            javaHome = javaHome,
            classpath = "dev-classes",
            workingDir = temp,
            logFile = logFile
        )
        assert(config.port == 4567)
        assert(config.token == "fixed-token")
        assert(config.url == "http://127.0.0.1:4567/#token=fixed-token")
        assert(config.startupTimeoutMs == 1234L)
        assert(config.uiRoot == ui.toAbsolutePath.normalize())
        assert(config.backendJar.contains(jar.toAbsolutePath.normalize()))
        assert(config.logFile == logFile.toAbsolutePath.normalize())
        assert(config.javaExecutable.getParent == javaHome.resolve("bin").toAbsolutePath.normalize())
    }

    test("backendArguments use the fat jar when available") {
        val temp = Files.createTempDirectory("desktop-config-jar-")
        val jar = temp.resolve("agentica-backend.jar")
        val config = DesktopLaunchConfig.fromEnvironment(
            env = _ => None,
            javaHome = temp,
            classpath = "ignored",
            codeSource = Some(jar),
            workingDir = temp,
            logFile = temp.resolve("log.txt")
        )
        assert(config.backendArguments == Seq(
            "-XX:+DisableAttachMechanism",
            "-Djava.awt.headless=true",
            "-jar",
            jar.toAbsolutePath.normalize().toString
        ))
    }

    test("backendArguments fall back to the development classpath") {
        val temp = Files.createTempDirectory("desktop-config-classes-")
        val config = DesktopLaunchConfig.fromEnvironment(
            env = _ => None,
            javaHome = temp,
            classpath = "classes:libs/*",
            codeSource = None,
            workingDir = temp,
            logFile = temp.resolve("log.txt")
        )
        assert(config.backendArguments == Seq(
            "-XX:+DisableAttachMechanism",
            "-Djava.awt.headless=true",
            "-cp",
            "classes:libs/*",
            "agentica.BackendServer"
        ))
    }

    test("UI root defaults to working directory ui folder") {
        val temp = Files.createTempDirectory("desktop-config-ui-")
        val ui = Files.createDirectories(temp.resolve("ui"))
        val config = DesktopLaunchConfig.fromEnvironment(
            env = _ => None,
            javaHome = temp,
            classpath = "classes",
            workingDir = temp,
            logFile = temp.resolve("log.txt")
        )
        assert(config.uiRoot == ui.toAbsolutePath.normalize())
        assert(config.port > 0)
        assert(config.token.matches("[0-9a-f]{16}"))
    }

    test("relative backend jar environment path is normalized") {
        val temp = Files.createTempDirectory("desktop-config-relative-")
        val config = DesktopLaunchConfig.fromEnvironment(
            env = name => if (name == "AGENTICA_BACKEND_JAR") Some("custom.jar") else None,
            javaHome = temp,
            classpath = "classes",
            workingDir = temp,
            logFile = temp.resolve("log.txt")
        )
        assert(config.backendJar.contains(Paths.get("custom.jar").toAbsolutePath.normalize()))
    }
}
