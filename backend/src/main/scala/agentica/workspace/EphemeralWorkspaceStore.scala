package agentica.workspace

import agentica.platform.AppDirs

import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.time.Instant
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

/**
 *  Creates and manages Agentica-owned temporary session workspaces.
 *  The workspace root is created eagerly; `downloads/` is created lazily by
 *  remote-document ingestion only when a document is actually persisted.
 *  @param root  Root directory containing per-session workspace directories.
 */
class EphemeralWorkspaceStore(root: Path = AppDirs.ephemeralWorkspacesDir)
{
    /** Marker file carrying workspace metadata. */
    private val MarkerFile = "workspace.json"

    /**
     *  Returns the deterministic workspace path for a session.
     *  @param sessionId  Session identifier.
     *  @return           Absolute workspace path.
     */
    def workspacePath(sessionId: String): Path =
        root.resolve(sessionId).toAbsolutePath.normalize()

    /**
     *  Lists workspace session IDs in deterministic order.
     *  @return  Directory names under the ephemeral workspace root.
     */
    def listSessionIds(): List[String] =
    {
        if (!Files.isDirectory(root)) Nil
        else Using.resource(Files.newDirectoryStream(root)) { entries =>
            entries.asScala
                .filter(path => Files.isDirectory(path))
                .map(path => path.getFileName.toString)
                .toList
                .sorted
        }
    }

    /**
     *  Reads the workspace last-used timestamp.
     *  @param sessionId  Session identifier.
     *  @return           Parsed timestamp when the marker exists and is valid.
     */
    def lastUsedAt(sessionId: String): Option[Instant] =
    {
        val marker = workspacePath(sessionId).resolve(MarkerFile)
        if (!Files.exists(marker)) None
        else
        {
            try
            {
                val json = ujson.read(Files.readString(marker, StandardCharsets.UTF_8))
                json.obj.get("lastUsedAt").flatMap(_.strOpt).flatMap { value =>
                    try Some(Instant.parse(value))
                    catch case NonFatal(_) => None
                }
            }
            catch case NonFatal(_) => None
        }
    }

    /**
     *  Creates or refreshes one session workspace.
     *  @param sessionId  Session identifier.
     *  @return           Absolute workspace path.
     */
    def ensure(sessionId: String): Path =
    {
        val path = workspacePath(sessionId)
        Files.createDirectories(path)
        setOwnerOnly(path)
        val now = Instant.now().toString
        val marker = path.resolve(MarkerFile)
        if (!Files.exists(marker)) {
            writeMarker(marker, sessionId, now, now)
        }
        else touch(sessionId)
        path
    }

    /**
     *  Updates the workspace last-used timestamp.
     *  @param sessionId  Session identifier.
     */
    def touch(sessionId: String): Unit =
    {
        val path   = workspacePath(sessionId)
        val marker = path.resolve(MarkerFile)
        val now    = Instant.now().toString
        if (Files.exists(marker)) {
            try
            {
                val json = ujson.read(Files.readString(marker, StandardCharsets.UTF_8))
                val createdAt = json.obj.get("createdAt").flatMap(_.strOpt).getOrElse(now)
                writeMarker(marker, sessionId, createdAt, now)
            }
            catch
            {
                case NonFatal(_) => writeMarker(marker, sessionId, now, now)
            }
        }
        else
        {
            Files.createDirectories(path)
            setOwnerOnly(path)
            writeMarker(marker, sessionId, now, now)
        }
    }

    /**
     *  Deletes one session workspace recursively.
     *  @param sessionId  Session identifier.
     *  @return           `true` when a workspace was removed.
     */
    def delete(sessionId: String): Boolean =
    {
        val path = workspacePath(sessionId)
        if (!Files.exists(path)) false
        else
        {
            val stream = Files.walk(path)
            try
            {
                stream.sorted(java.util.Comparator.reverseOrder())
                    .forEach(candidate => Files.deleteIfExists(candidate))
                true
            }
            finally stream.close()
        }
    }

    /**
     *  Reports whether a path is inside the ephemeral workspace root.
     *  @param path  Candidate path.
     *  @return      `true` for Agentica-owned ephemeral workspace paths.
     */
    def isEphemeral(path: Path): Boolean =
        path.toAbsolutePath.normalize().startsWith(root.toAbsolutePath.normalize())

    /**
     *  Writes one workspace marker file.
     *  @param marker     Marker path.
     *  @param sessionId  Session identifier.
     *  @param createdAt  Creation timestamp.
     *  @param lastUsedAt Last-use timestamp.
     */
    private def writeMarker(marker: Path, sessionId: String, createdAt: String, lastUsedAt: String): Unit =
    {
        val json = ujson.Obj(
            "sessionId"  -> sessionId,
            "createdAt"  -> createdAt,
            "lastUsedAt" -> lastUsedAt
        )
        Files.writeString(marker, ujson.write(json, 2), StandardCharsets.UTF_8)
        setOwnerOnly(marker)
    }

    /**
     *  Restricts a path to owner-only access where POSIX permissions are supported.
     *  @param path  File or directory to restrict.
     */
    private def setOwnerOnly(path: Path): Unit =
    {
        try
        {
            val view = Files.getFileAttributeView(path, classOf[java.nio.file.attribute.PosixFileAttributeView])
            if (view != null) {
                val permissions =
                    if (Files.isDirectory(path)) PosixFilePermissions.fromString("rwx------")
                    else PosixFilePermissions.fromString("rw-------")
                Files.setPosixFilePermissions(path, permissions)
            }
        }
        catch case NonFatal(_) => ()
    }
}
