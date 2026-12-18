package agentica.misctests

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path, Paths}
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*

/** Verifies contract-style Scaladoc, class opening-brace placement, brace-style enums, and parenthesised `if` conditions without a redundant `then` in production and test sources. */
class ScalaStyleCoverageTest extends AnyFunSuite
{
    private val MethodDeclaration     = """^\s*(?:override\s+)?(?:(?:private|protected)(?:\[[^]]+\])?\s+)?def\s+[A-Za-z_$][A-Za-z0-9_$]*.*""".r
    private val EnumDeclaration       = """^\s*(?:(?:private|protected|sealed|open|transparent|final|abstract)\s+)*enum\s+[A-Za-z_$][A-Za-z0-9_$]*.*""".r
    private val ClassDeclaration      = """^\s*(?:(?:(?:private|protected)(?:\[[^]]+\])?|final|sealed|abstract|open|case)\s+)*class\s+[A-Za-z_$][A-Za-z0-9_$]*.*""".r
    private val AnyTypeDeclaration    = """^\s*(?:(?:(?:private|protected)(?:\[[^]]+\])?|final|sealed|abstract|open|case|transparent)\s+)*(?:class|trait|object|enum)\s+[A-Za-z_$][A-Za-z0-9_$]*.*""".r
    private val BodyMemberDeclaration = """^\s*(?:(?:(?:private|protected)(?:\[[^]]+\])?|override|final|lazy|inline|implicit)\s+)*(?:def|val|var|type|given)\b.*""".r
    private val Parameter             = """\b([A-Za-z_$][A-Za-z0-9_$]*)\s*:""".r
    private val ParamTag              = """(?m)^\s*\*\s*@param\s+([A-Za-z_$][A-Za-z0-9_$]*)\b""".r
    private val TypeParamTag          = """(?m)^\s*\*\s*@tparam\s+([A-Za-z_$][A-Za-z0-9_$]*)\b""".r

    /**
     *  Returns every Scala source file below a source root.
     *  Skips generated/build directories such as `.scala-build`, `.bloop`, `.metals`, and `target`.
     *  @param root  Source directory to traverse recursively.
     *  @return      Scala source paths below `root`.
     */
    private def scalaFiles(root: Path): List[Path] =
    {
        val excluded = Set(".scala-build", ".bloop", ".metals", ".bsp", ".idea", "target")
        val stream = Files.walk(root)
        try stream.iterator().asScala
            .filter(path => Files.isRegularFile(path) && path.toString.endsWith(".scala"))
            .filter(path => path.getParent != null &&
                !path.iterator().asScala.map(_.toString).exists(excluded.contains))
            .toList
        finally stream.close()
    }

    /**
     *  Reports documentation violations for published methods in one source file.
     *  @param path  Scala source file to inspect.
     *  @return      Human-readable violations including file and line number.
     */
    private def documentationViolations(path: Path): List[String] =
    {
        val lines = Files.readAllLines(path).asScala.toVector
        lines.indices.flatMap { index =>
            if (!isPublishedMember(lines(index))) Nil
            else
            {
                val location  = s"${path.toString}:${index + 1}"
                val signature = collectSignature(lines, index)
                scaladocBefore(lines, index) match
                {
                    case None      => List(s"$location: missing Scaladoc: ${lines(index).trim}")
                    case Some(doc) => validateScaladoc(location, signature, doc)
                }
            }
        }.toList
    }

    /**
     *  Determines whether a source line starts a publishable, non-overriding member method.
     *  Members indented beyond one owner level are treated as local or nested implementation details.
     *  @param line  Source line to inspect.
     *  @return      `true` when the line starts a method covered by this policy.
     */
    private def isPublishedMember(line: String): Boolean =
    {
        val indentation = line.takeWhile(_ == ' ').length
        indentation <= 4 && !line.trim.startsWith("override def") && MethodDeclaration.matches(line)
    }

