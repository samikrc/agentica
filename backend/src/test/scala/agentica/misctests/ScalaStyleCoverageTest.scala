package agentica.misctests

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path, Paths}
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*

/** Verifies contract-style Scaladoc, class opening-brace placement, brace-style enums, and parenthesised `if` conditions without a redundant `then` in production and test sources. */
class ScalaStyleCoverageTest extends AnyFunSuite
{
    private val EnumDeclaration       = """^\s*(?:(?:private|protected|sealed|open|transparent|final|abstract)\s+)*enum\s+[A-Za-z_$][A-Za-z0-9_$]*.*""".r
    private val ClassDeclaration      = """^\s*(?:(?:(?:private|protected)(?:\[[^]]+\])?|final|sealed|abstract|open|case)\s+)*class\s+[A-Za-z_$][A-Za-z0-9_$]*.*""".r
    private val AnyTypeDeclaration    = """^\s*(?:(?:(?:private|protected)(?:\[[^]]+\])?|final|sealed|abstract|open|case|transparent)\s+)*(?:class|trait|object|enum)\s+[A-Za-z_$][A-Za-z0-9_$]*.*""".r
    private val BodyMemberDeclaration = """^\s*(?:(?:(?:private|protected)(?:\[[^]]+\])?|override|final|lazy|inline|implicit)\s+)*(?:def|val|var|type|given)\b.*""".r
    private val ParamTag              = """(?m)^\s*\*\s*@param\s+([A-Za-z_$][A-Za-z0-9_$]*)\b""".r
    private val TypeParamTag          = """(?m)^\s*\*\s*@tparam\s+([A-Za-z_$][A-Za-z0-9_$]*)\b""".r

    private enum MethodVisibility { case Public, Protected, Private }
    private enum ContractTier { case Full, Basic }

    private case class ParsedMethod(
        name:               String,
        typeParameters:     List[String],
        parameters:         List[String],
        explicitReturnType: Option[String]
    )

    private case class MethodTarget(parsed: ParsedMethod, visibility: MethodVisibility)
    private case class ExtensionBlock(startLine: Int, endLine: Int, indentation: Int)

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
     *  Reports documentation violations for member methods in one source file.
     *  Public and protected members receive full contract validation in production
     *  sources and shared test utilities. Private members and other test members
     *  require a behavioral description, while any contract tags they do use must
     *  still refer to real parameters.
     *  @param path  Scala source file to inspect.
     *  @return      Human-readable violations including file and line number.
     */
    private def documentationViolations(path: Path): List[String] =
    {
        val lines  = Files.readAllLines(path).asScala.toVector
        val masked = codeOnly(lines)
        val blocks = extensionBlocks(masked)
        lines.indices.flatMap { index =>
            methodTargetAt(masked, index, blocks) match
            {
                case None => Nil
                case Some(target) =>
                    val location = s"${path.toString}:${index + 1}"
                    scaladocBefore(lines, index) match
                    {
                        case None      => List(s"$location: missing Scaladoc: ${lines(index).trim}")
                        case Some(doc) =>
                            validateScaladoc(location, target.parsed, doc, contractTier(path, target.visibility))
                    }
            }
        }.toList
    }

    /**
     *  Selects the contract-validation tier for a method.
     *  @param path        Source file containing the method.
     *  @param visibility  Method visibility modifier.
     *  @return            Full validation for public/protected production and shared-test-utility members; basic validation otherwise.
     */
    private def contractTier(path: Path, visibility: MethodVisibility): ContractTier =
    {
        val normalized = path.toString.replace('\\', '/')
        val shared     = normalized.contains("src/test/scala/agentica/testutil/")
        val production = normalized.contains("src/main/scala/")
        visibility match
        {
            case MethodVisibility.Private => ContractTier.Basic
            case _ if production || shared => ContractTier.Full
            case _ => ContractTier.Basic
        }
    }

