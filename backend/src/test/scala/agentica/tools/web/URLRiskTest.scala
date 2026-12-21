package agentica.tools.web

import org.scalatest.funsuite.AnyFunSuite
import java.net.URI
import java.nio.file.{Files, Path}

/** Tests for outbound-URL exfiltration heuristics. */
class URLRiskTest extends AnyFunSuite
{
    test("workspace token scan ignores symlinks that escape the workspace") {
        val root    = Files.createTempDirectory("urlrisk-root-")
        val outside = Files.createTempDirectory("urlrisk-outside-")
        val secret  = outside.resolve("secret.txt")
        val link    = root.resolve("notes.txt")
        val token   = "workspace-secret-token"
        Files.writeString(secret, token)
        try
        {
            try Files.createSymbolicLink(link, secret)
            catch { case _: Exception => cancel("symlink creation unsupported") }

            val risk = URLRisk.assess(
                URI.create(s"https://example.com/report?q=$token"),
                Some(root)
            )
            assert(risk.isEmpty, s"symlinked outside content must not be scanned: $risk")
        }
        finally
        {
            deleteIfExists(link)
            deleteIfExists(secret)
            deleteIfExists(root)
            deleteIfExists(outside)
        }
    }

    /**
     *  Deletes a test path when it exists.
     *  @param path  Path to remove.
     */
    private def deleteIfExists(path: Path): Unit = Files.deleteIfExists(path)
}
