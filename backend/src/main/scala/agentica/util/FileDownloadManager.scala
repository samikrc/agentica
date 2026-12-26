package agentica.util

import agentica.platform.{Platform, PlatformOS}
import java.io.InputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{AtomicMoveNotSupportedException, Files, Path, StandardCopyOption, StandardOpenOption}
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.{CancellationException, ExecutionException, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import scala.jdk.CollectionConverters.*

/**
 *  One generic file download request.
 *  @param id              Stable item identifier.
 *  @param label           Human-readable label.
 *  @param url             Pinned download URL.
 *  @param fileName        Destination file name.
 *  @param sizeBytes       Expected file size in bytes.
 *  @param sha256          Expected SHA-256 hex digest.
 *  @param archive         Whether the downloaded file is a zip archive to extract.
 *  @param destinationDir  Destination directory.
 *  @param executable      Whether the downloaded/extracted file(s) should be marked executable on POSIX.
 */
case class FileDownloadRequest(
    id:             String,
    label:          String,
    url:            String,
    fileName:       String,
    sizeBytes:      Long,
    sha256:         String,
    archive:        Boolean = false,
    destinationDir: Path,
    executable:     Boolean = false
)

/**
 *  Progress update for a generic file download.
 *  @param id              Item identifier.
 *  @param label           Human-readable label.
 *  @param downloadedBytes Bytes downloaded so far.
 *  @param totalBytes      Expected item size.
 *  @param status          `downloading`, `verifying`, `extracting`, `done`, or `failed`.
 *  @param message         Optional status message.
 */
case class FileDownloadProgress(
    id:              String,
    label:           String,
    downloadedBytes: Long,
    totalBytes:      Long,
    status:          String,
    message:         String = ""
)

/**
 *  Structured generic download failure.
 *  @param code     Stable error code.
 *  @param message  Human-readable failure message.
 */
case class FileDownloadFailure(code: String, message: String)

/**
 *  Generic streaming file download manager with size/SHA-256 verification and
 *  optional zip extraction.
 *  @param httpClient  HTTP client used for downloads.
 */
class FileDownloadManager(
    val httpClient: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(30))
        .build()
)
{
    /**
     *  Downloads and verifies a batch of requests sequentially.
     *  @param requests    Requests to download.
     *  @param cancelFlag  Cancellation flag checked during downloads.
     *  @param onProgress  Callback receiving per-item progress updates.
     *  @return            Success or the first structured failure.
     */
    def downloadAll(
        requests:   Seq[FileDownloadRequest],
        cancelFlag: AtomicBoolean,
        onProgress: FileDownloadProgress => Unit
    ): Either[FileDownloadFailure, Unit] =
    {
        if (requests.isEmpty) Right(())
        else
        {
            FileDownloadManager.lock.synchronized {
                val iterator = requests.iterator
                var failure: Option[FileDownloadFailure] = None
                while (iterator.hasNext && failure.isEmpty)
                {
                    if (cancelFlag.get())
                        failure = Some(FileDownloadFailure("cancelled", "Download was cancelled"))
                    else
                        download(iterator.next(), cancelFlag, onProgress) match
                        {
                            case Left(error) => failure = Some(error)
                            case Right(_)    => ()
                        }
                }
                failure.toLeft(())
            }
        }
    }

    /**
     *  Downloads, verifies, and optionally extracts one file.
     *  @param request     Download request.
     *  @param cancelFlag  Cancellation flag.
     *  @param onProgress  Progress callback.
     *  @return            Downloaded file, extraction destination directory, or failure.
     */
    def download(
        request:    FileDownloadRequest,
        cancelFlag: AtomicBoolean,
        onProgress: FileDownloadProgress => Unit
    ): Either[FileDownloadFailure, Path] =
    {
        val baseDir = request.destinationDir.toAbsolutePath.normalize()
        val finalFile = baseDir.resolve(request.fileName).normalize()
        if (!finalFile.startsWith(baseDir))
            return Left(FileDownloadFailure("invalid_destination", s"Invalid download destination: ${request.fileName}"))
        try
        {
            Files.createDirectories(baseDir)
            if (request.sizeBytes > usableSpace(baseDir))
                return Left(FileDownloadFailure("insufficient_disk_space",
                    s"Not enough disk space for ${request.label} (${request.sizeBytes} bytes required)"))
            if (cancelFlag.get())
                return Left(FileDownloadFailure("cancelled", "Download was cancelled"))
            val partFile = baseDir.resolve(request.fileName + ".part")
            val httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(request.url))
                .timeout(Duration.ofHours(2))
                .header("User-Agent", "Agentica-FileDownload")
                .GET()
                .build()
            onProgress(FileDownloadProgress(request.id, request.label, 0L, request.sizeBytes, "downloading"))
            val response = sendCancellable(httpRequest, request.label, cancelFlag) match
            {
                case Left(error)   => return Left(error)
                case Right(value)  => value
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300)
            {
                response.body().close()
                return Left(FileDownloadFailure("download_failed",
                    s"Download failed with HTTP ${response.statusCode()} for ${request.label}"))
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReported = 0L
            var cancelledDuringStream = false
            var sizeExceeded = false
            val input = response.body()
            try
            {
                val out = Files.newOutputStream(partFile, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
                try
                {
                    val buffer = new Array[Byte](64 * 1024)
                    var read = input.read(buffer)
                    while (read >= 0 && !cancelledDuringStream && !sizeExceeded)
                    {
                        if (cancelFlag.get()) cancelledDuringStream = true
                        else if (read > 0)
                        {
                            if (downloaded + read > request.sizeBytes) sizeExceeded = true
                            else
                            {
                                out.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                downloaded += read
                                if (downloaded - lastReported >= 512 * 1024 || downloaded == request.sizeBytes)
                                {
                                    lastReported = downloaded
                                    onProgress(FileDownloadProgress(request.id, request.label, downloaded, request.sizeBytes, "downloading"))
                                }
                            }
                        }
                        if (!cancelledDuringStream && !sizeExceeded) read = input.read(buffer)
                    }
                }
                finally out.close()
            }
            finally input.close()

            if (cancelledDuringStream)
            {
                Files.deleteIfExists(partFile)
                return Left(FileDownloadFailure("cancelled", "Download was cancelled"))
            }
            if (sizeExceeded)
            {
                Files.deleteIfExists(partFile)
                return Left(FileDownloadFailure("size_mismatch",
                    s"Download for ${request.label} exceeded expected size ${request.sizeBytes}"))
            }

            onProgress(FileDownloadProgress(request.id, request.label, downloaded, request.sizeBytes, "verifying"))
            if (downloaded != request.sizeBytes)
            {
                Files.deleteIfExists(partFile)
                return Left(FileDownloadFailure("size_mismatch",
                    s"Downloaded size mismatch for ${request.label}: expected ${request.sizeBytes}, got $downloaded"))
            }
            val actualHash = digest.digest().map(b => f"${b & 0xff}%02x").mkString
            if (!actualHash.equalsIgnoreCase(request.sha256))
            {
                Files.deleteIfExists(partFile)
                return Left(FileDownloadFailure("checksum_mismatch", s"Checksum verification failed for ${request.label}"))
            }
            try Files.move(partFile, finalFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            catch
            {
                case _: AtomicMoveNotSupportedException =>
                    Files.move(partFile, finalFile, StandardCopyOption.REPLACE_EXISTING)
            }
            if (request.archive)
            {
                onProgress(FileDownloadProgress(request.id, request.label, downloaded, request.sizeBytes, "extracting"))
                extractZip(finalFile, baseDir, request.executable) match
                {
                    case Left(error) =>
                        Files.deleteIfExists(finalFile)
                        Left(error)
                    case Right(_) =>
                        Files.deleteIfExists(finalFile)
                        onProgress(FileDownloadProgress(request.id, request.label, downloaded, request.sizeBytes, "done"))
                        Right(baseDir)
                }
            }
            else
            {
                if (request.executable) makeExecutable(finalFile)
                onProgress(FileDownloadProgress(request.id, request.label, downloaded, request.sizeBytes, "done"))
                Right(finalFile)
            }
        }
        catch
        {
            case _: InterruptedException =>
                Thread.currentThread().interrupt()
                Files.deleteIfExists(baseDir.resolve(request.fileName + ".part"))
                Left(FileDownloadFailure("cancelled", "Download was interrupted"))
            case ex: Exception =>
                Files.deleteIfExists(baseDir.resolve(request.fileName + ".part"))
                Left(FileDownloadFailure("download_failed",
                    s"Failed to download ${request.label}: ${Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)}"))
        }
    }

    /**
     *  Sends a GET request while polling the cancellation flag, so a stalled
     *  server cannot block cancellation for the full request timeout.
     *  @param httpRequest  Prepared HTTP request.
     *  @param label        Human-readable item label for failure messages.
     *  @param cancelFlag   Cancellation flag.
     *  @return             Response when received, or a structured failure.
     */
    private def sendCancellable(
        httpRequest: HttpRequest,
        label:       String,
        cancelFlag:  AtomicBoolean
    ): Either[FileDownloadFailure, HttpResponse[InputStream]] =
    {
        val future = httpClient.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofInputStream())
        try
        {
            var response = Option.empty[HttpResponse[InputStream]]
            while (response.isEmpty)
            {
                if (cancelFlag.get())
                {
                    future.cancel(true)
                    return Left(FileDownloadFailure("cancelled", "Download was cancelled"))
                }
                try response = Some(future.get(200L, TimeUnit.MILLISECONDS))
                catch case _: TimeoutException => ()
            }
            Right(response.get)
        }
        catch
        {
            case _: InterruptedException =>
                future.cancel(true)
                Thread.currentThread().interrupt()
                Left(FileDownloadFailure("cancelled", "Download was interrupted"))
            case _: CancellationException =>
                Left(FileDownloadFailure("cancelled", "Download was cancelled"))
            case ex: ExecutionException =>
                val cause = Option(ex.getCause).getOrElse(ex)
                Left(FileDownloadFailure("download_failed",
                    s"Failed to download $label: ${Option(cause.getMessage).getOrElse(cause.getClass.getSimpleName)}"))
        }
    }

    /**
     *  Extracts a zip archive under a destination directory with path-traversal protection.
     *  @param archive     Zip file.
     *  @param destination Destination directory.
     *  @param executable  Whether extracted files should be marked executable on POSIX.
     *  @return            Success or failure.
     */
    private def extractZip(archive: Path, destination: Path, executable: Boolean): Either[FileDownloadFailure, Unit] =
    {
        val root = destination.toAbsolutePath.normalize()
        val created = scala.collection.mutable.ListBuffer.empty[Path]
        var zip: ZipInputStream = null
        try
        {
            zip = new ZipInputStream(Files.newInputStream(archive))
            var entry = zip.getNextEntry
            while (entry != null)
            {
                val resolved = root.resolve(entry.getName).normalize()
                if (!resolved.startsWith(root))
                {
                    cleanupExtracted(created.toList)
                    return Left(FileDownloadFailure("invalid_archive", s"Archive entry escapes destination: ${entry.getName}"))
                }
                if (entry.isDirectory) Files.createDirectories(resolved)
                else
                {
                    Option(resolved.getParent).foreach(Files.createDirectories(_))
                    created += resolved
                    val out = Files.newOutputStream(resolved, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
                    try zip.transferTo(out) finally out.close()
                    if (executable && Platform.os != PlatformOS.Windows) resolved.toFile.setExecutable(true)
                }
                zip.closeEntry()
                entry = zip.getNextEntry
            }
            Right(())
        }
        catch
        {
            case ex: Exception =>
                cleanupExtracted(created.toList)
                Left(FileDownloadFailure("extract_failed",
                    s"Failed to extract ${archive.getFileName}: ${Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)}"))
        }
        finally
        {
            if (zip != null) try zip.close() catch case _: Exception => ()
        }
    }

    /**
     *  Removes files extracted from a failed archive in reverse order.
     *  @param paths  Extracted file paths.
     */
    private def cleanupExtracted(paths: List[Path]): Unit =
        paths.reverse.foreach { path =>
            try Files.deleteIfExists(path) catch case _: Exception => ()
        }

    /** Marks a file executable on POSIX platforms. */
    private def makeExecutable(file: Path): Unit =
        if (Platform.os != PlatformOS.Windows) file.toFile.setExecutable(true, false)

    /** Returns usable bytes in a destination filesystem. */
    private def usableSpace(directory: Path): Long =
        try Files.getFileStore(directory).getUsableSpace()
        catch case _: Exception => Long.MaxValue
}

object FileDownloadManager
{
    private val lock = new Object
}
