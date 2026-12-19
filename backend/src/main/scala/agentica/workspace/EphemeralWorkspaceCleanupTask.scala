package agentica.workspace

import agentica.observability.TraceLogger
import agentica.platform.{StartupTask, StartupTaskResult}
import agentica.session.SessionStore

import java.time.{Clock, Duration, Instant}
import scala.util.control.NonFatal

/**
 *  Expires and removes Agentica-owned temporary session workspaces.
 *  Runs once during startup, before the HTTP server serves requests.
 *  @param sessionStore    Session persistence used to distinguish live sessions from orphans.
 *  @param workspaceStore  Ephemeral workspace store.
 *  @param retention       Maximum inactivity period before a workspace expires.
 *  @param clock           Clock used for deterministic tests.
 */
class EphemeralWorkspaceCleanupTask(
    sessionStore: SessionStore,
    workspaceStore: EphemeralWorkspaceStore,
    retention: Duration = Duration.ofDays(7),
    clock: Clock = Clock.systemUTC()
) extends StartupTask
{
    /**
     *  Stable task name used in startup logs.
     *  @return  Task identifier.
     */
    override def name: String = "ephemeral-workspace-cleanup"

    /**
     *  Deletes expired and orphaned ephemeral workspaces.
     *  @return  Counts of processed, deleted, skipped, and failed workspaces.
     */
    override def run(): StartupTaskResult =
    {
        val cutoff = Instant.now(clock).minus(retention)
        var processed = 0
        var deleted = 0
        var skipped = 0
        var failed = 0
        workspaceStore.listSessionIds().foreach { sessionId =>
            processed += 1
            try
            {
                sessionStore.get(sessionId) match
                {
                    case None =>
                        if (deleteWorkspace(sessionId, "orphan")) deleted += 1 else skipped += 1
                    case Some(session) if !WorkspaceKind.isEphemeral(session.workspaceKind) =>
                        if (deleteWorkspace(sessionId, "wrong-kind")) deleted += 1 else skipped += 1
                    case Some(session) =>
                        val lastUsed = lastUsedAt(sessionId, session.updatedAt)
                        if (lastUsed.exists(_.isBefore(cutoff))) {
                            if (deleteWorkspace(sessionId, "expired")) deleted += 1 else skipped += 1
                        }
                        else skipped += 1
                }
            }
            catch
            {
                case NonFatal(error) =>
                    failed += 1
                    TraceLogger.warn("-", "ephemeral_workspace_cleanup_failed", Map(
                        "sessionId" -> sessionId,
                        "error"     -> failureMessage(error)
                    ))
            }
        }
        StartupTaskResult(processed = processed, deleted = deleted, skipped = skipped, failed = failed)
    }

    /**
     *  Deletes one workspace and logs the reason.
     *  @param sessionId  Session identifier.
     *  @param reason     Deletion reason.
     *  @return           `true` when a workspace was removed.
     */
    private def deleteWorkspace(sessionId: String, reason: String): Boolean =
    {
        val removed = workspaceStore.delete(sessionId)
        if (removed) {
            TraceLogger.info("-", "ephemeral_workspace_deleted", Map(
                "sessionId" -> sessionId,
                "reason"    -> reason
            ))
        }
        removed
    }

    /**
     *  Resolves the latest known activity timestamp for one workspace.
     *  @param sessionId  Session identifier.
     *  @param updatedAt  Session update timestamp.
     *  @return           Latest marker or session timestamp.
     */
    private def lastUsedAt(sessionId: String, updatedAt: String): Option[Instant] =
    {
        val marker = workspaceStore.lastUsedAt(sessionId)
        val session = try Some(Instant.parse(updatedAt))
                      catch case NonFatal(_) => None
        (marker.toList ++ session.toList).maxOption
    }

    /**
     *  Builds a compact failure message.
     *  @param error  Failure cause.
     *  @return       Exception type and message.
     */
    private def failureMessage(error: Throwable): String =
    {
        val message = Option(error.getMessage).filter(_.nonEmpty).getOrElse("no message")
        s"${error.getClass.getSimpleName}: $message"
    }
}
