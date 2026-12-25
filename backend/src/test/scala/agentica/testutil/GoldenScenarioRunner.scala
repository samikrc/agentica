package agentica.testutil

import agentica.agent.{AgentEvent, AgentLoop}
import agentica.observability.TokenAccounting
import agentica.session.{AgentTurnStore, MemoryStore, Message, MessageRole, MessageStore, RunStore, Session, SessionStore, ToolRun}
import agentica.settings.{AppSettings, GeneralSettings}
import agentica.shell.{CommandRegistry, SessionScratchpad, VirtualShell}
import agentica.tools.ExecutionContext
import agentica.tools.files.{FilesRead, FilesWrite, FilesList, FilesSearch, FilesStat}
import agentica.tools.memory.{MemorySet, MemoryGet, MemoryList}
import agentica.permissions.{GrantDecision, GrantTTL, ScopeStore}
import java.nio.file.{Files, Path}
import agentica.permissions.PermissionCoordinator
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable

/**
 *  Replay test scaffolding for golden scenarios.
 *  Creates a temporary workspace, runs the agent loop with a scripted provider,
 *  and captures the tool call sequence and final answer for assertions.
 *
 *  @param scenarioPath  Path to the JSON scenario file containing responses.
 *  @param workspaceFiles  Optional map of relative path -> content to pre-populate in workspace.
 */
class GoldenScenarioRunner(scenarioPath: Path, workspaceFiles: Map[String, String] = Map.empty)
{

    private val tempDir       = Files.createTempDirectory("golden-scenario-")
    private val events        = mutable.ListBuffer.empty[AgentEvent]
    private val toolCalls     = mutable.ListBuffer.empty[String] // canonical display strings
    private val toolRuns      = mutable.ListBuffer.empty[ToolRun]
    private var finalAnswer   = Option.empty[String]
    private var finalMsgId    = Option.empty[String]

    /**
     *  In-memory RunStore that captures all tool runs for assertions.
     */
    private class CapturingRunStore extends RunStore()
    {
        override def insertRun(run: ToolRun): Unit =
        {
            toolRuns.append(run)
        }
    }

    /**
     *  In-memory MessageStore that captures all messages for assertions.
     */
    private class CapturingMessageStore extends MessageStore()
    {
        val appended: mutable.ListBuffer[Message] = mutable.ListBuffer.empty

        override def append(sessionId: String, role: MessageRole, content: String): Message =
        {
            val m = Message(
                id        = s"msg-${appended.size}",
                sessionId = sessionId,
                role      = role,
                content   = content,
                timestamp = ""
            )
            appended.append(m)
            m
        }

        override def appendMessage(message: Message): Message =
        {
            val persisted = message.copy[scalasql.core.Sc](id = s"msg-${appended.size}")
            appended.append(persisted)
            persisted
        }

        override def listForSession(sessionId: String): List[Message] = appended.toList
    }

    /**
     *  In-memory ScopeStore that auto-grants all permissions (for testing).
     */
    private class AutoGrantScopeStore extends ScopeStore
    {
        /** Reports every permission target as already granted. */
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean = true
        /** Ignores inserted grants because golden runs auto-grant permissions. */
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit = ()
        /** Ignores one-shot consumption because no grants are tracked. */
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
        /** Ignores session cleanup because no grants are tracked. */
        def deleteForSession(sessionId: String): Unit = ()
    }

    /**
     *  TokenAccounting stub that counts calls without persisting.
     */
    private class StubTokenAccounting extends TokenAccounting(new RunStore())
    {
        var recordCount = 0
        override def record(traceId: String, sessionId: String, usage: agentica.observability.LLMCallUsage): Unit =
        {
            recordCount += 1
        }
    }

    // Write workspace files to temp directory
    workspaceFiles.foreach { entry =>
        val relPath = entry._1
        val content = entry._2
        val file    = tempDir.resolve(relPath)
        Files.createDirectories(file.getParent)
        Files.writeString(file, content)
    }

