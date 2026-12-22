package agentica.shell

import java.nio.file.{Files, Path, Paths}

/**
 *  Utility that resolves and validates filesystem paths against a session root.
 *
 *  Every file-touching tool must call [[PathSandbox.resolve]] before performing
 *  any I/O.  The check prevents directory-traversal attacks (e.g. `../../../etc/passwd`)
 *  and symlink escapes (e.g. `workspace/link -> /etc`) from reaching outside the
 *  session's working directory.
 */
object PathSandbox
{
    /**
     *  Resolves `argPath` relative to `rootPath` and verifies that the result
     *  remains inside the root directory after symlink resolution.
     *
     *  For paths that do not exist yet (e.g. `files.write` creating a new file),
     *  the nearest existing ancestor is resolved to its real path first, so a
     *  symlinked parent cannot smuggle a new file outside the root.
     *
     *  @param rootPath  Absolute root directory for the session.
     *  @param argPath   Path value supplied by the agent, may be relative or absolute.
     *  @return          `Right(resolvedRealPath)` if the path is within the sandbox,
     *                   `Left("path_escaped")` if it escapes the root or cannot be resolved.
     */
    def resolve(rootPath: String, argPath: String): Either[String, Path] =
    {
        val rootReal = canonicalRoot(rootPath)

        val candidate = rootReal.resolve(argPath).normalize()
        realPath(candidate) match
        {
            case Some(real) if real.startsWith(rootReal) => Right(real)
            case _ => Left("path_escaped")
        }
    }

    /**
     *  Canonicalizes a session root using the same real-path rules as
     *  [[resolve]], including symlinked roots and non-existent suffixes.
     *  Tools that relativize or display sandboxed paths must use this root:
     *  comparing a lexical root with canonical sandbox results produces `..`
     *  relative paths and breaks filtering when the root itself is a symlink.
     *
     *  @param rootPath  Absolute or relative session root.
     *  @return          Canonical real root when resolvable, otherwise the
     *                   normalized absolute form.
     */
    def canonicalRoot(rootPath: String): Path =
    {
        val rootAbs = Paths.get(rootPath).toAbsolutePath.normalize()
        realPath(rootAbs).getOrElse(rootAbs)
    }

    /**
     *  Resolves `path` to its canonical real path even when it does not exist.
     *  Existing paths resolve via [[Path.toRealPath]]; a symlink — including a
     *  dangling one — resolves through its link target; remaining non-existent
     *  suffixes resolve through their nearest resolvable ancestor.  Resolution
     *  gives up after [[MaxSymlinkDepth]] hops so symlink loops cannot spin.
     *
     *  @param path   Normalized absolute path to resolve.
     *  @param depth  Current symlink-resolution depth.
     *  @return       The real path, or `None` when no ancestor resolves or a
     *                symlink loop is detected.
     */
    private def realPath(path: Path, depth: Int = 0): Option[Path] =
        try
        {
            if (depth > MaxSymlinkDepth) None
            else if (Files.exists(path)) Some(path.toRealPath())
            else if (Files.isSymbolicLink(path))
            {
                // Relative link targets are relative to the link's physical
                // directory, so canonicalize the parent before resolving —
                // `parent/link/../x` must not collapse `..` syntactically.
                realPath(path.getParent, depth + 1).flatMap { realParent =>
                    realPath(realParent.resolve(Files.readSymbolicLink(path)).normalize(), depth + 1)
                }
            }
            else if (path.getParent != null)
                realPath(path.getParent, depth).map(_.resolve(path.getFileName))
            else None
        }
        catch { case _: java.io.IOException => None }

    private val MaxSymlinkDepth = 40

    /**
     *  Returns `true` if `argPath` resolves to a location inside `rootPath`.
     *  Convenience wrapper around [[resolve]] for boolean checks.
     *  @param rootPath  Workspace or allowed-root directory.
     *  @param argPath   User-supplied path to test.
     *  @return          Whether the resolved path remains within the root.
     */
    def isWithin(rootPath: String, argPath: String): Boolean =
        resolve(rootPath, argPath).isRight
}
