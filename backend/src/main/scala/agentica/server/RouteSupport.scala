package agentica.server

import cask.*

/** Shared CORS and bearer-auth response helpers for server route classes. */
private[server] object RouteSupport
{
    /** CORS headers applied to authenticated route responses. */
    val CORSHeaders: Seq[(String, String)] = Seq(
        "Access-Control-Allow-Origin"  -> "*",
        "Access-Control-Allow-Methods" -> "GET, POST, PUT, PATCH, DELETE, OPTIONS",
        "Access-Control-Allow-Headers" -> "Authorization, Content-Type"
    )

    /**
     *  Adds the shared cross-origin headers to a response.
     *
     *  @param response  Original response.
     *  @return          Response with CORS headers.
     */
    def withCORS(response: Response[Response.Data]): Response[Response.Data] =
        response.copy(headers = response.headers ++ CORSHeaders)

    /**
     *  Short-circuits OPTIONS preflight requests and validates bearer auth.
     *
     *  @param request        Incoming request.
     *  @param authValidator  Request authorization function.
     *  @param body           Route body executed for authenticated requests.
     *  @return               Route response or an auth error.
     */
    def withAuth(
        request: Request,
        authValidator: Request => Either[String, Unit] = Auth.validate
    )(body: => Response[Response.Data]): Response[Response.Data] =
    {
        if (request.exchange.getRequestMethod.toString == "OPTIONS")
            Response("", statusCode = 204, headers = CORSHeaders)
        else
            authValidator(request) match
            {
                case Left(error) =>
                    withCORS(Response(s"""{"error":"$error"}""", statusCode = 401,
                        headers = Seq("Content-Type" -> "application/json")))
                case Right(_) => withCORS(body)
            }
    }
}