    /**
     *  Runs the golden scenario.
     *
     *  @return  This runner (for chaining assertions).
     */
    def run(): GoldenScenarioRunner =
    {
        val llm           = new JSONFileLLMProvider(scenarioPath)
        val messageStore  = new CapturingMessageStore()
        val runStore      = new CapturingRunStore()
        val accounting    = new StubTokenAccounting()
        val settings      = AppSettings(general = GeneralSettings(maxAgentLoopIterations = 20, contextBudgetTokens = 8000))
        val commandRegistry = CommandRegistry()
        // Register all standard tools
        List(FilesRead, FilesWrite, FilesList, FilesSearch, FilesStat).foreach(t => commandRegistry.register(t))
        List(MemorySet, MemoryGet, MemoryList).foreach(t => commandRegistry.register(t))

        val virtualShell  = new VirtualShell(commandRegistry)

        val session = Session(
            id        = "golden-session",
            title     = "Golden Scenario",
            createdAt = "",
            updatedAt = "",
            model     = llm.modelName,
            rootPath  = Some(tempDir.toString)
        )

        val userMsg = Message(
            id        = "user-1",
            sessionId = session.id,
            role      = MessageRole.User,
            content   = "Execute the scenario.",
            timestamp = ""
        )

        // Build AgentLoop with capturing dependencies
        val loop = new AgentLoop(
            initialLLMProvider = llm,
            initialVLMProvider = None,
            messageStore       = messageStore,
            runStore           = runStore,
            agentTurnStore     = new AgentTurnStore() { override def insert(t: agentica.session.AgentTurn): Unit = () },
            tokenAccounting    = accounting,
            virtualShell       = virtualShell,
            initialSettings    = settings,
            scopeStore         = GoldenScenarioRunner.allowAllScopeStore,
            memoryStore        = MemoryStore.Empty,
            sessionStore       = new SessionStore()
        )
        {
            // Note: buildCtx override removed since AgentLoop now uses shared context
            // Test dependencies are injected through the constructor parameters
        }

        // Run the loop and capture events
        loop.run(
            session         = session,
            history         = Nil,
            userMsg         = userMsg,
            traceId         = "golden-trace",
            cancelFlag      = new AtomicBoolean(false),
            permissionCoordinator = new PermissionCoordinator("test-run"),
            emitToken       = _ => (),
            emitEvent  = evt =>
            {
                events.append(evt)
                evt match
                {
                    case AgentEvent.ToolCallStart(cmd, _) => toolCalls.append(cmd)
                    case AgentEvent.Final(msgId, _)       => finalMsgId = Some(msgId)
                    case _                                 => ()
                }
            }
        )

        // Extract final answer from message store
        finalMsgId.flatMap(id => messageStore.appended.find(_.id == id)).foreach(m => finalAnswer = Some(m.content))

        this
    }

    /**
     *  Returns the captured events for inspection.
     *  @return  Events in the order they were emitted.
     */
    def capturedEvents: List[AgentEvent] = events.toList

    /**
     *  Returns the captured tool calls (raw command strings) in order.
     *  @return  Canonical display strings for captured calls.
     */
    def capturedToolCalls: List[String] = toolCalls.toList

    /**
     *  Returns the captured ToolRun records in order.
     *  @return  Captured tool-run records.
     */
    def capturedToolRuns: List[ToolRun] = toolRuns.toList

    /**
     *  Returns the final answer text, if any.
     *  @return  Final assistant answer, or `None` when no final message was captured.
     */
    def finalAnswerText: Option[String] = finalAnswer

