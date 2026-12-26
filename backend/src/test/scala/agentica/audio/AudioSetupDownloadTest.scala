package agentica.audio

import agentica.setup.SetupProgress
import agentica.util.{FileDownloadManager, FileDownloadRequest}
import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import org.scalatest.funsuite.AnyFunSuite
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.collection.mutable.ListBuffer

class AudioSetupDownloadTest extends AnyFunSuite
{
    /** Small local HTTP server used to test downloads. */
    private class LocalServer
    {
        private val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        private var started = false

        /** Registers a byte response for a path. */
        def route(path: String, bytes: Array[Byte]): Unit =
        {
            server.createContext(path, new HttpHandler {
                override def handle(exchange: HttpExchange): Unit =
                {
                    exchange.sendResponseHeaders(200, bytes.length.toLong)
                    val out = exchange.getResponseBody
                    try out.write(bytes) finally out.close()
                }
            })
        }

        /** Starts the server and returns its base URL. */
        def start(): String =
        {
            server.start()
            started = true
            s"http://127.0.0.1:${server.getAddress.getPort}"
        }

        /** Stops the server if running. */
        def stop(): Unit =
        {
            if (started) server.stop(0)
        }
    }

    /** Computes the lowercase SHA-256 hex digest of bytes. */
    private def sha256(bytes: Array[Byte]): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

