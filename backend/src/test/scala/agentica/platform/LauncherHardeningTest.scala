package agentica.platform

import org.scalatest.funsuite.AnyFunSuite
import java.nio.file.{Files, Path, Paths}
import java.nio.file.attribute.PosixFilePermissions
import scala.jdk.CollectionConverters.*

/** Tests for production launcher JVM environment sanitization. */
class LauncherHardeningTest extends AnyFunSuite
{
    /**
     *  Resolves the repository root from the Maven test working directory.
     *
     *  @return  Repository root path.
     */
    private def repoRoot(): Path =
    {
        val cwd = Paths.get(System.getProperty("user.dir")).toAbsolutePath.normalize()
        if (Files.exists(cwd.resolve("launch.sh"))) cwd else cwd.getParent
    }

    test("launch scripts clear JVM-control variables and disable attach") {
        val root = repoRoot()
        val sh   = Files.readString(root.resolve("launch.sh"))
        val bat  = Files.readString(root.resolve("launch.bat"))
        val cmd  = Files.readString(root.resolve("launch.command"))
        List("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH", "LD_PRELOAD", "LD_LIBRARY_PATH", "DYLD_")
            .foreach(name => assert(sh.contains(name), s"launch.sh must sanitize $name"))
        assert(sh.contains("-XX:+DisableAttachMechanism"))
        assert(!sh.contains(" -jar \"$JAR\" \"$@\""), "launcher must not forward user-supplied JVM arguments")

        List("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH", "LD_PRELOAD", "LD_LIBRARY_PATH", "DYLD_")
            .foreach(name => assert(bat.contains(name), s"launch.bat must sanitize $name"))
        assert(bat.contains("-XX:+DisableAttachMechanism"))
        assert(bat.contains("agentica.DesktopLauncher"))

        List("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH", "LD_PRELOAD", "LD_LIBRARY_PATH", "DYLD_")
            .foreach(name => assert(cmd.contains(name), s"launch.command must sanitize $name"))
        assert(cmd.contains("-XX:+DisableAttachMechanism"))
        assert(cmd.contains("agentica.DesktopLauncher"))
    }

    test("launch.sh strips inherited JVM-control variables before exec") {
        val root = repoRoot()
        if (!System.getProperty("os.name").toLowerCase.contains("win"))
        {
            val temp = Files.createTempDirectory("launcher-hardening-")
            val script = temp.resolve("launch.sh")
            Files.copy(root.resolve("launch.sh"), script)
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
            val jar = temp.resolve("backend/target/agentica-backend-1.0-SNAPSHOT.jar")
            Files.createDirectories(jar.getParent)
            Files.writeString(jar, "stub")
            Files.createDirectories(temp.resolve("ui"))
            val bin = temp.resolve("bin")
            Files.createDirectories(bin)
            val stubJava = bin.resolve("java")
            Files.writeString(stubJava, """#!/usr/bin/env bash
                |echo "ARGS:$*"
                |echo "JAVA_TOOL_OPTIONS=${JAVA_TOOL_OPTIONS-unset}"
                |echo "JDK_JAVA_OPTIONS=${JDK_JAVA_OPTIONS-unset}"
                |echo "CLASSPATH=${CLASSPATH-unset}"
                |echo "LD_PRELOAD=${LD_PRELOAD-unset}"
                |""".stripMargin)
            Files.setPosixFilePermissions(stubJava, PosixFilePermissions.fromString("rwx------"))
            val pb = new ProcessBuilder(script.toString)
            val env = pb.environment()
            env.put("PATH", s"$bin:${env.getOrDefault("PATH", "")}")
            env.put("JAVA_TOOL_OPTIONS", "-javaagent:/tmp/evil.jar")
            env.put("_JAVA_OPTIONS", "-Xmx1m")
            env.put("JDK_JAVA_OPTIONS", "-Dfoo=bar")
            env.put("CLASSPATH", "/tmp/evil.jar")
            env.put("LD_PRELOAD", "/tmp/evil.so")
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val output = new String(proc.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
            assert(proc.waitFor() == 0, s"launch.sh failed:\n$output")
            assert(output.contains("ARGS:-XX:+DisableAttachMechanism -Djava.awt.headless=true -jar"), output)
            assert(output.contains("JAVA_TOOL_OPTIONS=unset"), output)
            assert(output.contains("JDK_JAVA_OPTIONS=unset"), output)
            assert(output.contains("CLASSPATH=unset"), output)
            assert(output.contains("LD_PRELOAD=unset"), output)
        }
    }
}
