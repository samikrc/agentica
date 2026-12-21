package agentica.tools.web

import agentica.shell.PathSandbox
import java.net.{URI, URLDecoder}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 *  Result of a conservative outbound-URL exfiltration heuristic.
 *  @param reason  Human-readable reason for the warning.
 */
case class URLRisk(reason: String)

/**
 *  Detects URL path/query values that look like opaque secret material.
 *  This is friction, not proof: signed URLs and legitimate long IDs can trigger it.
 */
object URLRisk
{
    /** Minimum opaque value length considered suspicious. */
    private val MinOpaqueLength = 32

    /** Minimum workspace token length considered distinctive. */
    private val MinWorkspaceTokenLength = 16

    /** Maximum workspace files inspected per fetch. */
    private val MaxWorkspaceFiles = 100

    /** Maximum bytes read from one workspace file. */
    private val MaxWorkspaceFileBytes = 256 * 1024

    /** Maximum directory depth inspected. */
    private val MaxWorkspaceDepth = 3

    /**
     *  Assesses one outbound URL.
     *  @param uri            Candidate URL.
     *  @param workspaceRoot  Optional workspace used for content-matching checks.
     *  @return               Risk when a path or query value looks opaque or
     *                        matches distinctive workspace content.
     */
    def assess(uri: URI, workspaceRoot: Option[Path] = None): Option[URLRisk] =
    {
        val pathValues  = decodedPathValues(uri)
        val queryValues = decodedQueryValues(uri)

        if (queryValues.exists(isOpaque)) Some(URLRisk("high-entropy query value"))
        else if (pathValues.exists(isOpaque)) Some(URLRisk("high-entropy path segment"))
        else workspaceRisk(queryValues ++ pathValues, workspaceRoot)
    }

    /**
     *  Decodes path segments from a URL.
     *  @param uri  Candidate URL.
     *  @return     Non-empty decoded path segments.
     */
    private def decodedPathValues(uri: URI): List[String] =
        Option(uri.getRawPath).getOrElse("")
            .split('/').toList.map(decode).filter(_.nonEmpty)

    /**
     *  Decodes query values from a URL.
     *  @param uri  Candidate URL.
     *  @return     Non-empty decoded query values.
     */
    private def decodedQueryValues(uri: URI): List[String] =
        Option(uri.getRawQuery).getOrElse("")
            .split('&').toList
            .map(pair => pair.split("=", 2).lastOption.getOrElse(""))
            .map(decode)
            .filter(_.nonEmpty)

    /**
     *  Checks decoded values against distinctive tokens found in the workspace.
     *  @param values         Decoded URL values.
     *  @param workspaceRoot  Optional workspace root.
     *  @return               Risk when workspace content appears in the URL.
     */
    private def workspaceRisk(values: List[String], workspaceRoot: Option[Path]): Option[URLRisk] =
    {
        val candidates = values.filter(_.length >= MinWorkspaceTokenLength)
        if (candidates.isEmpty) None
        else
        {
            try
            {
                workspaceRoot.filter(Files.isDirectory(_)).flatMap { root =>
                    val tokens = workspaceTokens(root)
                    if (candidates.exists(value => tokens.exists(value.contains)))
                        Some(URLRisk("workspace content in path or query"))
                    else None
                }
            }
            catch case NonFatal(_) => None
        }
    }

    /**
     *  Collects distinctive text tokens from bounded workspace files.
     *  @param root  Workspace root.
     *  @return      Distinct tokens long enough to be meaningful.
     */
    private def workspaceTokens(root: Path): Set[String] =
    {
        val extensions = Set(".txt", ".md", ".csv", ".json", ".log", ".yaml", ".yml", ".html", ".xml")
        try
        {
            val canonicalRoot = PathSandbox.canonicalRoot(root.toString)
            val stream = Files.walk(canonicalRoot, MaxWorkspaceDepth)
            try
            {
                stream.iterator.asScala
                    .filter(path => isSafeWorkspaceFile(path, canonicalRoot))
                    .filterNot(path => canonicalRoot.relativize(path).iterator.asScala.exists(_.toString.startsWith(".")))
                    .filter(path => extensions.exists(path.getFileName.toString.toLowerCase.endsWith))
                    .take(MaxWorkspaceFiles)
                    .flatMap { path =>
                        try
                        {
                            if (Files.size(path) > MaxWorkspaceFileBytes) Nil
                            else Files.readString(path, StandardCharsets.UTF_8)
                                .split("[^A-Za-z0-9+/=_-]+").toList
                                .filter(_.length >= MinWorkspaceTokenLength)
                        }
                        catch case NonFatal(_) => Nil
                    }
                    .toSet
            }
            finally stream.close()
        }
        catch case NonFatal(_) => Set.empty
    }

    /**
     *  Reports whether a path is a regular, non-symlink file inside the canonical workspace.
     *  @param path           Candidate path from the workspace walk.
     *  @param canonicalRoot  Canonical workspace root.
     *  @return               `true` only when the real path remains under the root.
     */
    private def isSafeWorkspaceFile(path: Path, canonicalRoot: Path): Boolean =
        try
        {
            Files.isRegularFile(path) &&
                !Files.isSymbolicLink(path) &&
                path.toRealPath().startsWith(canonicalRoot)
        }
        catch case NonFatal(_) => false

    /**
     *  Reports whether one decoded value looks like opaque secret material.
     *  @param value  Decoded path or query value.
     *  @return       `true` for long high-entropy or token-shaped values.
     */
    private def isOpaque(value: String): Boolean =
    {
        value.length >= MinOpaqueLength &&
            !value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}") &&
            (value.matches("[A-Fa-f0-9]{32,}") || entropy(value) >= 4.0)
    }

    /**
     *  Computes Shannon entropy in bits per character.
     *  @param value  Candidate string.
     *  @return       Entropy value.
     */
    private def entropy(value: String): Double =
    {
        if (value.isEmpty) 0.0
        else
        {
            val counts = value.groupBy(identity).view.mapValues(_.size.toDouble).toMap
            counts.values.map { count =>
                val probability = count / value.length
                -probability * (math.log(probability) / math.log(2))
            }.sum
        }
    }

    /**
     *  URL-decodes one component, falling back to the raw value.
     *  @param value  Raw component.
     *  @return       Decoded component.
     */
    private def decode(value: String): String =
        try URLDecoder.decode(value, StandardCharsets.UTF_8)
        catch case NonFatal(_) => value
}
