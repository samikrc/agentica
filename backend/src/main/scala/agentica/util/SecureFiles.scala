package agentica.util

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.{AtomicMoveNotSupportedException, Files, Path, StandardCopyOption, StandardOpenOption}
import java.util.UUID

/**
 *  Filesystem write helpers that keep replacement writes inside a trusted root.
 *
 *  The writer rejects pre-existing symbolic-link destinations, resolves the
 *  destination through any symlinked parents before checking containment, and
 *  then publishes through a same-directory rename. The rename replaces the
 *  destination entry itself rather than following a last-minute symlink or
 *  writing through a hard link.
 */
object SecureFiles
{
    private val MaxSymlinkDepth = 40

    /**
     *  Writes UTF-8 text to `targetPath` only when the resolved destination
     *  remains inside `rootPath`. Existing or dangling symbolic links at the
     *  destination leaf are rejected. Parent-directory symlinks are permitted
     *  only when their resolved target remains inside the root.
     *
     *  The content is first written to a temporary sibling and then moved over
     *  the destination with `REPLACE_EXISTING`, using `ATOMIC_MOVE` when the
     *  filesystem supports it. This prevents a destination symlink or hard link
     *  from redirecting the write to another file.
     *
     *  @param rootPath   Trusted workspace or cache root.
     *  @param targetPath Absolute destination, or a path relative to `rootPath`.
     *  @param content    UTF-8 text to write.
     *  @throws java.io.IOException when the destination is a symbolic link,
     *          escapes the root, or cannot be written.
     */
    def writeStringWithin(rootPath: Path, targetPath: Path, content: String): Unit =
        writeBytesWithin(rootPath, targetPath, content.getBytes(StandardCharsets.UTF_8))

    /**
     *  Writes binary content to `targetPath` with the same symlink, containment,
     *  and atomic-publication rules as [[writeStringWithin]].
     *
     *  @param rootPath   Trusted workspace or cache root.
     *  @param targetPath Absolute destination, or a path relative to `rootPath`.
     *  @param content    Binary content to write.
     *  @throws java.io.IOException when the destination is unsafe or cannot be written.
     */
    def writeBytesWithin(rootPath: Path, targetPath: Path, content: Array[Byte]): Unit =
        writeAtomically(validateWritableWithin(rootPath, targetPath), content)

    /**
     *  Validates that a write destination is root-contained and is not itself a
     *  symbolic link, returning the canonical path used for publication.
     *  Callers writing several related outputs can preflight every destination
     *  before publishing the first one, avoiding partially written conversion
     *  artifacts for the common non-racing failure cases.
     *
     *  @param rootPath   Trusted workspace or cache root.
     *  @param targetPath Absolute destination, or a path relative to `rootPath`.
     *  @return           Canonical destination inside `rootPath`.
     *  @throws java.io.IOException when the destination is a symbolic link or escapes the root.
     */
    def validateWritableWithin(rootPath: Path, targetPath: Path): Path =
    {
        val rootReal  = canonicalRoot(rootPath)
        val requested =
            if (targetPath.isAbsolute) targetPath.toAbsolutePath.normalize()
            else rootReal.resolve(targetPath).normalize()

        if (Files.isSymbolicLink(requested))
        {
            throw new IOException(s"Refusing to write through symbolic link: $requested")
        }

        val resolved = realPath(requested).getOrElse(
            throw new IOException(s"Could not resolve write destination: $requested")
        )
        if (!resolved.startsWith(rootReal))
        {
            throw new IOException(s"Write destination escapes trusted root: $requested")
        }
        resolved
    }

    /**
     *  Canonicalizes a root path, including symlinked roots and non-existent
     *  suffixes, using the same nearest-existing-ancestor rule as destination
     *  resolution.
     *
     *  @param path  Root path supplied by the caller.
     *  @return      Canonical root when resolvable, otherwise normalized absolute form.
     */
    private def canonicalRoot(path: Path): Path =
    {
        val absolute = path.toAbsolutePath.normalize()
        realPath(absolute).getOrElse(absolute)
    }

    /**
     *  Resolves a path through existing symbolic links and the nearest existing
     *  ancestor of any non-existent suffix. Dangling links resolve through
     *  their link target; symlink loops fail after a bounded depth.
     *
     *  @param path   Absolute path to resolve.
     *  @param depth  Current symlink-resolution depth.
     *  @return       Canonical resolved path, or `None` when it cannot resolve.
     */
    private def realPath(path: Path, depth: Int = 0): Option[Path] =
        try
        {
            if (depth > MaxSymlinkDepth) None
            else if (Files.exists(path)) Some(path.toRealPath())
            else if (Files.isSymbolicLink(path))
            {
                realPath(path.getParent, depth + 1).flatMap { realParent =>
                    realPath(realParent.resolve(Files.readSymbolicLink(path)).normalize(), depth + 1)
                }
            }
            else if (path.getParent != null)
            {
                realPath(path.getParent, depth).map(_.resolve(path.getFileName))
            }
            else None
        }
        catch { case _: java.io.IOException => None }

    /**
     *  Writes bytes to a temporary sibling and publishes them by rename.
     *  @param target   Resolved destination inside the trusted root.
     *  @param content  Binary content.
     *  @throws java.io.IOException when the write or rename fails.
     */
    private def writeAtomically(target: Path, content: Array[Byte]): Unit =
    {
        val parent = Option(target.getParent).getOrElse(
            throw new IOException(s"Write destination has no parent: $target")
        )
        Files.createDirectories(parent)
        val temporary = parent.resolve("." + target.getFileName.toString + "." + UUID.randomUUID().toString + ".tmp")
        var published = false
        try
        {
            Files.write(temporary, content, StandardOpenOption.CREATE_NEW)
            try
            {
                Files.move(temporary, target,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            catch
            {
                case _: AtomicMoveNotSupportedException =>
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
            published = true
        }
        finally
        {
            if (!published) Files.deleteIfExists(temporary)
        }
    }
}
