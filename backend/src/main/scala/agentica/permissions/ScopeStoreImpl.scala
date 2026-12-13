package agentica.permissions

import agentica.dal.DBManager
import agentica.dal.PermissionGrant
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import scalasql.core.SqlStr.SqlStringSyntax
import scalasql.dialects.SqliteDialect.*

/**
 *  ScalaSQL-backed implementation of [[ScopeStore]].
 *  Stores permission grants in the SQLite `permission_grants` table.
 *  All operations are synchronous and borrow a pooled connection per unit of work.
 *  @param dbm  Database access coordinator supplying per-operation connections.
 */
class ScopeStoreImpl(private val dbm: DBManager) extends ScopeStore
{
    /**
     *  Compatibility constructor adapting a legacy connection factory.
     *  Test stubs that override every method may pass `() => null`; the factory
     *  is only invoked lazily when a real database operation runs.
     *  @param conn  Factory function that returns a JDBC connection.
     */
    def this(conn: () => Connection) = this(DBManager.forConnectionFactory(conn))

    /**
     *  Creates the `permission_grants` table if it does not already exist.
     */
    def init(): Unit =
    {
        dbm.withDb { db =>
            db.updateRaw("""
                CREATE TABLE IF NOT EXISTS permission_grants (
                    id          TEXT PRIMARY KEY,
                    session_id  TEXT,
                    tool_set    TEXT NOT NULL,
                    path_prefix TEXT,
                    ttl         TEXT NOT NULL,
                    created_at  TEXT NOT NULL
                )
            """)
        }
    }

    /**
     *  Checks whether a valid grant exists for the given tool and path.
     *  Matches on exact tool name or wildcard family (`files_*`).
     *  Global grants (`session_id IS NULL`) are also matched.
     *  @param sessionId  Current session identifier.
     *  @param toolName   Canonical tool name, e.g. `"files_write"`.
     *  @param path       Absolute resolved path the tool intends to access.
     *  @return           `true` if a non-expired grant covers this tool and path.
     */
    def hasGrant(sessionId: String, toolName: String, path: String): Boolean =
    {
        val family = toolName.split('_').headOption.getOrElse("") + "_*"
        dbm.withDb { db =>
            val prefixes = db.run(
                PermissionGrant.select
                    .filter(g =>
                        (g.sessionId === Option(sessionId) || g.sessionId.isEmpty) &&
                        (g.toolSet === toolName || g.toolSet === family)
                    )
                    .map(_.pathPrefix)
            )
            prefixes.exists(prefix => prefix.forall(p => path.startsWith(p)))
        }
    }

    /**
     *  Records a new grant returned from the permission modal.
     *  For `Once` TTL, the record is inserted but consumed after first use.
     *  @param sessionId  Owning session.
     *  @param toolName   Canonical tool name.
     *  @param decision   Approved decision carrying TTL and optional path prefix.
     */
    def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit =
    {
        val sid = decision.ttl match
        {
            case GrantTTL.Always => None
            case _               => Some(sessionId)
        }
        val grant = PermissionGrant[scalasql.core.Sc](
            id         = UUID.randomUUID().toString,
            sessionId  = sid,
            toolSet    = toolName,
            pathPrefix = decision.pathPrefix,
            ttl        = decision.ttl,
            createdAt  = Instant.now().toString
        )
        dbm.withDb { db =>
            db.run(PermissionGrant.insert.columns(
                _.id         := grant.id,
                _.sessionId  := grant.sessionId,
                _.toolSet    := grant.toolSet,
                _.pathPrefix := grant.pathPrefix,
                _.ttl        := grant.ttl,
                _.createdAt  := grant.createdAt
            ))
        }
    }

    /**
     *  Removes all `Once`-scoped grants consumed by this tool call.
     *  Called immediately after a successful `Once`-scoped execution.
     *  Uses raw SQL because the column-concatenated LIKE predicate is outside
     *  the typed DSL's scope.
     *  @param sessionId  Owning session.
     *  @param toolName   Canonical tool name.
     *  @param path       Absolute resolved path that was used.
     */
    def consumeOnce(sessionId: String, toolName: String, path: String): Unit =
        dbm.withDb { db =>
            db.updateSql(
                sql"""DELETE FROM permission_grants
                      WHERE session_id = $sessionId AND tool_set = $toolName AND ttl = 'Once'
                      AND (path_prefix IS NULL OR $path LIKE path_prefix || '%')"""
            )
        }

    /**
     *  Removes all grants owned by the given session (called on session delete).
     *  @param sessionId  Session whose grants should be purged.
     */
    def deleteForSession(sessionId: String): Unit =
        dbm.withDb { db =>
            db.run(PermissionGrant.delete(_.sessionId === Option(sessionId)))
        }
}