    /**
     *  Parses a member method declaration at a source line, when present.
     *  The lightweight lexer covers direct members of named type and extension bodies
     *  under the repository's uniform four-space indentation. Local functions and
     *  anonymous-class implementations remain implementation details outside its scope.
     *  @param lines   Code-only source lines with comments and strings blanked.
     *  @param index   Line index to inspect.
     *  @param blocks  Brace-style extension blocks in the file.
     *  @return        Parsed signature and visibility, or `None` when the line is not a covered declaration.
     */
    private def methodTargetAt(lines: Vector[String], index: Int, blocks: List[ExtensionBlock]): Option[MethodTarget] =
    {
        val line        = lines(index)
        val indentation = line.takeWhile(_ == ' ').length
        val context     = memberContext(lines, index, indentation)
        val memberLine  = indentation <= 4 || context.nonEmpty || blocks.exists(block =>
            index > block.startLine && index < block.endLine && indentation == block.indentation + 4
        )
        if (!memberLine) None
        else
        {
            "\\bdef\\s+".r.findFirstMatchIn(line).flatMap { declaration =>
                val prefix = line.substring(0, declaration.start)
                if (!validMethodPrefix(prefix) || prefix.matches(".*\\boverride\\b.*")) None
                else
                {
                    val declaredVisibility =
                        if (prefix.matches(".*\\bprivate\\b.*")) MethodVisibility.Private
                        else if (prefix.matches(".*\\bprotected\\b.*")) MethodVisibility.Protected
                        else MethodVisibility.Public
                    val visibility =
                        if (declaredVisibility == MethodVisibility.Public && context.contains(MethodVisibility.Private)) MethodVisibility.Private
                        else declaredVisibility
                    parseMethodSignature(lines, index, declaration.start).map(parsed => MethodTarget(parsed, visibility))
                }
            }
        }
    }

    /**
     *  Finds the visibility of the nearest type or extension declaration one indentation
     *  level outside a candidate method. The scan follows the repository's uniform
     *  four-space indentation rather than attempting full Scala parsing.
     *  @param lines        Code-only source lines.
     *  @param index        Candidate method line.
     *  @param indentation  Candidate indentation in spaces.
     *  @return             Nearest enclosing type visibility when the candidate is a direct member.
     */
    private def memberContext(lines: Vector[String], index: Int, indentation: Int): Option[MethodVisibility] =
    {
        if (indentation == 0 || indentation % 4 != 0) None
        else
        {
            val parentIndentation = indentation - 4
            var scan    = index - 1
            var result  = Option.empty[MethodVisibility]
            var scanning = true
            while (scanning && scan >= 0)
            {
                val text    = lines(scan)
                val trimmed = text.trim
                if (trimmed.nonEmpty)
                {
                    val lineIndentation = text.takeWhile(_ == ' ').length
                    if (lineIndentation < parentIndentation) scanning = false
                    else if (lineIndentation == parentIndentation)
                    {
                        val extensionDeclaration = trimmed == "extension" || trimmed.startsWith("extension ") ||
                            trimmed.startsWith("extension(") || trimmed.startsWith("extension[")
                        if (AnyTypeDeclaration.matches(text) || extensionDeclaration)
                        {
                            result = Some(
                                if (trimmed.matches(".*\\bprivate\\b.*")) MethodVisibility.Private
                                else if (trimmed.matches(".*\\bprotected\\b.*")) MethodVisibility.Protected
                                else MethodVisibility.Public
                            )
                            scanning = false
                        }
                        else if (BodyMemberDeclaration.matches(text)) scanning = false
                    }
                }
                scan -= 1
            }
            result
        }
    }

    /**
     *  Determines whether text before `def` is a valid method modifier or extension prefix.
     *  @param prefix  Source text before the `def` keyword.
     *  @return        `true` for a method declaration prefix rather than an arbitrary occurrence.
     */
    private def validMethodPrefix(prefix: String): Boolean =
    {
        val modifier = "(?:override|final|inline|implicit|transparent|erased|private(?:\\[[^]]+\\])?|protected(?:\\[[^]]+\\])?)".r
        var rest = prefix.trim
        var stripping = true
        while (stripping)
        {
            modifier.findPrefixMatchOf(rest) match
            {
                case Some(found) if found.end == rest.length =>
                    rest = ""
                case Some(found) if rest.charAt(found.end).isWhitespace =>
                    rest = rest.substring(found.end).trim
                case _ => stripping = false
            }
        }
        rest.isEmpty || rest.startsWith("extension")
    }

