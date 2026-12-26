package agentica.search

import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.{FileVisitOption, FileVisitResult, Files, Path, SimpleFileVisitor}
import java.util.EnumSet
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 *  Shared bounded workspace tree walker and indexable-file policy.
 *  Traverses regular files under a workspace/scope root while pruning skipped
 *  and hidden directories, symlinks, oversized files, and binary content. The
 *  same policy is used by the workspace indexer, search exact arm, and the
 *  New Session large-folder inspector.
 */
object WorkspaceWalker
{
    /**
     *  Result of one bounded walk.
     *  @param count    Number of accepted files visited.
     *  @param bytes    Combined size of accepted files.
     *  @param stopped  Whether traversal stopped at a file, time, or caller bound.
     */
    case class WalkResult(count: Long, bytes: Long, stopped: Boolean)

    /**
     *  Reports whether a path is an indexable workspace file under the shared policy.
     *  @param workspaceRoot    Workspace root used for root-relative hidden/skipped checks.
     *  @param path             Candidate file path.
     *  @param includeDocuments Whether office documents and images are eligible.
     *  @return                 `true` when the path is a regular, non-symlink, bounded,
     *                          non-hidden/non-skipped indexable file.
     */
    def isIndexableFile(workspaceRoot: Path, path: Path, includeDocuments: Boolean = true): Boolean =
    {
        try
        {
            if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) false
            else if (!allowedPath(workspaceRoot, path)) false
            else if (!includeDocuments && TextExtractor.isDocument(path)) false
            else Files.size(path) <= TextExtractor.MaxFileBytes && TextExtractor.mayContainText(path)
        }
        catch
        {
            case NonFatal(_) => false
        }
    }

    /**
     *  Walks a directory or file root using the shared candidate policy.
     *  @param root             Starting path.
     *  @param workspaceRoot    Optional workspace root used for root-relative hidden/skipped checks;
     *                          defaults to `root`.
     *  @param maxDepth         Maximum traversal depth (0 visits only the root).
     *  @param stopAfter        Stop once this many accepted files have been visited.
     *  @param timeBudgetMs     Maximum duration for the walk, or `Long.MaxValue` for unbounded.
     *  @param includeDocuments Whether office documents and images are accepted.
     *  @param accept           Additional per-file filter applied before counting.
     *  @param stopWhen         Caller-provided stop condition checked before and after each file.
     *  @param onFile           Callback receiving each accepted file and its size.
     *  @return                 Counted files/bytes and whether the walk stopped early.
     */
    def walk(
        root:             Path,
        workspaceRoot:    Option[Path] = None,
        maxDepth:         Int = Int.MaxValue,
        stopAfter:        Long = Long.MaxValue,
        timeBudgetMs:     Long = Long.MaxValue,
        includeDocuments: Boolean = true,
        accept:           Path => Boolean = _ => true,
        stopWhen:         () => Boolean = () => false,
        onFile:           (Path, Long) => Unit = (_, _) => ()
    ): WalkResult =
    {
        val effectiveRoot = workspaceRoot.getOrElse(root)
        val startedAt = System.nanoTime()
        val timeBound = timeBudgetMs != Long.MaxValue && timeBudgetMs > 0L
        val budgetNanos = if (timeBound) timeBudgetMs * 1_000_000L else Long.MaxValue
        var count     = 0L
        var bytes     = 0L
        var stopped   = false

        def timedOut(): Boolean = timeBound && (System.nanoTime() - startedAt) >= budgetNanos

        val visitor = new SimpleFileVisitor[Path]
        {
            override def preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
            {
                if (attrs.isSymbolicLink || excludedDirectory(effectiveRoot, dir)) FileVisitResult.SKIP_SUBTREE
                else FileVisitResult.CONTINUE
            }

            override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
            {
                if (timedOut() || stopWhen())
                {
                    stopped = true
                    FileVisitResult.TERMINATE
                }
                else if (attrs.isRegularFile && !attrs.isSymbolicLink &&
                    attrs.size() <= TextExtractor.MaxFileBytes &&
                    allowedPath(effectiveRoot, file) &&
                    (includeDocuments || !TextExtractor.isDocument(file)) &&
                    TextExtractor.mayContainText(file) &&
                    accept(file))
                {
                    count += 1L
                    bytes += attrs.size()
                    onFile(file, attrs.size())
                    if (timedOut() || stopWhen() || count >= stopAfter)
                    {
                        stopped = true
                        FileVisitResult.TERMINATE
                    }
                    else FileVisitResult.CONTINUE
                }
                else FileVisitResult.CONTINUE
            }

            override def visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult =
                FileVisitResult.CONTINUE
        }
        try Files.walkFileTree(root, EnumSet.noneOf(classOf[FileVisitOption]), maxDepth, visitor)
        catch
        {
            case NonFatal(_) => ()
        }
        WalkResult(count, bytes, stopped)
    }

    /**
     *  Reports whether a root-relative path has a hidden or skipped segment.
     *  @param workspaceRoot  Workspace root.
     *  @param path           Candidate path.
     *  @return               `true` when the path is excluded by path policy.
     */
    private def allowedPath(workspaceRoot: Path, path: Path): Boolean =
    {
        try
        {
            val rel = workspaceRoot.relativize(path)
            !TextExtractor.hasHiddenSegment(rel) &&
                !rel.iterator().asScala.exists(seg => TextExtractor.isSkippedDir(seg.toString))
        }
        catch
        {
            case NonFatal(_) => false
        }
    }

    /**
     *  Reports whether a directory should be pruned before descending.
     *  @param workspaceRoot  Workspace root.
     *  @param dir            Candidate directory.
     *  @return               `true` when hidden/skipped or outside the workspace root.
     */
    private def excludedDirectory(workspaceRoot: Path, dir: Path): Boolean =
        !allowedPath(workspaceRoot, dir)
}
