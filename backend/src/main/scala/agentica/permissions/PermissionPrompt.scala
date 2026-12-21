package agentica.permissions

/**
 *  UI-facing category of a permission target.
 *  @param wire  Stable lowercase wire value emitted in permission events.
 */
enum PermissionTargetKind(val wire: String)
{
    /** Unclassified permission target. */
    case Generic extends PermissionTargetKind("generic")
    /** First-seen web destination boundary. */
    case Domain extends PermissionTargetKind("domain")
    /** Workspace document download. */
    case Download extends PermissionTargetKind("download")
    /** Web URL whose path or query may carry sensitive material. */
    case SuspiciousURL extends PermissionTargetKind("suspicious_url")
    /** Session memory write key. */
    case MemoryKey extends PermissionTargetKind("memory_key")
}

/**
 *  UI-facing description of one missing permission target.
 *  @param key      Stable target key echoed back in the user's decision.
 *  @param label    Short target label safe to show in the modal.
 *  @param kind     UI-facing target category.
 *  @param fullURL  Complete URL behind the expandable disclosure, when applicable.
 *  @param reason   Short warning reason that does not include the suspicious value.
 */
case class PermissionPromptTarget(
    key:     String,
    label:   String,
    kind:    PermissionTargetKind,
    fullURL: Option[String],
    reason:  Option[String]
)

/**
 *  User decision for one permission target.
 *  @param key  Stable target key from [[PermissionPromptTarget]].
 *  @param ttl  Approved grant duration; `None` denies this target.
 */
case class PermissionTargetDecision(
    key: String,
    ttl: Option[GrantTTL]
)