    /**
     *  Asserts that the tool call sequence matches expected commands.
     *  Commands are matched order-insensitively on their arguments: the
     *  `family_verb` head must be equal and the `key=value` tokens must match
     *  as a set, so argument order in hand-written expectations does not matter.
     *
     *  @param expected  Expected command strings in order.
     *  @return          This runner for fluent chaining.
     *  @throws AssertionError  if the sequence does not match.
     */
    def assertToolSequence(expected: String*): GoldenScenarioRunner =
    {
        val actual             = capturedToolCalls
        val normalizedActual   = actual.map(normalizedDisplay)
        val normalizedExpected = expected.toList.map(normalizedDisplay)
        assert(
            normalizedActual == normalizedExpected,
            s"Tool sequence mismatch.\nExpected: ${expected.mkString("[", ", ", "]")}\nActual:   ${actual.mkString("[", ", ", "]")}"
        )
        this
    }

    /**
     *  Comparison-only normal form of a canonical display string: the
     *  `family_verb` head plus its argument tokens sorted. Tokens are split on
     *  whitespace outside double quotes; a `\"` escape inside quotes does not
     *  end the quoted span. This is not a command parser — both sides of the
     *  comparison go through the same transformation, so quoting only needs to
     *  be consistent, not interpreted.
     */
    private def normalizedDisplay(cmd: String): (String, List[String]) =
    {
        val tokens  = mutable.ListBuffer.empty[String]
        val current = new StringBuilder
        var inQuote = false
        var i       = 0
        while (i < cmd.length)
        {
            val c = cmd.charAt(i)
            if (c == '\\' && inQuote && i + 1 < cmd.length && cmd.charAt(i + 1) == '"')
            {
                current.append(c)
                current.append(cmd.charAt(i + 1))
                i += 2
            }
            else if (c == '"')
            {
                inQuote = !inQuote
                current.append(c)
                i += 1
            }
            else if ((c == ' ' || c == '\t') && !inQuote)
            {
                if (current.nonEmpty)
                {
                    tokens += current.toString
                    current.clear()
                }
                i += 1
            }
            else
            {
                current.append(c)
                i += 1
            }
        }
        if (current.nonEmpty) tokens += current.toString
        val parts = tokens.toList
        (parts.headOption.getOrElse(""), parts.drop(1).sorted)
    }

    /**
     *  Asserts that the final answer contains the expected substring.
     *
     *  @param expected  Substring expected in the final answer.
     *  @return          This runner for fluent chaining.
     *  @throws AssertionError  if the final answer does not contain the substring.
     */
    def assertFinalAnswerContains(expected: String): GoldenScenarioRunner =
    {
        assert(
            finalAnswer.exists(_.contains(expected)),
            s"Final answer does not contain '$expected'.\nActual: ${finalAnswer.getOrElse("(none)")}"
        )
        this
    }

    /**
     *  Asserts that the final answer equals the expected string (trimmed).
     *
     *  @param expected  Expected final answer text.
     *  @return          This runner for fluent chaining.
     *  @throws AssertionError  if the final answer does not match.
     */
    def assertFinalAnswerEquals(expected: String): GoldenScenarioRunner =
    {
        assert(
            finalAnswer.map(_.trim) == Some(expected.trim),
            s"Final answer mismatch.\nExpected: $expected\nActual:   ${finalAnswer.getOrElse("(none)")}"
        )
        this
    }

    /**
     *  Cleans up the temporary workspace directory.
     *  Should be called in a finally block or afterEach.
     */
    def cleanup(): Unit =
    {
        def deleteRecursively(path: Path): Unit =
        {
            if (Files.isDirectory(path))
            {
                Files.list(path).forEach(deleteRecursively)
            }
            Files.deleteIfExists(path)
        }
        deleteRecursively(tempDir)
    }
}

/** Shared test doubles for golden scenario replays. */
object GoldenScenarioRunner
{
    /** Scope store that treats every gated resource as pre-approved. */
    val allowAllScopeStore: ScopeStore = new ScopeStore
    {
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean = true
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit = ()
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
        def deleteForSession(sessionId: String): Unit = ()
    }
}