    /**
     *  Collects a complete method signature, including multiline parameter clauses.
     *  @param lines             Source file lines.
     *  @param declarationIndex  Index of the line containing `def`.
     *  @return                  Normalized signature text through the top-level body delimiter.
     */
    private def collectSignature(lines: Vector[String], declarationIndex: Int): String =
    {
        val result = StringBuilder()
        var roundDepth  = 0
        var squareDepth = 0
        var index       = declarationIndex
        var complete    = false
        while index < lines.length && !complete do
        {
            val line = lines(index).trim
            if (result.nonEmpty) result.append(' ')
            result.append(line)
            var charIndex = 0
            while charIndex < line.length && !complete do
            {
                line(charIndex) match
                {
                    case '(' => roundDepth += 1
                    case ')' => roundDepth -= 1
                    case '[' => squareDepth += 1
                    case ']' => squareDepth -= 1
                    case '=' | '{' if roundDepth == 0 && squareDepth == 0 => complete = true
                    case _ => ()
                }
                charIndex += 1
            }
            if (!complete && roundDepth == 0 && squareDepth == 0 &&
                (line.matches(".*\\)\\s*:\\s*[^=]+") || line.matches(".*\\bdef\\s+[A-Za-z_$][A-Za-z0-9_$]*\\s*:\\s*[^=]+")))
            complete = true
            index += 1
        }
        result.toString
    }

    /**
     *  Finds the Scaladoc block immediately preceding a declaration.
     *  Blank lines and annotations between the block and declaration are allowed.
     *  @param lines             Source file lines.
     *  @param declarationIndex  Index of the documented declaration.
     *  @return                  Full Scaladoc text when an adjacent block exists.
     */
    private def scaladocBefore(lines: Vector[String], declarationIndex: Int): Option[String] =
    {
        var end = declarationIndex - 1
        while end >= 0 && (lines(end).trim.isEmpty || lines(end).trim.startsWith("@")) do end -= 1
        if (end < 0 || !lines(end).trim.endsWith("*/")) None
        else
        {
            var start = end
            while start >= 0 && !lines(start).trim.startsWith("/**") do start -= 1
            Option.when(start >= 0)(lines.slice(start, end + 1).mkString("\n"))
        }
    }

    /**
     *  Validates a Scaladoc block against its parsed source signature.
     *  @param location   File and line used in diagnostic messages.
     *  @param signature  Complete method signature.
     *  @param doc        Adjacent Scaladoc block.
     *  @return           Contract-documentation violations found in the block.
     */
    private def validateScaladoc(location: String, signature: String, doc: String): List[String] =
    {
        val violations = ListBuffer.empty[String]
        val parameters = valueParameters(signature)
        val documented = ParamTag.findAllMatchIn(doc).map(_.group(1)).toList
        parameters.filterNot(documented.contains).foreach(name => violations += s"$location: missing @param $name")
        documented.filterNot(parameters.contains).foreach(name => violations += s"$location: unknown @param $name")

        val typeParameters = methodTypeParameters(signature)
        val documentedTypes = TypeParamTag.findAllMatchIn(doc).map(_.group(1)).toList
        typeParameters.filterNot(documentedTypes.contains).foreach(name => violations += s"$location: missing @tparam $name")
        documentedTypes.filterNot(typeParameters.contains).foreach(name => violations += s"$location: unknown @tparam $name")

        explicitReturnType(signature).filterNot(_ == "Unit").foreach { _ =>
            if (!doc.contains("@return")) violations += s"$location: missing @return"
        }
        if (!hasDescription(doc)) violations += s"$location: missing behavioral description"
        violations.toList
    }

    /**
     *  Extracts value-parameter names from all top-level parameter clauses.
     *  @param signature  Complete method signature.
     *  @return           Declared value-parameter names in source order.
     */
    private def valueParameters(signature: String): List[String] =
    {
        val clauses = topLevelDelimited(signature, '(', ')')
        clauses.flatMap { clause =>
            splitTopLevel(clause).flatMap { parameter =>
                Parameter.findPrefixMatchOf(parameter.trim.stripPrefix("using ").stripPrefix("implicit ")).map(_.group(1))
            }
        }
    }

    /**
     *  Splits a parameter clause on commas that are not nested in delimiters.
     *  @param text  Parameter-clause content.
     *  @return      Top-level parameter declarations in source order.
     */
    private def splitTopLevel(text: String): List[String] =
    {
        val parts = ListBuffer.empty[String]
        var roundDepth  = 0
        var squareDepth = 0
        var curlyDepth  = 0
        var start       = 0
        text.indices.foreach { index =>
            text(index) match
            {
                case '(' => roundDepth += 1
                case ')' => roundDepth -= 1
                case '[' => squareDepth += 1
                case ']' => squareDepth -= 1
                case '{' => curlyDepth += 1
                case '}' => curlyDepth -= 1
                case ',' if roundDepth == 0 && squareDepth == 0 && curlyDepth == 0 =>
                    parts += text.substring(start, index)
                    start = index + 1
                case _ => ()
            }
        }
        parts += text.substring(start)
        parts.toList.filter(_.trim.nonEmpty)
    }

