package agentica.server

import agentica.secrets.{APIKeyService, APIKeySlugs}
import agentica.settings.{AppSettings, SettingsStore}
import cask.*
import scala.util.control.NonFatal

/**
 *  Authenticated routes for writing and clearing provider API keys.
 *
 *  @param settingsStore    Settings store used to return the refreshed masked view.
 *  @param apiKeyService    Provider key resolution/write service.
 *  @param authValidator    Request authorization function, injectable for tests.
 *  @param onSettingsSaved  Callback invoked after a key change for runtime provider refresh.
 */
class SecretRoutes(
    settingsStore:    SettingsStore,
    apiKeyService:    APIKeyService,
    authValidator:    Request => Either[String, Unit] = Auth.validate,
    onSettingsSaved:  AppSettings => Unit = _ => ()
) extends MainRoutes
{
    /**
     *  Returns a JSON response for the refreshed masked settings view.
     *
     *  @return  JSON HTTP response.
     */
    private def maskedSettingsResponse(): Response[Response.Data] =
    {
        val settings = settingsStore.load()
        val masked   = apiKeyService.maskedSettings(settings)
        Response(masked.render(), headers = Seq("Content-Type" -> "application/json"))
    }

    /**
     *  Handles provider key PUT/DELETE requests for one slug.
     *
     *  @param slug     Provider slug.
     *  @param request  Authenticated request.
     *  @return         Refreshed masked settings, or an error response.
     */
    @cask.route("/keys/:slug", methods = Seq("put", "delete", "options"))
    def keyRoute(slug: String, request: Request): Response[Response.Data] =
    {
        RouteSupport.withAuth(request, authValidator) {
            val method = request.exchange.getRequestMethod.toString.toUpperCase(java.util.Locale.ROOT)
            if (!APIKeySlugs.isValid(slug))
                Response("""{"error":"unknown key slug"}""", statusCode = 400,
                    headers = Seq("Content-Type" -> "application/json"))
            else if (method == "DELETE")
                handleDelete(slug)
            else
                handlePut(slug, request)
        }
    }

    /**
     *  Writes a provider key and returns the refreshed masked settings.
     *
     *  @param slug     Provider slug.
     *  @param request  Authenticated request whose JSON body contains `value`.
     *  @return         Refreshed masked settings, or an error response.
     */
    private def handlePut(slug: String, request: Request): Response[Response.Data] =
    {
        val value =
            try ujson.read(request.text()).obj.get("value").map(_.str).getOrElse("")
            catch { case NonFatal(_) => "" }
        if (value.trim.isEmpty)
            Response("""{"error":"value is required"}""", statusCode = 400,
                headers = Seq("Content-Type" -> "application/json"))
        else
        {
            try
            {
                apiKeyService.put(slug, value)
                onSettingsSaved(settingsStore.load())
                maskedSettingsResponse()
            }
            catch
            {
                case NonFatal(t) =>
                    Response(ujson.Obj("error" -> Option(t.getMessage).getOrElse(t.getClass.getSimpleName)).render(),
                        statusCode = 500, headers = Seq("Content-Type" -> "application/json"))
            }
        }
    }

    /**
     *  Clears a provider key and returns the refreshed masked settings.
     *
     *  @param slug  Provider slug.
     *  @return      Refreshed masked settings, or an error response.
     */
    private def handleDelete(slug: String): Response[Response.Data] =
    {
        try
        {
            apiKeyService.delete(slug)
            onSettingsSaved(settingsStore.load())
            maskedSettingsResponse()
        }
        catch
        {
            case NonFatal(t) =>
                Response(ujson.Obj("error" -> Option(t.getMessage).getOrElse(t.getClass.getSimpleName)).render(),
                    statusCode = 500, headers = Seq("Content-Type" -> "application/json"))
        }
    }

    initialize()
}
