package agentica.web.search

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import scala.util.control.NonFatal

/** Internal OpenSearch candidate shared by Wikipedia parser methods within this package. */
private[search] case class WikiCandidate(title: String, url: String, description: String, position: Int)

/**
 *  Keyless Wikipedia search adapter using OpenSearch followed by one bounded extract query.
 *  The follow-up query batches all candidate titles, so broad queries cannot create
 *  unbounded per-title network fan-out.
 *  @param endpoint     Wikipedia API endpoint, injectable so tests can use a local server.
 *  @param articleBase  Base URL used when OpenSearch does not supply an article URL.
 */
class WikipediaEngine(
    endpoint: String = WikipediaEngine.DefaultEndpoint,
    articleBase: String = WikipediaEngine.DefaultArticleBase
) extends SearchEngine
{
    override def name: String = "wikipedia"
    override def access: SearchAccess = SearchAccess.Keyless
    override def supportsDomain: Boolean = false
    override def isAvailable(config: WebSearchConfig): Boolean = true

    /**
     *  Builds a fallback Wikipedia article URL from an article title.
     *  @param title  Article title returned by OpenSearch.
     *  @return       Encoded article URL.
     */
    private def articleURL(title: String): String =
        articleBase + URLEncoder.encode(title.replace(' ', '_'), StandardCharsets.UTF_8).replace("+", "%20")

    /**
     *  Decodes a response body as UTF-8 text.
     *  @param response  HTTP response.
     *  @return          UTF-8 response body.
     */
    private def responseBody(response: requests.Response): String =
        new String(response.bytes, StandardCharsets.UTF_8)

    /**
     *  Parses the OpenSearch API response into candidate articles.
     *  @param body        OpenSearch JSON body.
     *  @param maxResults  Maximum candidates retained.
     *  @return            Candidate articles or a safe parse failure.
     */
    private[search] def parseOpenSearch(body: String, maxResults: Int): Either[SearchFailure, List[WikiCandidate]] =
    {
        try
        {
            val root = ujson.read(body).arr.toList
            if (root.length < 4) Left(SearchEngineSupport.malformed(name, "OpenSearch response has fewer than four arrays"))
            else
            {
                val titles       = root(1).arr.map(_.str).toList
                val descriptions = root(2).arr.map(_.str).toList
                val urls         = root(3).arr.map(_.str).toList
                val candidates = titles.zipWithIndex.take(maxResults).map { case (title, index) =>
                    WikiCandidate(
                        title       = SearchEngineSupport.cleanText(title),
                        url         = urls.lift(index).filter(_.nonEmpty).getOrElse(articleURL(title)),
                        description = descriptions.lift(index).getOrElse(""),
                        position    = index + 1
                    )
                }.filter(candidate => candidate.title.nonEmpty && URLCanonicalizer.canonicalize(candidate.url).nonEmpty)
                Right(candidates)
            }
        }
        catch
        {
            case NonFatal(error) => Left(SearchEngineSupport.malformed(name, error.getMessage))
        }
    }

    /**
     *  Combines OpenSearch candidates with a batched extract API response.
     *  Pages with no extract or with disambiguation markers are omitted.
     *  @param candidates  Candidate articles from OpenSearch.
     *  @param body        Extract API JSON body.
     *  @param maxResults  Maximum results retained.
     *  @return            Ranked Wikipedia results or a safe parse failure.
     */
    private[search] def parseExtracts(candidates: List[WikiCandidate], body: String, maxResults: Int): Either[SearchFailure, List[SearchResult]] =
    {
        try
        {
            val pages = ujson.read(body).obj
                .get("query")
                .flatMap(_.obj.get("pages"))
                .map(_.arr.toList)
                .getOrElse(Nil)
            val extracts = pages.flatMap { page =>
                val fields = page.obj
                val extract = fields.get("extract").map(_.str).getOrElse("")
                val disambiguation = fields.get("pageprops").exists(_.obj.contains("disambiguation")) ||
                    extract.toLowerCase.contains("may refer to:")
                fields.get("title").map(_.str.toLowerCase -> (extract, disambiguation))
            }.toMap

            val results = candidates.flatMap { candidate =>
                extracts.get(candidate.title.toLowerCase).flatMap { case (extract, disambiguation) =>
                    val cleaned = SearchEngineSupport.cleanSnippet(extract)
                    if (cleaned.isEmpty || disambiguation) None
                    else Some(SearchResult(candidate.title, candidate.url, cleaned, name, candidate.position))
                }
            }.take(maxResults)
            Right(results)
        }
        catch
        {
            case NonFatal(error) => Left(SearchEngineSupport.malformed(name, error.getMessage))
        }
    }

    /**
     *  Executes the two-step bounded Wikipedia search.
     *  @param query       User query.
     *  @param maxResults  Maximum results requested.
     *  @param config      Web-search configuration snapshot, unused by this keyless engine.
     *  @return            Ranked results or a classified failure.
     */
    override def search(query: String, maxResults: Int, config: WebSearchConfig): SearchEngineOutcome =
    {
        try
        {
            val openResponse = requests.get(
                url = endpoint,
                params = Map(
                    "action"    -> "opensearch",
                    "search"    -> query,
                    "limit"     -> maxResults.toString,
                    "namespace" -> "0",
                    "format"    -> "json"
                ),
                headers = SearchEngineSupport.KeylessHeaders,
                readTimeout = WikipediaEngine.ReadTimeoutMs,
                connectTimeout = WikipediaEngine.ConnectTimeoutMs,
                maxRedirects = 3,
                check = false
            )
            val openBody = responseBody(openResponse)
            if (openResponse.statusCode != 200) {
                SearchEngineOutcome.Failed(SearchEngineSupport.failureForStatus(name, openResponse.statusCode, openBody, keyed = false))
            }
            else
            {
                parseOpenSearch(openBody, maxResults) match
                {
                    case Left(failure) => SearchEngineOutcome.Failed(failure)
                    case Right(Nil)    => SearchEngineOutcome.Results(Nil)
                    case Right(candidates) =>
                        val extractResponse = requests.get(
                            url = endpoint,
                            params = Map(
                                "action"        -> "query",
                                "prop"          -> "extracts|pageprops",
                                "exintro"       -> "true",
                                "explaintext"   -> "true",
                                "redirects"     -> "1",
                                "titles"        -> candidates.map(_.title).mkString("|"),
                                "format"        -> "json",
                                "formatversion" -> "2"
                            ),
                            headers = SearchEngineSupport.KeylessHeaders,
                            readTimeout = WikipediaEngine.ReadTimeoutMs,
                            connectTimeout = WikipediaEngine.ConnectTimeoutMs,
                            maxRedirects = 3,
                            check = false
                        )
                        val extractBody = responseBody(extractResponse)
                        if (extractResponse.statusCode != 200) {
                            SearchEngineOutcome.Failed(SearchEngineSupport.failureForStatus(name, extractResponse.statusCode, extractBody, keyed = false))
                        }
                        else
                        {
                            parseExtracts(candidates, extractBody, maxResults) match
                            {
                                case Left(failure)  => SearchEngineOutcome.Failed(failure)
                                case Right(results) => SearchEngineOutcome.Results(results)
                            }
                        }
                }
            }
        }
        catch
        {
            case NonFatal(error) => SearchEngineOutcome.Failed(SearchEngineSupport.failureForException(name, error))
        }
    }
}

/** Constants for [[WikipediaEngine]]. */
object WikipediaEngine
{
    /** Production English Wikipedia API endpoint. */
    val DefaultEndpoint = "https://en.wikipedia.org/w/api.php"
    /** Production English Wikipedia article base URL. */
    val DefaultArticleBase = "https://en.wikipedia.org/wiki/"
    /** Per-engine read timeout in milliseconds. */
    val ReadTimeoutMs = 5000
    /** Per-engine connect timeout in milliseconds. */
    val ConnectTimeoutMs = 2500
}