    /**
     *  Extracts method type-parameter names from the declaration.
     *  @param signature  Complete method signature.
     *  @return           Declared method type-parameter names.
     */
    private def methodTypeParameters(signature: String): List[String] =
    {
        val methodPrefix = signature.drop(signature.indexOf("def ") + 4)
        val open = methodPrefix.indexOf('[')
        val paren = methodPrefix.indexOf('(')
        if (open < 0 || (paren >= 0 && open > paren)) Nil
        else
        {
            val close = methodPrefix.indexOf(']', open + 1)
            if (close < 0) Nil
            else methodPrefix.substring(open + 1, close).split(',').toList.map(_.trim.takeWhile(c => c.isLetterOrDigit || c == '_' || c == '$')).filter(_.nonEmpty)
        }
    }

    /**
     *  Extracts every top-level region delimited by the supplied characters.
     *  @param text   Source text to inspect.
     *  @param open   Opening delimiter.
     *  @param close  Closing delimiter.
     *  @return       Delimited region contents in source order.
     */
    private def topLevelDelimited(text: String, open: Char, close: Char): List[String] =
    {
        val regions = ListBuffer.empty[String]
        var depth = 0
        var start = -1
        text.indices.foreach { index =>
            if (text(index) == open)
            {
                if (depth == 0) start = index + 1
                depth += 1
            }
            else if (text(index) == close)
            {
                depth -= 1
                if (depth == 0 && start >= 0) regions += text.substring(start, index)
            }
        }
        regions.toList
    }

    /**
     *  Extracts an explicit return type from a method signature.
     *  @param signature  Complete method signature.
     *  @return           Explicit return type, or `None` for constructors and inferred returns.
     */
    private def explicitReturnType(signature: String): Option[String] =
    {
        if (signature.matches(".*\\bdef\\s+this\\b.*")) None
        else
        {
            val delimiter = topLevelBodyDelimiter(signature)
            val beforeBody = signature.substring(0, delimiter.getOrElse(signature.length)).trim
            val afterParams = if (beforeBody.lastIndexOf(')') >= 0) beforeBody.substring(beforeBody.lastIndexOf(')') + 1) else beforeBody.drop(beforeBody.indexOf("def ") + 4).dropWhile(c => c != ':')
            val colon = afterParams.indexOf(':')
            Option.when(colon >= 0)(afterParams.substring(colon + 1).trim).filter(_.nonEmpty)
        }
    }

    /**
     *  Locates the first top-level method-body delimiter, ignoring defaults inside parameter clauses.
     *  @param signature  Complete method signature.
     *  @return           Index of the top-level `=` or `{`, when present.
     */
    private def topLevelBodyDelimiter(signature: String): Option[Int] =
    {
        var roundDepth  = 0
        var squareDepth = 0
        signature.indices.find { index =>
            signature(index) match
            {
                case '(' => roundDepth += 1; false
                case ')' => roundDepth -= 1; false
                case '[' => squareDepth += 1; false
                case ']' => squareDepth -= 1; false
                case '=' | '{' => roundDepth == 0 && squareDepth == 0
                case _ => false
            }
        }
    }

    /**
     *  Checks whether a Scaladoc block contains prose beyond tags and delimiters.
     *  @param doc  Scaladoc block text.
     *  @return     `true` when at least one non-tag description line is present.
     */
    private def hasDescription(doc: String): Boolean =
        doc.linesIterator.map(_.trim.stripPrefix("*").trim)
            .exists(line => line.nonEmpty && line != "/**" && line != "/" && !line.startsWith("@"))

