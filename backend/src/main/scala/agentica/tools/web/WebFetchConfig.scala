package agentica.tools.web

/**
 *  Runtime settings for `web_fetch`.
 *  @param allowPdfTextFallback  Whether PDFs may use PDFBox text extraction when no vision-capable provider exists.
 */
case class WebFetchConfig(
    allowPdfTextFallback: Boolean = true
)
