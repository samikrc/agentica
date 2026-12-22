package agentica.dal

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import java.io.PrintWriter
import java.sql.Connection
import java.util.logging.Logger as JULogger
import javax.sql.DataSource
import scalasql.DbApi
import scalasql.dialects.SqliteDialect.*

/**
 *  Database access coordinator backed by a [[javax.sql.DataSource]].
 *  Exposes the ScalaSQL client for transactional units of work plus helpers that
 *  borrow and return a pooled connection per call, keeping every operation
 *  thread-safe under the backend's heavily concurrent virtual-thread workload.
 *  @param dataSource  Underlying connection source; typically a Hikari pool in
 *                     production or a lightweight factory adapter in tests.
 */
class DBManager(val dataSource: DataSource)
{
    /**
     *  The ScalaSQL client over the underlying data source.
     *  Used directly for transactional units of work via [[inTransaction]].
     */
    lazy val dbClient: scalasql.DbClient.DataSource =
        scalasql.DbClient.DataSource(dataSource, config = new scalasql.Config {})

    /**
     *  Runs a single unit of work on a freshly borrowed auto-commit connection,
     *  returning the connection to the pool afterwards.
     *  Unlike a shared auto-commit connection this is safe under concurrency,
     *  because JDBC connections are not thread-safe and must not be shared.
     *  @param f  The database operations to execute.
     *  @tparam T  Result type produced by the unit of work.
     *  @return   The result of `f`.
     */
    def withDb[T](f: DbApi => T): T =
    {
        val api = dbClient.getAutoCommitClientConnection
        try f(api)
        finally api.close()
    }

    /**
     *  Runs one or more operations inside a single transaction.
     *  The transaction commits when `f` returns normally and rolls back on error.
     *  @param f  The database operations to execute atomically.
     *  @tparam T  Result type produced by the transaction.
     *  @return   The result of `f`.
     */
    def inTransaction[T](f: DbApi => T): T = dbClient.transaction(db => f(db))
}

/**
 *  Factory methods for [[DBManager]] instances backed either by the production
 *  SQLite database file or by a legacy connection factory.
 */
object DBManager
{
    /**
     *  Builds a HikariCP-pooled [[DBManager]] over the given SQLite database file.
     *  @param dbPath    Filesystem path of the SQLite database.
     *  @param poolSize  Maximum number of pooled connections.
     *  @return          A pooled [[DBManager]] with foreign keys enforced.
     */
    def forSqliteFile(dbPath: String, poolSize: Int = 4): DBManager =
    {
        val config = HikariConfig()
        config.setJdbcUrl(s"jdbc:sqlite:$dbPath")
        config.setMaximumPoolSize(poolSize)
        config.addDataSourceProperty("foreign_keys", "true")
        new DBManager(HikariDataSource(config))
    }

    /**
     *  Builds a [[DBManager]] delegating connection acquisition to a legacy
     *  factory function.
     *  The factory is only invoked lazily per unit of work, so test stubs that
     *  pass `() => null` and override every method never trigger it.
     *  @param conn  Factory function returning a JDBC connection.
     *  @return      A [[DBManager]] whose data source delegates to `conn`.
     */
    def forConnectionFactory(conn: () => Connection): DBManager =
        new DBManager(new FactoryDataSource(conn))

    /**
     *  Minimal [[javax.sql.DataSource]] adapter over a connection factory.
     *  Only `getConnection` variants are supported; all other methods throw.
     *  @param conn  Factory function returning a JDBC connection.
     */
    private class FactoryDataSource(conn: () => Connection) extends DataSource
    {
        override def getConnection(): Connection = conn()

        override def getConnection(username: String, password: String): Connection = conn()

        override def getLogWriter: PrintWriter = throw new UnsupportedOperationException

        override def setLogWriter(out: PrintWriter): Unit = throw new UnsupportedOperationException

        override def setLoginTimeout(seconds: Int): Unit = throw new UnsupportedOperationException

        override def getLoginTimeout: Int = throw new UnsupportedOperationException

        override def getParentLogger: JULogger = throw new UnsupportedOperationException

        override def unwrap[T](iface: Class[T]): T = throw new UnsupportedOperationException

        override def isWrapperFor(iface: Class[?]): Boolean = false
    }
}
