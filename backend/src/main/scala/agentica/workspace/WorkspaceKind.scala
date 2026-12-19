package agentica.workspace

/** Session workspace ownership kinds persisted in `sessions.workspace_kind`. */
enum WorkspaceKind(val value: String)
{
    /** A workspace explicitly chosen by the user. */
    case User extends WorkspaceKind("user")

    /** An Agentica-owned temporary workspace that can expire. */
    case Ephemeral extends WorkspaceKind("ephemeral")
}

/** Conversion helpers for persisted [[WorkspaceKind]] values. */
object WorkspaceKind
{
    /**
     *  Parses a persisted workspace-kind value.
     *  @param value  Raw stored value.
     *  @return       `ephemeral` for that value, otherwise `user`.
     */
    def fromString(value: String): WorkspaceKind =
        if (Option(value).map(_.trim.toLowerCase).contains(Ephemeral.value)) Ephemeral else User

    /**
     *  Normalizes a persisted workspace-kind value.
     *  @param value  Raw stored value.
     *  @return       `ephemeral` or `user`.
     */
    def normalize(value: String): String = fromString(value).value

    /**
     *  Reports whether a persisted workspace kind is ephemeral.
     *  @param value  Raw stored value.
     *  @return       `true` for the ephemeral kind.
     */
    def isEphemeral(value: String): Boolean = fromString(value) == Ephemeral
}
