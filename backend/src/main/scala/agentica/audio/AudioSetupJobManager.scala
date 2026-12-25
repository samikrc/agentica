package agentica.audio

import agentica.agent.AgentEvent
import agentica.setup.{SetupDecision, SetupProgress}
import agentica.tools.ExecutionContext
import agentica.util.{FileDownloadManager, FileDownloadRequest}
import java.nio.file.{Files, Path}
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.concurrent.TrieMap
import upickle.default.*

/**
 *  Snapshot of one Settings-initiated audio setup download job.
 *  @param jobId     Job identifier.
 *  @param plan      Approved setup plan.
 *  @param state     Job state (`running`, `done`, `failed`, `cancelled`).
 *  @param progress  Latest progress per download item.
 *  @param error     Failure message, when the job failed.
 */
case class AudioSetupJobState(
    jobId:    String,
    plan:     AudioSetupPlan,
    state:    String,
    progress: List[SetupProgress],
    error:    Option[String] = None
) derives ReadWriter

/** Manages audio setup flows, downloads, and Settings-initiated download jobs. */
object AudioSetupJobManager
{
    private val jobs = TrieMap.empty[String, AudioSetupJobState]
    private val cancels = TrieMap.empty[String, AtomicBoolean]

    /**
     *  Starts an approved setup download job.
     *  @param plan  Approved setup plan.
     *  @return      Newly created job identifier.
     */
    def start(plan: AudioSetupPlan): String =
    {
        val jobId = UUID.randomUUID().toString
        val cancel = new AtomicBoolean(false)
        jobs.put(jobId, AudioSetupJobState(jobId, plan, "running", Nil))
        cancels.put(jobId, cancel)
        Thread.ofVirtual().start(() => {
            try
            {
                val result = downloadPlan(plan, jobId, cancel, progress => updateProgress(jobId, progress))
                result match
                {
                    case Right(_) => updateState(jobId, state = "done", error = None)
                    case Left(error) =>
                        updateState(jobId, state = if (error.code == "setup_cancelled") "cancelled" else "failed", error = Some(error.message))
                }
            }
            catch
            {
                case ex: Exception =>
                    updateState(jobId, state = "failed", error = Some(Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)))
            }
            finally cancels.remove(jobId)
        })
        jobId
    }

    /**
     *  Returns a job snapshot.
     *  @param jobId  Job identifier.
     *  @return       Current job state, if known.
     */
    def get(jobId: String): Option[AudioSetupJobState] = jobs.get(jobId)

    /**
     *  Requests cancellation of a running job.
     *  @param jobId  Job identifier.
     *  @return       Whether the job was found.
     */
    def cancel(jobId: String): Boolean =
    {
        cancels.get(jobId).exists { flag =>
            flag.set(true)
            true
        }
    }

    /**
     *  Updates progress for one item in a job.
     *  @param jobId    Job identifier.
     *  @param progress Progress update.
     */
    private def updateProgress(jobId: String, progress: SetupProgress): Unit =
    {
        jobs.get(jobId).foreach { state =>
            val updated = state.progress.filterNot(_.itemId == progress.itemId) :+ progress
            jobs.put(jobId, state.copy(progress = updated))
        }
    }

    /**
     *  Updates job terminal state.
     *  @param jobId  Job identifier.
     *  @param state  Terminal state.
     *  @param error  Optional failure message.
     */
    private def updateState(jobId: String, state: String, error: Option[String]): Unit =
    {
        jobs.get(jobId).foreach(current => jobs.put(jobId, current.copy(state = state, error = error)))
    }

    /** Setup kind identifier used for audio transcription setup flows. */
    private[audio] val SetupKind: String = "audio-transcription"

    /**
     *  Ensures requested audio components are installed, prompting for approval when needed.
     *  @param toolName  Tool requesting setup.
     *  @param needs     Required component identifiers.
     *  @param ctx       Tool execution context.
     *  @return          Resolved tool paths or a structured setup failure.
     */
    def ensureReady(
        toolName: String,
        needs:    Set[String],
        ctx:      ExecutionContext
    ): Either[AudioFailure, ResolvedAudioTools] =
    {
        val settings = ctx.runtimeSettings.audio
        val manager  = new AudioDependencyManager()
        val status   = manager.detect(settings)
        if (neededReady(status, needs))
            return resolveReady(manager, settings, status, needs)

        val kind = SetupKind
        val plan = manager.buildPlan(toolName, settings, status, needs)
        ctx.setup match
        {
            case None =>
                Left(setupRequired(plan, "Audio transcription setup is required"))
            case Some(coordinator) =>
                val (requestId, decision) = coordinator.request(kind, toolName, write(plan), ctx.onEvent)
                decision match
                {
                    case SetupDecision.Cancel =>
                        Left(AudioFailure("setup_cancelled", "Audio setup was cancelled"))
                    case SetupDecision.Manual =>
                        Left(setupRequired(plan, "Audio transcription setup is required"))
                    case SetupDecision.Approve =>
                        val result = downloadPlan(
                            plan,
                            requestId,
                            ctx.cancelFlag,
                            progress => ctx.onEvent(AgentEvent.SetupProgressEvent(progress))
                        )
                        result match
                        {
                            case Left(error) =>
                                ctx.onEvent(AgentEvent.SetupComplete(requestId, kind, success = false, error.message))
                                Left(error)
                            case Right(_) =>
                                val updated = manager.detect(settings)
                                val ready = neededReady(updated, needs)
                                if (ready)
                                {
                                    ctx.onEvent(AgentEvent.SetupComplete(requestId, kind, success = true, "Audio setup complete"))
                                    resolveReady(manager, settings, updated, needs)
                                }
                                else
                                {
                                    val remaining = manager.buildPlan(toolName, settings, updated, needs)
                                    ctx.onEvent(AgentEvent.SetupComplete(requestId, kind, success = false, "Manual setup is still required"))
                                    Left(setupRequired(remaining, "Audio setup requires manual steps"))
                                }
                        }
                }
        }
    }

    /**
     *  Downloads all items in an audio setup plan through the generic file download manager.
     *  @param plan        Approved setup plan.
     *  @param requestId   Setup request or job identifier.
     *  @param cancelFlag  Cancellation flag.
     *  @param onProgress  Callback receiving generic setup progress updates.
     *  @param dataDir     Agentica runtime data directory.
     *  @return            Success or the first structured failure.
     */
    private[audio] def downloadPlan(
        plan:        AudioSetupPlan,
        requestId:   String,
        cancelFlag:  AtomicBoolean,
        onProgress:  SetupProgress => Unit,
        dataDir:     Path = agentica.platform.AppDirs.dataDir
    ): Either[AudioFailure, Unit] =
    {
        if (plan.items.isEmpty) Right(())
        else
        {
            val requests = plan.items.map { item =>
                FileDownloadRequest(
                    id = item.id,
                    label = item.label,
                    url = item.url,
                    fileName = item.fileName,
                    sizeBytes = item.sizeBytes,
                    sha256 = item.sha256,
                    archive = item.archive,
                    destinationDir = dataDir.resolve(item.destination).normalize(),
                    executable = item.component != "model"
                )
            }
            new FileDownloadManager().downloadAll(requests, cancelFlag, progress =>
                onProgress(SetupProgress(
                    requestId = requestId,
                    kind = SetupKind,
                    itemId = progress.id,
                    label = progress.label,
                    downloadedBytes = progress.downloadedBytes,
                    totalBytes = progress.totalBytes,
                    status = progress.status,
                    message = progress.message
                ))
            ) match
            {
                case Right(_) => Right(())
                case Left(error) =>
                    Left(AudioFailure(
                        code = if (error.code == "cancelled") "setup_cancelled" else error.code,
                        message = error.message
                    ))
            }
        }
    }

    /**
     *  Checks whether all requested components are available.
     *  @param status  Dependency status.
     *  @param needs   Requested component identifiers.
     *  @return        Whether all requested components are available.
     */
    private def neededReady(status: AudioDependencyStatus, needs: Set[String]): Boolean =
        needs.forall(id => status.components.find(_.id == id).exists(_.available))

    /**
     *  Resolves executable and model paths when requested components are ready.
     *  @param manager   Dependency manager.
     *  @param settings  Audio runtime settings.
     *  @param status    Dependency status.
     *  @param needs     Requested component identifiers.
     *  @return          Resolved paths or a setup failure.
     */
    private def resolveReady(
        manager:  AudioDependencyManager,
        settings: AudioRuntimeSettings,
        status:   AudioDependencyStatus,
        needs:    Set[String]
    ): Either[AudioFailure, ResolvedAudioTools] =
    {
        manager.resolveTools(settings, status) match
        {
            case Left(error) => Left(error)
            case Right(tools) =>
                if (needs.contains("yt-dlp") && tools.ytDlpPath.isEmpty)
                    Left(AudioFailure("setup_required", "yt-dlp is required for YouTube transcription"))
                else Right(tools)
        }
    }

    /**
     *  Builds a setup-required failure from a plan.
     *  @param plan    Setup plan.
     *  @param message Human-readable summary.
     *  @return        Structured setup failure with hints.
     */
    private def setupRequired(plan: AudioSetupPlan, message: String): AudioFailure =
    {
        val hints =
            plan.manualSteps.map { step =>
                if (step.command.nonEmpty) s"${step.title}: ${step.command}" else s"${step.title}: ${step.detail}"
            } ++ plan.items.map(item => s"Download ${item.label} (${item.sizeBytes} bytes)")
        AudioFailure("setup_required", message, hints)
    }
}