    /**
     *  Reports enum declarations that do not use brace syntax in one source file.
     *  An enum must carry `{` on its declaration line or on the next non-blank,
     *  non-comment line; colon-significant style (`enum X:`) is rejected.
     *  @param path  Scala source file to inspect.
     *  @return      Violations including file and line number.
     */
    private def enumStyleViolations(path: Path): List[String] =
    {
        val lines = Files.readAllLines(path).asScala.toVector
        lines.indices.flatMap { index =>
            val line = lines(index)
            if (!EnumDeclaration.matches(line) || line.contains("/*")) Nil
            else
            {
                val nextCode = lines.indexWhere(l =>
                    l.trim.nonEmpty && !l.trim.startsWith("//") && !l.trim.startsWith("/*") &&
                    !l.trim.startsWith("*") && !l.trim.startsWith("@"), index + 1)
                val bracesHere   = line.contains("{")
                val bracesNext   = nextCode >= 0 && lines(nextCode).trim.startsWith("{")
                if (!bracesHere && !bracesNext)
                    List(s"${path.toString}:${index + 1}: enum must use brace syntax: ${line.trim}")
                else Nil
            }
        }.toList
    }

    /**
     *  Determines whether a line appears to start a type-body member rather than
     *  continuing a class declaration header. This is a conservative lexical scan,
     *  not a complete Scala parser.
     *  @param line  Code-only source line with comments and strings blanked.
     *  @return      `true` when the line starts a member or enum-style case.
     */
    private def startsTypeBodyMember(line: String): Boolean =
    {
        val trimmed = line.trim
        BodyMemberDeclaration.matches(line) || trimmed.startsWith("case ")
    }

    /**
     *  Determines whether a line can still belong to a multi-line class header.
     *  @param line  Code-only source line with comments and strings blanked.
     *  @return      `true` for parenthesis continuations and inheritance/derivation clauses.
     */
    private def classHeaderContinuation(line: String): Boolean =
    {
        val trimmed = line.trim
        trimmed.startsWith("{") || trimmed.startsWith(")") ||
            trimmed.startsWith("extends") || trimmed.startsWith("with") || trimmed.startsWith("derives")
    }

    /**
     *  Locates the first top-level curly brace belonging to a class declaration.
     *  Braces inside parameter lists and type-parameter lists are ignored. Scanning
     *  stops when the declaration appears to end without an explicit brace body.
     *  @param lines             Code-only source lines with comments and strings blanked.
     *  @param declarationIndex  Index of the class declaration line.
     *  @return                  Opening-brace line and column when an explicit class body exists.
     */
    private def classOpeningBrace(lines: Vector[String], declarationIndex: Int): Option[(Int, Int)] =
    {
        val declarationIndentation = lines(declarationIndex).takeWhile(_ == ' ').length
        var roundDepth  = 0
        var squareDepth = 0
        var index       = declarationIndex
        var result      = Option.empty[(Int, Int)]
        var stop        = false

        while index < lines.length && result.isEmpty && !stop do
        {
            val text = lines(index)
            if (index > declarationIndex && roundDepth == 0 && squareDepth == 0)
            {
                val trimmed     = text.trim
                val indentation = text.takeWhile(_ == ' ').length
                val continuation = classHeaderContinuation(text)
                val outdented   = trimmed.nonEmpty && indentation <= declarationIndentation && !continuation
                val ended       = trimmed.startsWith("}") || outdented ||
                    AnyTypeDeclaration.matches(text) || startsTypeBodyMember(text)
                if (ended) stop = true
            }

            if (!stop)
            {
                var column = 0
                while column < text.length && result.isEmpty do
                {
                    text(column) match
                    {
                        case '(' => roundDepth += 1
                        case ')' => roundDepth -= 1
                        case '[' => squareDepth += 1
                        case ']' => squareDepth -= 1
                        case '{' if roundDepth == 0 && squareDepth == 0 => result = Some((index, column))
                        case _ => ()
                    }
                    column += 1
                }
            }
            index += 1
        }
        result
    }

    /**
     *  Reports class declarations whose first body-opening brace does not start
     *  a new line. Multi-line constructor parameter clauses and `extends` clauses
     *  are supported; comments and string literals are ignored.
     *  @param path  Scala source file to inspect.
     *  @return      Violations including file and line number.
     */
    private def classBraceViolations(path: Path): List[String] =
    {
        val lines  = Files.readAllLines(path).asScala.toVector
        val masked = codeOnly(lines)
        masked.indices.flatMap { index =>
            if (!ClassDeclaration.matches(masked(index))) Nil
            else
            {
                classOpeningBrace(masked, index) match
                {
                    case Some((braceLine, braceColumn))
                        if masked(braceLine).take(braceColumn).exists(c => !c.isWhitespace) =>
                        List(s"${path.toString}:${braceLine + 1}: class opening brace must start on a new line: ${lines(braceLine).trim}")
                    case _ => Nil
                }
            }
        }.toList
    }

