package agentica.search

import java.nio.file.{Files, Path}
import scala.util.control.NonFatal
import upickle.default.*

/**
 *  Result of inspecting one candidate session folder.
 *  @param exists       Whether the path exists.
 *  @param isDirectory  Whether the existing path is a directory.
 *  @param fileCount    Number of counted indexable files.
 *  @param totalBytes   Combined byte size of the counted files.
 *  @param warning      Whether the folder exceeded the warning threshold.
 *  @param truncated    Whether counting stopped at a safety cap or time budget.
 */
case class FolderInspection(
    exists:      Boolean,
    isDirectory: Boolean,
    fileCount:   Long,
    totalBytes:  Long,
    warning:     Boolean,
    truncated:   Boolean
) derives ReadWriter

/**
 *  Cheap recursive folder counter used by the New Session large-folder hint.
 *  It delegates traversal and candidate filtering to the shared
 *  [[WorkspaceWalker]] policy: skipped directories, hidden segments, symlinks,
 *  files above the extraction size cap, and binary content are excluded. The
 *  trigger pass stops at threshold + 1; only folders already over the threshold
 *  run a bounded display-count pass.
 */
object FolderInspector
{
    /** Number of indexable files above which the UI shows a non-blocking hint. */
    val WarningThreshold: Int = 200

    /** Maximum files counted for display after a folder crosses the warning threshold. */
    val DisplayFileCap: Int = 10_000

    /** Maximum time spent on one display-count pass after crossing the warning threshold. */
    val DisplayTimeBudgetMs: Long = 500L

    /**
     *  Inspects a candidate folder path.
     *  @param path            Folder path to inspect.
     *  @param threshold       File-count threshold that triggers the warning.
     *  @param displayCap      Maximum files counted for display after warning.
     *  @param timeBudgetMs    Maximum duration for a counting pass.
     *  @return                Folder inspection result.
     */
    def inspect(
        path:         Path,
        threshold:    Int = WarningThreshold,
        displayCap:   Int = DisplayFileCap,
        timeBudgetMs: Long = DisplayTimeBudgetMs
    ): FolderInspection =
    {
        try
        {
            if (!Files.exists(path))
                FolderInspection(exists = false, isDirectory = false, fileCount = 0L, totalBytes = 0L,
                    warning = false, truncated = false)
            else if (!Files.isDirectory(path) || Files.isSymbolicLink(path))
                FolderInspection(exists = true, isDirectory = false, fileCount = 0L, totalBytes = 0L,
                    warning = false, truncated = false)
            else
            {
                val trigger = WorkspaceWalker.walk(
                    root          = path,
                    workspaceRoot = Some(path),
                    stopAfter     = threshold.toLong + 1L,
                    timeBudgetMs  = timeBudgetMs
                )
                if (trigger.count <= threshold)
                    FolderInspection(exists = true, isDirectory = true, fileCount = trigger.count,
                        totalBytes = trigger.bytes, warning = false, truncated = trigger.stopped)
                else
                {
                    val display = WorkspaceWalker.walk(
                        root          = path,
                        workspaceRoot = Some(path),
                        stopAfter     = displayCap.toLong,
                        timeBudgetMs  = timeBudgetMs
                    )
                    FolderInspection(
                        exists      = true,
                        isDirectory = true,
                        fileCount   = display.count,
                        totalBytes  = display.bytes,
                        warning     = true,
                        truncated   = display.stopped
                    )
                }
            }
        }
        catch
        {
            case NonFatal(_) =>
                FolderInspection(exists = false, isDirectory = false, fileCount = 0L, totalBytes = 0L,
                    warning = false, truncated = false)
        }
    }

}
