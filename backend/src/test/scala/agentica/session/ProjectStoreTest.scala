package agentica.session

import agentica.dal.DBManager
import org.scalatest.funsuite.AnyFunSuite
import java.sql.{Connection, DriverManager}

/** Unit tests for project persistence and session membership. */
class ProjectStoreTest extends AnyFunSuite
{
    test("project CRUD persists names and timestamps") {
        withStores { (sessions, projects) =>
            val alpha = projects.create("Alpha")
            val beta = projects.create("Beta")
            assert(projects.list().map(_.name).toSet == Set("Alpha", "Beta"))
            assert(projects.get(alpha.id).exists(_.name == "Alpha"))

            projects.updateName(alpha.id, "Alpha Renamed")
            assert(projects.get(alpha.id).exists(_.name == "Alpha Renamed"))
            assert(projects.get(alpha.id).get.updatedAt >= alpha.updatedAt)

            projects.delete(beta.id)
            assert(projects.get(beta.id).isEmpty)
            assert(projects.list().map(_.name) == List("Alpha Renamed"))
        }
    }

    test("sessions can move between projects and Ungrouped") {
        withStores { (sessions, projects) =>
            val project = projects.create("Work")
            val session = sessions.create("Session", "model", None)
            assert(session.projectId.isEmpty)
            assert(sessions.get(session.id).get.projectId.isEmpty)

            val beforeMove = sessions.get(session.id).get.updatedAt
            sessions.updateProject(session.id, Some(project.id))
            assert(sessions.get(session.id).get.projectId.contains(project.id))
            assert(sessions.get(session.id).get.updatedAt == beforeMove)

            sessions.updateProject(session.id, None)
            assert(sessions.get(session.id).get.projectId.isEmpty)
        }
    }

    test("deleting a project keeps its sessions and moves them to Ungrouped") {
        withStores { (sessions, projects) =>
            val project = projects.create("Work")
            val first = sessions.create("First", "model", None, projectId = Some(project.id))
            val second = sessions.create("Second", "model", None, projectId = Some(project.id))

            projects.delete(project.id)

            assert(sessions.get(first.id).isDefined)
            assert(sessions.get(second.id).isDefined)
            assert(sessions.get(first.id).get.projectId.isEmpty)
            assert(sessions.get(second.id).get.projectId.isEmpty)
        }
    }

    /** Runs `f` against an in-memory SQLite database with both stores initialized. */
    private def withStores(f: (SessionStore, ProjectStore) => Unit): Unit =
    {
        Class.forName("org.sqlite.JDBC")
        val realConn = DriverManager.getConnection("jdbc:sqlite::memory:")
        val pragma = realConn.createStatement()
        try pragma.execute("PRAGMA foreign_keys = ON")
        finally pragma.close()
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            realConn.getClass.getClassLoader,
            Array(classOf[Connection]),
            (_, method, args) =>
                if (method.getName == "close") null
                else if (args == null) method.invoke(realConn)
                else method.invoke(realConn, args*)
        ).asInstanceOf[Connection]
        val dbm = DBManager.forConnectionFactory(() => proxy)
        val sessions = SessionStore(dbm)
        val projects = ProjectStore(dbm)
        projects.init()
        sessions.init()
        f(sessions, projects)
    }
}