    /** Builds a zip archive from name/bytes entries. */
    private def zip(entries: List[(String, Array[Byte])]): Array[Byte] =
    {
        val out = new ByteArrayOutputStream()
        val zip = new ZipOutputStream(out)
        try
        {
            entries.foreach { case (name, bytes) =>
                zip.putNextEntry(new ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        finally zip.close()
        out.toByteArray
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

    test("downloads and verifies a file with progress updates") {
        val bytes = "hello audio artifact".getBytes(StandardCharsets.UTF_8)
        val server = new LocalServer
        val dataDir = Files.createTempDirectory("agentica-download-")
        try
        {
            server.route("/tool.bin", bytes)
            val base = server.start()
            val item = AudioDownloadItem(
                id = "tool", component = "ffmpeg", label = "Test tool",
                url = s"$base/tool.bin", fileName = "tool.bin",
                sizeBytes = bytes.length.toLong, sha256 = sha256(bytes),
                archive = false, destination = "tools/test", version = "test"
            )
            val plan = AudioSetupPlan("test", Nil, List(item), Nil, bytes.length.toLong, dataDir.toString)
            val progress = ListBuffer.empty[SetupProgress]
            val result = AudioSetupJobManager.downloadPlan(plan, "req", new AtomicBoolean(false), progress += _, dataDir)
            assert(result.isRight)
            val target = dataDir.resolve("tools/test/tool.bin")
            assert(Files.isRegularFile(target))
            assert(Files.readAllBytes(target).sameElements(bytes))
            assert(progress.exists(_.status == "done"))
        }
        finally
        {
            server.stop()
            deleteTree(dataDir)
        }
    }

    test("checksum mismatch removes partial download") {
        val bytes = "wrong bytes".getBytes(StandardCharsets.UTF_8)
        val server = new LocalServer
        val dataDir = Files.createTempDirectory("agentica-download-bad-")
        try
        {
            server.route("/bad.bin", bytes)
            val base = server.start()
            val item = AudioDownloadItem(
                id = "bad", component = "ffmpeg", label = "Bad tool",
                url = s"$base/bad.bin", fileName = "bad.bin",
                sizeBytes = bytes.length.toLong, sha256 = "0" * 64,
                archive = false, destination = "tools/test", version = "test"
            )
            val plan = AudioSetupPlan("test", Nil, List(item), Nil, bytes.length.toLong, dataDir.toString)
            val result = AudioSetupJobManager.downloadPlan(plan, "req", new AtomicBoolean(false), _ => (), dataDir)
            assert(result.left.exists(_.code == "checksum_mismatch"))
            assert(!Files.exists(dataDir.resolve("tools/test/bad.bin")))
            assert(!Files.exists(dataDir.resolve("tools/test/bad.bin.part")))
        }
        finally
        {
            server.stop()
            deleteTree(dataDir)
        }
    }

    test("extracts zip archives and rejects path traversal") {
        val goodZip = zip(List("bin/tool.txt" -> "ok".getBytes(StandardCharsets.UTF_8)))
        val badZip = zip(List("../escape.txt" -> "bad".getBytes(StandardCharsets.UTF_8)))
        val server = new LocalServer
        val dataDir = Files.createTempDirectory("agentica-download-zip-")
        try
        {
            server.route("/good.zip", goodZip)
            server.route("/bad.zip", badZip)
            val base = server.start()
            val good = AudioDownloadItem(
                id = "good", component = "whisper-cli", label = "Good zip",
                url = s"$base/good.zip", fileName = "good.zip",
                sizeBytes = goodZip.length.toLong, sha256 = sha256(goodZip),
                archive = true, destination = "tools/good", version = "1"
            )
            val goodPlan = AudioSetupPlan("test", Nil, List(good), Nil, goodZip.length.toLong, dataDir.toString)
            assert(AudioSetupJobManager.downloadPlan(goodPlan, "req", new AtomicBoolean(false), _ => (), dataDir).isRight)
            assert(Files.isRegularFile(dataDir.resolve("tools/good/bin/tool.txt")))

            val bad = good.copy(id = "bad", label = "Bad zip", url = s"$base/bad.zip",
                fileName = "bad.zip", sizeBytes = badZip.length.toLong, sha256 = sha256(badZip),
                destination = "tools/bad")
            val badPlan = AudioSetupPlan("test", Nil, List(bad), Nil, badZip.length.toLong, dataDir.toString)
            val result = AudioSetupJobManager.downloadPlan(badPlan, "req", new AtomicBoolean(false), _ => (), dataDir)
            assert(result.left.exists(_.code == "invalid_archive"))
            assert(!Files.exists(dataDir.resolve("tools/escape.txt")))
        }
        finally
        {
            server.stop()
            deleteTree(dataDir)
        }
    }

    test("oversized response is rejected without leaving partial files") {
        val bytes = new Array[Byte](2048)
        val server = new LocalServer
        val dataDir = Files.createTempDirectory("agentica-download-oversized-")
        try
        {
            server.route("/big.bin", bytes)
            val base = server.start()
            val targetDir = dataDir.resolve("tools/oversized")
            val request = FileDownloadRequest(
                id = "big", label = "Oversized", url = s"$base/big.bin",
                fileName = "big.bin", sizeBytes = 10L, sha256 = "0" * 64,
                archive = false, destinationDir = targetDir
            )
            val result = new FileDownloadManager().download(request, new AtomicBoolean(false), _ => ())
            assert(result.left.exists(_.code == "size_mismatch"))
            assert(!Files.exists(targetDir.resolve("big.bin")))
            assert(!Files.exists(targetDir.resolve("big.bin.part")))
        }
        finally
        {
            server.stop()
            deleteTree(dataDir)
        }
    }

    test("archive download returns the extraction directory") {
        val goodZip = zip(List("bin/tool.txt" -> "ok".getBytes(StandardCharsets.UTF_8)))
        val server = new LocalServer
        val dataDir = Files.createTempDirectory("agentica-download-archive-return-")
        try
        {
            server.route("/tool.zip", goodZip)
            val base = server.start()
            val targetDir = dataDir.resolve("tools/archive")
            val request = FileDownloadRequest(
                id = "archive", label = "Archive", url = s"$base/tool.zip",
                fileName = "tool.zip", sizeBytes = goodZip.length.toLong, sha256 = sha256(goodZip),
                archive = true, destinationDir = targetDir, executable = false
            )
            val result = new FileDownloadManager().download(request, new AtomicBoolean(false), _ => ())
            assert(result == Right(targetDir.toAbsolutePath.normalize()))
            assert(Files.isRegularFile(targetDir.resolve("bin/tool.txt")))
            assert(!Files.exists(targetDir.resolve("tool.zip")))
        }
        finally
        {
            server.stop()
            deleteTree(dataDir)
        }
    }
}
