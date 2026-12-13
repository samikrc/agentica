package agentica.dal

import agentica.permissions.GrantTTL
import scalasql.Table
import scalasql.core.Sc

/**
 *  Row entity for the `permission_grants` table.
 *  @param id          Unique grant identifier (UUID).
 *  @param sessionId   Owning session; SQL NULL means a global cross-session grant.
 *  @param toolSet     Tool or tool family this grant covers, e.g. `files_write` or `files_*`.
 *  @param pathPrefix  Path prefix restriction; SQL NULL means any path within the sandbox.
 *  @param ttl         Expiry policy, stored as the enum case name.
 *  @param createdAt   ISO-8601 creation timestamp.
 *  @tparam T  Column type constructor: [[scalasql.core.Sc]] for rows, `Expr` for queries.
 */
case class PermissionGrant[T[_]](
    id:         T[String],
    sessionId:  T[Option[String]],
    toolSet:    T[String],
    pathPrefix: T[Option[String]],
    ttl:        T[GrantTTL],
    createdAt:  T[String]
)

/**
 *  ScalaSQL table mapping for [[PermissionGrant]].
 */
object PermissionGrant extends Table[PermissionGrant]
{
    override def tableName = "permission_grants"
}
