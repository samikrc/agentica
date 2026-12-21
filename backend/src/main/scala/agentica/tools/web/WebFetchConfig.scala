package agentica.tools.web

/**
 *  Runtime settings for `web_fetch`.
 *  @param allowPDFTextFallback  Whether PDFs may use PDFBox text extraction when no vision-capable provider exists.
 *  @param trustedDomains        User-configured domains that skip the first-seen-domain prompt; subdomains match.
 *  @param trustPopularDomains   Whether the embedded Tranco top-10,000 seed suppresses domain prompts.
 *  @param researchMode          Whether this session allows all public web domains without domain prompts.
 *  @param userNamedDomains      Domains the user explicitly named in this session's messages, trusted for the session.
 */
case class WebFetchConfig(
    allowPDFTextFallback: Boolean = true,
    trustedDomains:       Set[String] = Set.empty,
    trustPopularDomains:  Boolean = false,
    researchMode:         Boolean = false,
    userNamedDomains:     Set[String] = Set.empty
)
