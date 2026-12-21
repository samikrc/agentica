package agentica.permissions

import agentica.observability.TraceLogger
import agentica.shell.{CommandRegistry, ToolCall, ToolMiddleware}
import agentica.tools.{ErrorCode, PermissionTarget, Tool, ToolResult, ToolStatus}

/**
 *  First `before` slot in the tool-call middleware chain and the single
 *  permission-gating point for tool dispatch.
 *
 *  Consults the called tool's `permissionTargets` for protected resources,
 *  checks [[ScopeStore]] for covering grants, and prompts once through the
 *  run's [[PermissionCoordinator]] for all missing targets. A denial
 *  short-circuits dispatch with a `permission_denied` [[ToolResult]] so the
 *  model observes and can recover. Tools declare targets via
 *  [[Tool.permissionTargets]]; tools that return an empty list (the default)
 *  pass through ungated.
 *
 *  @param registry  Command registry used to resolve the called tool.
 */
class PermissionMiddleware(registry: CommandRegistry) extends ToolMiddleware
{
    private val grantOptions = List("Allow once", "Allow for session", "Allow always", "Deny")

    /**
     *  Checks the called tool's [[PermissionTarget]] list and prompts for a
     *  grant when none covers a target.
     *  @param call  The pending tool call.
     *  @return      A `permission_denied` result on denial, or `None` when the
     *               call may proceed (no target, already granted, or granted now).
     */
    override def before(call: ToolCall): Option[ToolResult] =
        registry.lookup(call.cmd.fullName) match
        {
            case Some(tool) =>
                val typed = tool.asInstanceOf[Tool[Any, Any]]
                typed.validate(call.cmd.args).toOption.flatMap { input =>
                    val targets = typed.permissionTargets(input, call.ctx)
                    val missing = targets.filterNot { target =>
                        call.ctx.permissions.scopeStore.hasGrant(
                            call.ctx.session.id, typed.name, target.grantKey)
                    }
                    if (missing.isEmpty) None else gate(typed.name, missing, call)
                }
            case None => None
        }

    /**
     *  Prompts once for all missing targets and applies either one legacy
     *  uniform decision or the independently selected per-target decisions.
     *  @param toolName  Canonical tool name for the grant records.
     *  @param targets   Targets with no covering grant.
     *  @param call      The pending tool call carrying the run's context.
     *  @return          Denial result, or `None` when the grants were added.
     */
    private def gate(toolName: String, targets: List[PermissionTarget], call: ToolCall): Option[ToolResult] =
    {
        val ctx = call.ctx
        val label = targets.map(_.displayPath.getOrElse(toolName)).mkString(" + ")
        val promptTargets = targets.map { target =>
            PermissionPromptTarget(
                key     = target.grantKey,
                label   = target.displayPath.getOrElse(toolName),
                kind    = target.kind,
                fullURL = target.fullURL,
                reason  = target.reason
            )
        }
        TraceLogger.info(ctx.traceId, "permission_prompt",
            Map("tool" -> toolName, "path" -> label))
        ctx.permissions.coordinator.request(toolName, Some(label), grantOptions, ctx.onEvent,
            targets = promptTargets) match
        {
            case granted: GrantDecision.Granted =>
                TraceLogger.info(ctx.traceId, "permission_decision",
                    Map("tool" -> toolName, "decision" -> granted.toString))
                targets.foreach { target =>
                    val scoped: GrantDecision.Granted = GrantDecision.Granted(
                        ttl        = effectiveTTL(target, granted.ttl),
                        pathPrefix = granted.pathPrefix.filter(_.nonEmpty).orElse(target.defaultPrefix)
                    )
                    ctx.permissions.scopeStore.addGrant(ctx.session.id, toolName, scoped)
                }
                None

            case GrantDecision.PerTarget(decisions) =>
                val ttlByKey = decisions.map(decision => decision.key -> decision.ttl).toMap
                var grantedCount = 0
                targets.foreach { target =>
                    ttlByKey.getOrElse(target.grantKey, None).foreach { ttl =>
                        ctx.permissions.scopeStore.addGrant(ctx.session.id, toolName,
                            GrantDecision.Granted(effectiveTTL(target, ttl), target.defaultPrefix))
                        grantedCount += 1
                    }
                }
                val denied = targets.filter(target => ttlByKey.get(target.grantKey).flatten.isEmpty)
                TraceLogger.info(ctx.traceId, "permission_decision",
                    Map(
                        "tool"    -> toolName,
                        "decision" -> "PerTarget",
                        "granted" -> grantedCount.toString,
                        "denied"  -> denied.size.toString
                    ))
                if (denied.isEmpty) None
                else permissionDenied(denied.map(_.displayPath.getOrElse(toolName)).mkString(" + "))

            case GrantDecision.Denied =>
                TraceLogger.info(ctx.traceId, "permission_decision",
                    Map("tool" -> toolName, "decision" -> "Denied"))
                permissionDenied(label)
        }
    }

    /**
     *  Restricts suspicious-URL approvals to one use regardless of the selected TTL.
     *  Their grant key is host-wide, so a persistent grant would weaken the
     *  exfiltration friction the prompt is meant to provide.
     *  @param target  Permission target being granted.
     *  @param ttl     User-selected grant duration.
     *  @return        Effective grant duration stored for the target.
     */
    private def effectiveTTL(target: PermissionTarget, ttl: GrantTTL): GrantTTL =
        if (target.kind == PermissionTargetKind.SuspiciousURL) GrantTTL.Once else ttl

    /**
     *  Builds the short-circuit result for a denied permission request.
     *  @param label  Denied target label or labels.
     *  @return       Permission-denied tool result.
     */
    private def permissionDenied(label: String): Option[ToolResult] =
        Some(ToolResult(status = ToolStatus.Err(
            code    = ErrorCode.PermissionDenied,
            message = s"Permission denied for $label"
        )))
}
