package agentica.dal

import scalasql.Table
import scalasql.core.Sc
import upickle.default.*

/**
 *  Row entity for the `sessions` table.
 *  Instantiated at [[scalasql.core.Sc]] the row doubles as the domain model exposed
 *  through the `agentica.session` type alias.
 *  @param id              Unique session identifier (UUID).
 *  @param title           Human-readable session title.
 *  @param createdAt       ISO-8601 creation timestamp.
 *  @param updatedAt       ISO-8601 last-updated timestamp.
 *  @param model           LLM model name used for this session.
 *  @param rootPath        Optional filesystem path set as the session working directory.
 *  @param lastResponseId  ID of the last Responses API response, used to thread
 *                         stateful multi-turn conversations within the session.
 *  @param workspaceKind   Workspace ownership kind: `user` or `ephemeral`.
 *  @param researchMode    Whether this session allows all public web domains without domain prompts.
 *  @param projectId       Optional project grouping identifier; `None` means Ungrouped.
 *  @tparam T  Column type constructor: [[scalasql.core.Sc]] for rows, `Expr` for queries.
 */
case class Session[T[_]](
    id:             T[String],
    title:          T[String],
    createdAt:      T[String],
    updatedAt:      T[String],
    model:          T[String],
    rootPath:       T[Option[String]],
    lastResponseId: T[Option[String]],
    workspaceKind:  T[String],
    researchMode:   T[Int],
    projectId:      T[Option[String]]
)

/**
 *  ScalaSQL table mapping and JSON codecs for [[Session]].
 */
object Session extends Table[Session]
{
    override def tableName = "sessions"

    /**
     *  Constructs a session row, defaulting the optional response-chain id.
     *  @param id              Unique session identifier.
     *  @param title           Human-readable session title.
     *  @param createdAt       ISO-8601 creation timestamp.
     *  @param updatedAt       ISO-8601 last-updated timestamp.
     *  @param model           LLM model name used for this session.
     *  @param rootPath        Optional session working-directory path.
     *  @param lastResponseId  Optional Responses API response id.
     *  @param workspaceKind   Workspace ownership kind.
     *  @param researchMode    Whether this session allows all public web domains without domain prompts.
     *  @param projectId       Optional project grouping identifier; `None` means Ungrouped.
     *  @return                The constructed [[Session]] row.
     */
    def apply(
        id:             String,
        title:          String,
        createdAt:      String,
        updatedAt:      String,
        model:          String,
        rootPath:       Option[String],
        lastResponseId: Option[String] = None,
        workspaceKind:  String = agentica.workspace.WorkspaceKind.User.value,
        researchMode:   Int = 0,
        projectId:      Option[String] = None
    ): Session[Sc] = new Session[Sc](id, title, createdAt, updatedAt, model, rootPath, lastResponseId, workspaceKind, researchMode, projectId)

    /**
     *  upickle codec preserving the historical camelCase JSON field names.
     *  Hand-written because upickle macros misread the higher-kinded `Sc` type
     *  constructor as a collection constructor during derivation.
     */
    given ReadWriter[Session[Sc]] = readwriter[ujson.Value].bimap(
        s => ujson.Obj(
            "id"             -> s.id,
            "title"          -> s.title,
            "createdAt"      -> s.createdAt,
            "updatedAt"      -> s.updatedAt,
            "model"          -> s.model,
            "rootPath"       -> s.rootPath.map(ujson.Str(_)).getOrElse(ujson.Null),
            "lastResponseId" -> s.lastResponseId.map(ujson.Str(_)).getOrElse(ujson.Null),
            "workspaceKind"  -> s.workspaceKind,
            "researchMode"   -> ujson.Bool(s.researchMode != 0),
            "projectId"      -> s.projectId.map(ujson.Str(_)).getOrElse(ujson.Null)
        ),
        json => Session(
            id             = json("id").str,
            title          = json("title").str,
            createdAt      = json("createdAt").str,
            updatedAt      = json("updatedAt").str,
            model          = json("model").str,
            rootPath       = json.obj.get("rootPath").flatMap(_.strOpt),
            lastResponseId = json.obj.get("lastResponseId").flatMap(_.strOpt),
            workspaceKind  = json.obj.get("workspaceKind").flatMap(_.strOpt)
                .map(agentica.workspace.WorkspaceKind.normalize)
                .getOrElse(agentica.workspace.WorkspaceKind.User.value),
            researchMode   = json.obj.get("researchMode").flatMap(_.boolOpt).map(if (_) 1 else 0).getOrElse(0),
            projectId      = json.obj.get("projectId").flatMap(_.strOpt)
        )
    )
}
