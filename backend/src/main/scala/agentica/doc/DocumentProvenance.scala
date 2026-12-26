package agentica.doc

import agentica.search.TextExtractor
import agentica.util.SecureFiles
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}
import scala.util.control.NonFatal

/**
 *  Naming-convention helpers for vision-converted documents/images and their
 *  Markdown siblings. The conversion tools write `<stem>.md` beside a source
 *  `<stem>.pdf`, `<stem>.docx`, `<stem>.pptx`, or supported image; citation
 *  attribution uses that relationship to present one canonical source name to the model.
 */
object DocumentProvenance
{
    /** Extensions that can be sources of converted Markdown. */
    private val SourceExtensions: List[String] =
        List(".pdf", ".docx", ".pptx") ++ ImageNormalizer.ImageExtensions.toList.sorted.map("." + _)

    /**
     *  Whether a path names a supported convertible document or image.
     *
     *  @param path  Path to inspect.
     *  @return      `true` for office-document and image names, case-insensitively.
     */
    def isConvertibleDocument(path: Path): Boolean =
    {
        val name = path.getFileName.toString.toLowerCase
        SourceExtensions.exists(name.endsWith)
    }

    /**
     *  Returns the conventional converted Markdown sibling for an convertible document.
     *
     *  @param documentPath  Source document path.
     *  @return              `<stem>.md` beside the document, or `None` when the
     *                       path is not a supported convertible document name.
     */
    def markdownSiblingFor(documentPath: Path): Option[Path] =
    {
        if (!isConvertibleDocument(documentPath)) None
        else
        {
            val name   = documentPath.getFileName.toString
            val stem   = name.substring(0, name.lastIndexOf('.'))
            val parent = Option(documentPath.getParent).getOrElse(Paths.get(""))
            Some(parent.resolve(stem + ".md"))
        }
    }

    /**
     *  Whether a Markdown sibling is at least as new as its source document.
     *  Converted Markdown is freshness-based; a stale sibling may describe an
     *  older document revision, so page attribution derived from it must fail
     *  closed rather than cite pages in the current source.
     *
     *  @param markdownPath  Candidate converted Markdown file.
     *  @param sourcePath    Candidate source convertible document.
     *  @return              `true` when both files are readable and the Markdown
     *                       modification time is greater than or equal to the source's.
     */
    def isFreshConversionFor(markdownPath: Path, sourcePath: Path): Boolean =
        try
            Files.isRegularFile(markdownPath) && Files.isRegularFile(sourcePath) &&
                Files.getLastModifiedTime(markdownPath).toMillis >= Files.getLastModifiedTime(sourcePath).toMillis
        catch
        {
            case _: Exception => false
        }

    /**
     *  Whether a Markdown file is a usable converted representation of a source
     *  document. This mirrors the indexer/search supersede rule: freshness alone
     *  is insufficient because failed conversion artifacts can be fresh while
     *  carrying no useful document text. The Markdown must be a non-symlink
     *  regular file within the extraction size cap and must extract to searchable
     *  content rather than marker/separator-only failure placeholders. Image
     *  conversions additionally require canonical single-page Markdown so an
     *  unrelated same-stem note does not silently supersede the binary source.
     *
     *  @param markdownPath  Candidate converted Markdown file.
     *  @param sourcePath    Source convertible document.
     *  @return              `true` when the conversion may represent the document.
     */
    def isUsableConversionFor(markdownPath: Path, sourcePath: Path): Boolean =
        try
            isFreshConversionFor(markdownPath, sourcePath) &&
                !Files.isSymbolicLink(markdownPath) &&
                Files.size(markdownPath) <= TextExtractor.MaxFileBytes &&
                TextExtractor.extract(markdownPath).exists { text =>
                    if (ImageNormalizer.hasImageExtension(sourcePath.getFileName.toString)) hasUsableSinglePageMarkdown(text)
                    else TextExtractor.hasSearchableText(text)
                }
        catch
        {
            case _: Exception => false
        }