    /**
     *  Finds brace-style extension blocks so their direct methods can be treated as members.
     *  Inline extension methods are handled through their ordinary `def` declaration instead.
     *  @param lines  Code-only source lines with comments and strings blanked.
     *  @return       Extension-block line ranges and indentation.
     */
    private def extensionBlocks(lines: Vector[String]): List[ExtensionBlock] =
        lines.indices.flatMap { index =>
            val trimmed = lines(index).trim
            if (!trimmed.startsWith("extension") || trimmed.matches(".*\\bdef\\b.*")) None
            else extensionBlockRange(lines, index)
        }.toList

    /**
     *  Locates the braces belonging to one extension declaration.
     *  @param lines  Code-only source lines.
     *  @param start  Line containing the extension declaration.
     *  @return       Start/end line range when an explicit brace body exists.
     */
    private def extensionBlockRange(lines: Vector[String], start: Int): Option[ExtensionBlock] =
    {
        var opening = Option.empty[(Int, Int)]
        var lineIndex = start
        while (lineIndex < math.min(lines.length, start + 4) && opening.isEmpty)
        {
            var column = 0
            while (column < lines(lineIndex).length && opening.isEmpty)
            {
                if (lines(lineIndex)(column) == '{') opening = Some((lineIndex, column))
                column += 1
            }
            lineIndex += 1
        }
        opening.flatMap { case (openLine, openColumn) =>
            var depth = 0
            var endLine = -1
            var row = openLine
            while (row < lines.length && endLine < 0)
            {
                var column = if (row == openLine) openColumn else 0
                while (column < lines(row).length && endLine < 0)
                {
                    lines(row)(column) match
                    {
                        case '{' => depth += 1
                        case '}' =>
                            depth -= 1
                            if (depth == 0) endLine = row
                        case _ => ()
                    }
                    column += 1
                }
                row += 1
            }
            Option.when(endLine >= 0)(ExtensionBlock(start, endLine, lines(start).takeWhile(_ == ' ').length))
        }
    }

    /**
     *  Parses a method signature using a small cursor over the repository's constrained syntax.
     *  Only actual method type parameters and parameter clauses are read; brackets and
     *  parentheses in return types are not mistaken for declaration parameters.
     *  @param lines   Code-only source lines.
     *  @param index   Declaration line.
     *  @param column  Column of the `def` keyword on that line.
     *  @return        Parsed method signature, or `None` when no method name is present.
     */
    private def parseMethodSignature(lines: Vector[String], index: Int, column: Int): Option[ParsedMethod] =
    {
        val lastLine = math.min(lines.length, index + 80)
        val text     = (lines(index).substring(column) +: lines.slice(index + 1, lastLine)).mkString("\n")
        var pos      = skipWhitespace(text, 3)
        val nameStart = pos
        while (pos < text.length && !text(pos).isWhitespace && text(pos) != '[' && text(pos) != '(' && text(pos) != ':' && text(pos) != '=')
            pos += 1
        if (pos == nameStart) None
        else
        {
            val name = text.substring(nameStart, pos)
            pos = skipWhitespace(text, pos)
            val typeParameters =
                if (pos < text.length && text(pos) == '[')
                {
                    balancedContent(text, pos, '[', ']') match
                    {
                        case Some((clause, end)) =>
                            pos = end
                            typeParameterNames(clause)
                        case None => Nil
                    }
                }
                else Nil
            val parameters = scala.collection.mutable.ListBuffer.empty[String]
            var readingClauses = true
            while (readingClauses)
            {
                pos = skipWhitespace(text, pos)
                if (pos < text.length && text(pos) == '(')
                {
                    balancedContent(text, pos, '(', ')') match
                    {
                        case Some((clause, end)) =>
                            parameters ++= parameterNames(clause)
                            pos = end
                        case None => readingClauses = false
                    }
                }
                else readingClauses = false
            }
            pos = skipWhitespace(text, pos)
            val explicitReturnType =
                if (pos < text.length && text(pos) == ':') readReturnType(text, pos + 1)
                else None
            Some(ParsedMethod(name, typeParameters, parameters.toList, explicitReturnType))
        }
    }