    /**
     *  Blanks comments, string literals, and character literals so style scans
     *  see only code, preserving line and column positions.
     *  @param lines  Raw source lines.
     *  @return       Lines of equal length where non-code characters are spaces.
     */
    private def codeOnly(lines: Vector[String]): Vector[String] =
    {
        val result   = ListBuffer.empty[String]
        var inBlock  = 0
        var inTriple = false
        lines.foreach { line =>
            val code = StringBuilder()
            var i    = 0
            val n    = line.length
            while (i < n)
            {
                if (inTriple)
                {
                    val close = tripleQuoteEnd(line, i)
                    val end   = if (close < 0) n else close
                    code.append(" " * (end - i))
                    i = end
                    if (close >= 0) inTriple = false
                }
                else if (inBlock > 0)
                {
                    if (line.startsWith("/*", i)) { inBlock += 1; code.append("  "); i += 2 }
                    else if (line.startsWith("*/", i)) { inBlock -= 1; code.append("  "); i += 2 }
                    else { code.append(' '); i += 1 }
                }
                else if (line.startsWith("//", i)) { code.append(" " * (n - i)); i = n }
                else if (line.startsWith("/*", i)) { inBlock = 1; code.append("  "); i += 2 }
                else if (line.startsWith("\"\"\"", i)) { inTriple = true; code.append("   "); i += 3 }
                else if (line(i) == '"')
                {
                    var j = i + 1
                    while (j < n && line(j) != '"')
                    {
                        if (line(j) == '\\') j += 1
                        j += 1
                    }
                    val end = math.min(j + 1, n)
                    code.append(" " * (end - i))
                    i = end
                }
                else if (line(i) == '\'')
                {
                    val close = line.indexOf("'", i + 1)
                    if (close > i && close <= i + 5) { code.append(" " * (close + 1 - i)); i = close + 1 }
                    else { code.append('\''); i += 1 }
                }
                else { code.append(line(i)); i += 1 }
            }
            result += code.toString
        }
        result.toVector
    }

    /**
     *  Finds the end of a triple-quoted string body on one line: the index just
     *  past the first run of three or more quotes, whose last three close the
     *  string. A run of four therefore leaves one quote of content.
     *  @param line  Source line.
     *  @param from  Index to start scanning from.
     *  @return      Index just past the closing run, or `-1` when unterminated.
     */
    private def tripleQuoteEnd(line: String, from: Int): Int =
    {
        var i = from
        while (i < line.length)
        {
            if (line(i) == '"')
            {
                var run = 0
                while (i + run < line.length && line(i + run) == '"') run += 1
                if (run >= 3) return i + run
                i += run
            }
            else i += 1
        }
        -1
    }

    /**
     *  Reports `if` conditions that are not parenthesised in one source file.
     *  Only real conditions are checked: pattern guards (`case … if …`),
     *  `for`-comprehension filters, comments, and string literals are skipped.
     *  @param path  Scala source file to inspect.
     *  @return      Violations including file and line number.
     */
    private def ifParenthesisViolations(path: Path): List[String] =
    {
        val lines      = Files.readAllLines(path).asScala.toVector
        val masked     = codeOnly(lines)
        val violations = ListBuffer.empty[String]
        var forGroups  = List.empty[Boolean]
        masked.indices.foreach { index =>
            val text = masked(index)
            var k    = 0
            while (k < text.length)
            {
                val char = text(k)
                if (char == '(' || char == '{')
                {
                    forGroups ::= "\\bfor\\s*$".r.findFirstIn(text.take(k)).isDefined
                }
                else if (char == ')' || char == '}')
                {
                    if (forGroups.nonEmpty) forGroups = forGroups.tail
                }
                else if (text.startsWith("if", k))
                {
                    val before    = if (k == 0) ' ' else text(k - 1)
                    val afterIf   = if (k + 2 >= text.length) ' ' else text(k + 2)
                    val wordStart = !(before.isLetterOrDigit || before == '_' || before == '.' || before == '$')
                    val wordEnd   = !(afterIf.isLetterOrDigit || afterIf == '_')
                    if (wordStart && wordEnd)
                    {
                        var after = k + 2
                        while (after < text.length && text(after) == ' ') after += 1
                        val parenthesised = after < text.length && text(after) == '('
                        val prefix        = text.take(k)
                        val guard         = ("\\bcase\\b".r.findFirstIn(prefix).isDefined && !prefix.contains("=>")) ||
                            text.trim.matches("if\\b.*=>\\s*$")
                        if (!parenthesised && !guard && !forGroups.contains(true))
                            violations += s"${path.toString}:${index + 1}: if condition must be parenthesised: ${lines(index).trim}"
                    }
                }
                k += 1
            }
        }
        violations.toList
    }