    /**
     *  Reports whether Markdown has the exact canonical single-page shape
     *  produced by image conversion and contains searchable page content.
     *
     *  @param markdown  Full Markdown text to inspect.
     *  @return          `true` for one contiguous canonical page with usable body text.
     */
    def hasUsableSinglePageMarkdown(markdown: String): Boolean =
        PageVisionTranscriber.splitPages(markdown) match
        {
            case Some(page :: Nil) => TextExtractor.hasSearchableText(page)
            case _                 => false
        }

    /**
     *  Returns the sidecar carrying web provenance for one converted Markdown file.
     *  @param markdownPath  Converted Markdown path.
     *  @return              Sidecar path beside the Markdown file.
     */
    def provenanceSidecar(markdownPath: Path): Path =
    {
        val name = "." + markdownPath.getFileName.toString + ".provenance.json"
        Option(markdownPath.getParent).getOrElse(Paths.get("")).resolve(name)
    }

    /**
     *  Records that a converted Markdown file came from untrusted web content.
     *  The provenance sidecar is written with the same symlink/containment
     *  guard as image conversion cache metadata.
     *
     *  @param markdownPath   Converted Markdown path.
     *  @param sourceUrl      Remote source URL.
     *  @param workspaceRoot  Trusted root that must contain the sidecar.
     *  @throws java.io.IOException when the sidecar is unsafe or cannot be written.
     */
    def markUntrusted(markdownPath: Path, sourceUrl: String, workspaceRoot: Path): Unit =
    {
        val json = ujson.Obj(
            "untrusted" -> true,
            "sourceUrl" -> sourceUrl
        )
        SecureFiles.writeStringWithin(workspaceRoot, provenanceSidecar(markdownPath), ujson.write(json, 2))
    }

    /**
     *  Reports whether a converted Markdown file came from untrusted web content.
     *  @param markdownPath  Converted Markdown path.
     *  @return              `true` when the provenance sidecar marks it untrusted.
     */
    def isUntrusted(markdownPath: Path): Boolean =
    {
        val sidecar = provenanceSidecar(markdownPath)
        if (!Files.isRegularFile(sidecar)) false
        else
        {
            try
            {
                val json = ujson.read(Files.readString(sidecar, StandardCharsets.UTF_8))
                json.obj.get("untrusted").flatMap(_.boolOpt).getOrElse(false)
            }
            catch case NonFatal(_) => false
        }
    }

    /**
     *  Resolves the unique convertible source document for a Markdown sibling. The
     *  mapping is accepted only when exactly one of a supported document or image extension
     *  exists beside the Markdown file: zero candidates mean there is no
     *  canonical document target, while multiple candidates make the mapping
     *  ambiguous and must fail closed.
     *
     *  @param markdownPath  Markdown path whose stem is matched against source names.
     *  @return              The unique source document path, or `None` when no
     *                       unambiguous canonical target exists.
     */
    def uniqueSourceForMarkdown(markdownPath: Path): Option[Path] =
    {
        val name = markdownPath.getFileName.toString
        if (!name.toLowerCase.endsWith(".md")) None
        else
        {
            val stem   = name.substring(0, name.length - 3)
            val parent = Option(markdownPath.getParent).getOrElse(Paths.get(""))
            val candidates = Try {
                Using.resource(Files.newDirectoryStream(parent)) { entries =>
                    entries.asScala.filter { candidate =>
                        val candidateName = candidate.getFileName.toString
                        val dot = candidateName.lastIndexOf('.')
                        val candidateStem = if (dot >= 0) candidateName.substring(0, dot) else candidateName
                        val candidateExt  = if (dot >= 0) candidateName.substring(dot).toLowerCase else ""
                        Files.isRegularFile(candidate) && !Files.isSymbolicLink(candidate) &&
                            candidateStem == stem && SourceExtensions.contains(candidateExt)
                    }.toList
                }
            }.getOrElse(Nil)
            candidates match
            {
                case List(source) => Some(source)
                case _            => None
            }
        }
    }
}