    /**
     *  Advances past whitespace in a flattened signature window.
     *  @param text   Flattened source text.
     *  @param start  Initial cursor position.
     *  @return       First non-whitespace position.
     */
    private def skipWhitespace(text: String, start: Int): Int =
    {
        var pos = start
        while (pos < text.length && text(pos).isWhitespace) pos += 1
        pos
    }

    /**
     *  Reads a balanced delimiter region.
     *  @param text   Flattened source text.
     *  @param start  Position of the opening delimiter.
     *  @param open   Opening delimiter.
     *  @param close  Closing delimiter.
     *  @return       Region content and the position just after the closing delimiter.
     */
    private def balancedContent(text: String, start: Int, open: Char, close: Char): Option[(String, Int)] =
    {
        if (start >= text.length || text(start) != open) None
        else
        {
            var depth = 0
            var pos   = start
            var end   = -1
            while (pos < text.length && end < 0)
            {
                if (text(pos) == open) depth += 1
                else if (text(pos) == close)
                {
                    depth -= 1
                    if (depth == 0) end = pos
                }
                pos += 1
            }
            Option.when(end >= 0)((text.substring(start + 1, end), end + 1))
        }
    }

    /**
     *  Extracts method type-parameter names from a balanced type-parameter clause.
     *  Variance markers, bounds, and context bounds are ignored.
     *  @param clause  Type-parameter clause content.
     *  @return        Declared type-parameter names in source order.
     */
    private def typeParameterNames(clause: String): List[String] =
        splitTopLevel(clause).flatMap { parameter =>
            val trimmed = parameter.trim.stripPrefix("+").stripPrefix("-")
            "^([A-Za-z_$][A-Za-z0-9_$]*)".r.findFirstMatchIn(trimmed).map(_.group(1))
        }

    /**
     *  Extracts named value parameters from one balanced parameter clause.
     *  Anonymous context parameters are ignored because there is no parameter name to document.
     *  @param clause  Parameter-clause content.
     *  @return        Declared parameter names in source order.
     */
    private def parameterNames(clause: String): List[String] =
        splitTopLevel(clause).flatMap { parameter =>
            val stripped = parameter.trim
                .stripPrefix("using ").stripPrefix("implicit ").stripPrefix("erased ").stripPrefix("final ").trim
            "^([A-Za-z_$][A-Za-z0-9_$]*)\\s*:".r.findFirstMatchIn(stripped).map(_.group(1))
        }

    /**
     *  Reads an explicit return type up to the method-body delimiter or end of an abstract declaration.
     *  Function arrows are retained, while the method body's first top-level `=` is not.
     *  @param text   Flattened source text.
     *  @param start  Cursor position just after the return-type colon.
     *  @return       Explicit return type text when present.
     */
    private def readReturnType(text: String, start: Int): Option[String] =
    {
        val result = StringBuilder()
        var roundDepth  = 0
        var squareDepth = 0
        var curlyDepth  = 0
        var pos         = start
        var complete    = false
        while (pos < text.length && !complete)
        {
            val char = text(pos)
            val topLevel = roundDepth == 0 && squareDepth == 0 && curlyDepth == 0
            if (topLevel && char == '=' && (pos + 1 >= text.length || text(pos + 1) != '>')) complete = true
            else if (topLevel && char == '{') complete = true
            else if (topLevel && char == '\n' && result.exists(!_.isWhitespace) && !returnTypeContinues(text, pos + 1)) complete = true
            else
            {
                result.append(char)
                char match
                {
                    case '(' => roundDepth += 1
                    case ')' => roundDepth -= 1
                    case '[' => squareDepth += 1
                    case ']' => squareDepth -= 1
                    case '{' => curlyDepth += 1
                    case '}' => curlyDepth -= 1
                    case _ => ()
                }
                pos += 1
            }
        }
        val value = result.toString.trim
        Option.when(value.nonEmpty)(value)
    }