    /**
     *  Reports parenthesised `if` conditions still followed by a redundant
     *  `then` in one source file. With a parenthesised condition the keyword is
     *  optional, and the codebase omits it.
     *  @param path  Scala source file to inspect.
     *  @return      Violations including file and line number.
     */
    private def redundantThenViolations(path: Path): List[String] =
    {
        val lines  = Files.readAllLines(path).asScala.toVector
        val joined = codeOnly(lines).mkString("\n")
        "(?s)\\)\\s+then\\b".r.findAllMatchIn(joined).map { match_ =>
            val lineNo = joined.take(match_.start).count(_ == '\n') + 1
            s"${path.toString}:$lineNo: redundant then after a parenthesised if condition: ${lines(lineNo - 1).trim}"
        }.toList
    }

    test("class brace detector catches same-line and multi-line-header violations") {
        val path = Files.createTempFile("class-brace-violation", ".scala")
        try
        {
            Files.writeString(path, """package probe

class SameLineProbe {
}

class MultiLineProbe(
    val value: Int
) {
}

class ValidProbe
{
}

class ValidMultiLineProbe(
    val value: Int
)
{
}
""")
            val violations = classBraceViolations(path)
            assert(violations.size == 2)
            assert(violations.exists(_.contains("class SameLineProbe {")))
            assert(violations.exists(_.contains(") {")))
        }
        finally Files.deleteIfExists(path)
    }

    test("class opening braces start on a new line") {
        val roots = List(Paths.get("src/main/scala"), Paths.get("src/test/scala"))
        val violations = roots.flatMap(scalaFiles).flatMap(classBraceViolations).sorted
        assert(violations.isEmpty,
            s"${violations.size} class opening braces not starting a new line:\n${violations.mkString("\n")}")
    }

    test("every enum uses brace syntax") {
        val roots = List(Paths.get("src/main/scala"), Paths.get("src/test/scala"))
        val violations = roots.flatMap(scalaFiles).flatMap(enumStyleViolations).sorted
        assert(violations.isEmpty, s"${violations.size} enums without braces:\n${violations.mkString("\n")}")
    }

    test("every if condition is parenthesised") {
        val roots = List(Paths.get("src/main/scala"), Paths.get("src/test/scala"))
        val violations = roots.flatMap(scalaFiles).flatMap(ifParenthesisViolations).sorted
        assert(violations.isEmpty,
            s"${violations.size} if conditions without parens:\n${violations.mkString("\n")}")
    }

    test("no redundant then after a parenthesised if condition") {
        val roots = List(Paths.get("src/main/scala"), Paths.get("src/test/scala"))
        val violations = roots.flatMap(scalaFiles).flatMap(redundantThenViolations).sorted
        assert(violations.isEmpty,
            s"${violations.size} redundant then keywords:\n${violations.mkString("\n")}")
    }

    test("every published Scala method has Scaladoc") {
        val roots = List(Paths.get("src/main/scala"), Paths.get("src/test/scala"))
        val missing = roots.flatMap(scalaFiles).flatMap(documentationViolations)
            .filter(_.contains("missing Scaladoc")).sorted
        assert(missing.isEmpty, s"${missing.size} methods without Scaladoc:\n${missing.mkString("\n")}")
    }

    test("published Scala methods have complete contract-style Scaladoc") {
        assume(sys.props.get("strictScaladoc").contains("true"),
            "Run with -DstrictScaladoc=true while remediating existing contract-tag debt")
        val roots = List(Paths.get("src/main/scala"), Paths.get("src/test/scala"))
        val violations = roots.flatMap(scalaFiles).flatMap(documentationViolations).sorted
        assert(violations.isEmpty, s"${violations.size} Scaladoc violations:\n${violations.mkString("\n")}")
    }
}