    /**
     *  Determines whether a newline is inside a multiline return type rather than ending an abstract declaration.
     *  @param text         Flattened source text.
     *  @param afterNewline Cursor position just after the newline.
     *  @return             `true` when the next line continues the type expression.
     */
    private def returnTypeContinues(text: String, afterNewline: Int): Boolean =
    {
        val nextLine = text.substring(afterNewline).linesIterator.nextOption.getOrElse("").trim
        nextLine.startsWith("]") || nextLine.startsWith(")") || nextLine.startsWith(",") ||
            nextLine.startsWith(".") || nextLine.startsWith("&") || nextLine.startsWith("|") ||
            nextLine.startsWith("with ") || nextLine.startsWith("forSome")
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
     *  Validates a Scaladoc block against a parsed method signature.
     *  Full-tier methods must document every parameter, type parameter, and explicit
     *  non-`Unit` return. Basic-tier methods need only a behavioral description, but
     *  any contract tags they use must still name real parameters.
     *  @param location   File and line used in diagnostic messages.
     *  @param parsed     Parsed method signature.
     *  @param doc        Adjacent Scaladoc block.
     *  @param tier       Validation tier selected for the method.
     *  @return           Documentation violations found in the block.
     */
    private def validateScaladoc(
        location: String,
        parsed:   ParsedMethod,
        doc:      String,
        tier:     ContractTier
    ): List[String] =
    {
        val violations = scala.collection.mutable.ListBuffer.empty[String]
        val documented = ParamTag.findAllMatchIn(doc).map(_.group(1)).toList
        if (tier == ContractTier.Full)
            parsed.parameters.filterNot(documented.contains).foreach(name => violations += s"$location: missing @param $name")
        documented.filterNot(parsed.parameters.contains).foreach(name => violations += s"$location: unknown @param $name")

        val documentedTypes = TypeParamTag.findAllMatchIn(doc).map(_.group(1)).toList
        if (tier == ContractTier.Full)
            parsed.typeParameters.filterNot(documentedTypes.contains).foreach(name => violations += s"$location: missing @tparam $name")
        documentedTypes.filterNot(parsed.typeParameters.contains).foreach(name => violations += s"$location: unknown @tparam $name")

        if (tier == ContractTier.Full)
        {
            parsed.explicitReturnType.filterNot(isUnitReturn).foreach { _ =>
                if (!doc.contains("@return")) violations += s"$location: missing @return"
            }
        }
        if (!hasDescription(doc)) violations += s"$location: missing behavioral description"
        violations.toList
    }

    /**
     *  Reports whether normalized return-type text is exactly `Unit`.
     *  @param returnType  Explicit return-type text.
     *  @return            `true` when the method explicitly returns `Unit`.
     */
    private def isUnitReturn(returnType: String): Boolean =
        returnType.replaceAll("\\s+", "") == "Unit"

    /**
     *  Splits a parameter clause on commas that are not nested in delimiters.
     *  @param text  Parameter-clause content.
     *  @return      Top-level parameter declarations in source order.
     */
    private def splitTopLevel(text: String): List[String] =
    {
        val parts = scala.collection.mutable.ListBuffer.empty[String]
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

    test("method parser does not mistake generic return types for method type parameters") {
        val source = Vector("    def capturedEvents: List[AgentEvent] = events.toList")
        val target = methodTargetAt(source, 0, Nil)
        assert(target.exists(_.parsed.typeParameters.isEmpty))
        assert(target.exists(_.parsed.explicitReturnType.exists(_.replaceAll("\\s+", "") == "List[AgentEvent]")))
    }

    test("method parser reads genuine type parameters and multiline parameter clauses") {
        val source = Vector(
            "    def request[T](",
            "        tool: String,",
            "        onEvent: T => Unit,",
            "        targets: List[String] = Nil",
            "    ): T ="
        )
        val target = methodTargetAt(source, 0, Nil)
        assert(target.exists(_.parsed.typeParameters == List("T")))
        assert(target.exists(_.parsed.parameters == List("tool", "onEvent", "targets")))
        assert(target.exists(_.parsed.explicitReturnType.exists(_.trim == "T")), target)
    }

    test("method parser ignores parentheses in explicit return types") {
        val source = Vector("    def render: Option[(String, Int)] = None")
        val target = methodTargetAt(source, 0, Nil)
        assert(target.exists(_.parsed.parameters.isEmpty))
        assert(target.exists(_.parsed.explicitReturnType.exists(_.replaceAll("\\s+", "") == "Option[(String,Int)]")))
    }

    test("inline and brace-style extension methods are member declarations") {
        val inline = Vector("    extension (s: AnswerStatus) def label: String = s.toString")
        assert(methodTargetAt(inline, 0, Nil).exists(_.parsed.name == "label"))

        val braced = Vector(
            "    extension (r: MessageRole)",
            "    {",
            "        def value: String = r",
            "        def ignoredNestedExample: Unit =",
            "            def local = 1",
            "            ()",
            "    }"
        )
        val masked = codeOnly(braced)
        val blocks = extensionBlocks(masked)
        assert(blocks.size == 1)
        assert(methodTargetAt(masked, 2, blocks).exists(_.parsed.name == "value"))
        assert(methodTargetAt(masked, 3, blocks).exists(_.parsed.name == "ignoredNestedExample"))
        assert(methodTargetAt(masked, 4, blocks).isEmpty)
    }

    test("nested type members are audited while local functions are ignored") {
        val nested = Vector(
            "object Outer",
            "{",
            "    object Empty",
            "    {",
            "        private def fail(): Nothing = throw new IllegalStateException()",
            "    }",
            "}"
        )
        assert(methodTargetAt(nested, 4, Nil).exists(target =>
            target.parsed.name == "fail" && target.visibility == MethodVisibility.Private
        ))

        val local = Vector(
            "object Outer",
            "{",
            "    def outer: Unit =",
            "        def local = 1",
            "        ()",
            "}"
        )
        assert(methodTargetAt(local, 2, Nil).exists(_.parsed.name == "outer"))
        assert(methodTargetAt(local, 3, Nil).isEmpty)

        val privateType = Vector(
            "object Outer",
            "{",
            "    private case class Table(header: Vector[String])",
            "    {",
            "        def renderHeader: String = header.mkString",
            "    }",
            "}"
        )
        assert(methodTargetAt(privateType, 4, Nil).exists(_.visibility == MethodVisibility.Private))
    }

    test("contract tiers follow visibility and shared-test-utility scope") {
        assert(contractTier(Paths.get("src/main/scala/example.scala"), MethodVisibility.Public) == ContractTier.Full)
        assert(contractTier(Paths.get("src/main/scala/example.scala"), MethodVisibility.Protected) == ContractTier.Full)
        assert(contractTier(Paths.get("src/main/scala/example.scala"), MethodVisibility.Private) == ContractTier.Basic)
        assert(contractTier(Paths.get("src/test/scala/agentica/testutil/Helper.scala"), MethodVisibility.Public) == ContractTier.Full)
        assert(contractTier(Paths.get("src/test/scala/agentica/server/ExampleTest.scala"), MethodVisibility.Public) == ContractTier.Basic)
    }

    test("basic validation allows incomplete contracts but rejects stale tags") {
        val parsed = ParsedMethod("probe", Nil, List("actual"), Some("String"))
        val doc = """/**
          *  Describes the probe.
          *  @param stale  Old parameter name.
          */"""
        val violations = validateScaladoc("probe.scala:1", parsed, doc, ContractTier.Basic)
        assert(violations == List("probe.scala:1: unknown @param stale"))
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

    test("covered Scala methods have Scaladoc") {
        val roots = List(Paths.get("src/main/scala"), Paths.get("src/test/scala"))
        val missing = roots.flatMap(scalaFiles).flatMap(documentationViolations)
            .filter(_.contains("missing Scaladoc")).sorted
        assert(missing.isEmpty, s"${missing.size} methods without Scaladoc:\n${missing.mkString("\n")}")
    }

    test("covered Scala methods have complete contract-style Scaladoc") {
        val roots = List(Paths.get("src/main/scala"), Paths.get("src/test/scala"))
        val violations = roots.flatMap(scalaFiles).flatMap(documentationViolations).sorted
        assert(violations.isEmpty, s"${violations.size} Scaladoc violations:\n${violations.mkString("\n")}")
    }
}
