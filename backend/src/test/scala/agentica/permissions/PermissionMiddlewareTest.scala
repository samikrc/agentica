package agentica.permissions

import agentica.agent.AgentEvent
import agentica.llm.{LLMProvider, LLMResponse, ToolSpec}
import agentica.session.{MemoryStore, Message, Session}
import agentica.shell.{CommandRegistry, SessionScratchpad, VirtualShell}
import agentica.tools.{ArgError, ArgSpec, CommandSchema, DataServices, ExecutionContext, ModelProviders, PermissionServices, PermissionTarget, Tool, ToolResult, ToolStatus}
import org.scalatest.funsuite.AnyFunSuite
import scala.collection.mutable.ListBuffer

/**
 *  Gating tests for [[PermissionMiddleware]] in the [[VirtualShell]] chain.
 *
 *  Covers: pass-through when a grant exists, prompt → grant → dispatch on
 *  approval, prompt → `permission_denied` short-circuit on denial, no gating
 *  for non-sensitive tools, and `permissionTarget` not being consulted when
 *  arguments fail validation.
 */
class PermissionMiddlewareTest extends AnyFunSuite
{

    /** Tool stub whose `permissionTarget` may be fixed to a sensitive target; records usage. */
    private class GatedTool(sensitive: Boolean, extraTargets: List[PermissionTarget] = Nil)
        extends Tool[Map[String, String], String]
    {
        var executeCalls = 0
        var targetCalls  = 0

        val name: String = "test_gated"
        val schema: CommandSchema = CommandSchema(
            fullName = name,
            summary  = "Gate stub for permission tests",
            args     = List(ArgSpec("x", "optional arg", required = false)),
            example  = """test_gated x=1"""
        )

        /** Rejects only the sentinel `bad` argument and otherwise accepts the input. */
        def validate(args: Map[String, String]): Either[ArgError, Map[String, String]] =
            if (args.contains("bad")) Left(ArgError("bad args", Some("bad"))) else Right(args)

        override def permissionTarget(input: Map[String, String], ctx: ExecutionContext): Option[PermissionTarget] =
        {
            targetCalls += 1
            if (sensitive) Some(PermissionTarget(grantKey = "grant://key", displayPath = Some("target/path")))
            else None
        }

        override def permissionTargets(input: Map[String, String], ctx: ExecutionContext): List[PermissionTarget] =
            permissionTarget(input, ctx).toList ++ extraTargets

        /** Records execution and returns the fixed stub output. */
        def execute(input: Map[String, String], ctx: ExecutionContext): String =
        {
            executeCalls += 1
            "executed"
        }

        /** Returns a successful empty tool result for the stub. */
        def render(output: String, ctx: ExecutionContext): ToolResult = ToolResult(ToolStatus.Ok)
    }

    /** ScopeStore stub with a controllable grant result and an `addGrant` counter. */
    private class GrantableStore(granted: Boolean) extends ScopeStore
    {
        var addGrantCalls = 0
        var lastDecision  = Option.empty[GrantDecision.Granted]
        val decisions     = ListBuffer.empty[GrantDecision.Granted]
        val checked       = ListBuffer.empty[String]
        /** Records the checked path and returns this store's fixed grant result. */
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean =
        {
            checked += resolvedPath
            granted
        }
        /** Records the grant decision for later assertions. */
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit =
        {
            addGrantCalls += 1
            lastDecision = Some(decision)
            decisions += decision
        }
        /** Ignores one-shot consumption because grant lifetimes are not modeled. */
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
        /** Ignores session cleanup because grants are not session-scoped in the stub. */
        def deleteForSession(sessionId: String): Unit = ()
    }

    /** Provider stub; never invoked because tools dispatch, not the model. */
    private val nullProvider: LLMProvider = new LLMProvider
    {
        val modelName: String = "null"
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            throw UnsupportedOperationException("not used")
        override def streamResponses(input: List[Message], onToken: String => Unit,
                                     previousResponseId: Option[String],
                                     tools: List[ToolSpec]): LLMResponse =
            throw UnsupportedOperationException("not used")
    }

    /**
     *  Builds an ExecutionContext whose event handler records all events and
     *  auto-resolves `PermissionRequired` prompts with `decision` when present.
     */
    private def ctx(
        store:       ScopeStore,
        coordinator: PermissionCoordinator,
        events:      ListBuffer[AgentEvent],
        decision:    Option[GrantDecision]
    ): ExecutionContext =
        ExecutionContext(
            session         = Session("s1", "Test", "", "", "test-model", Some("/tmp")),
            traceId         = "perm-middleware-test",
            onEvent         = e =>
            {
                events += e
                e match
                {
                    case AgentEvent.PermissionRequired(requestId, _, _, _, _) =>
                        decision.foreach(coordinator.resolve(requestId, _))
                    case _ => ()
                }
            },
            permissions     = PermissionServices(
                scopeStore  = store,
                coordinator = coordinator
            ),
            data            = DataServices(
                scratchpad  = SessionScratchpad(),
                memoryStore = MemoryStore.Empty
            ),
            models          = ModelProviders(
                llm = nullProvider,
                vlm = None
            )
        )

    /** Registers a `GatedTool` and returns `(shell, tool)`. */
    private def shellWith(sensitive: Boolean): (VirtualShell, GatedTool) =
    {
        val tool = new GatedTool(sensitive)
        val reg  = new CommandRegistry()
        reg.register(tool)
        (new VirtualShell(reg), tool)
    }

    test("existing grant dispatches without prompting") {
        val (shell, tool) = shellWith(sensitive = true)
        val coordinator   = new PermissionCoordinator("run-granted")
        val events        = ListBuffer.empty[AgentEvent]

        shell.executeNative("test_gated", "{}", ctx(GrantableStore(granted = true), coordinator, events, None))

        assert(tool.executeCalls == 1)
        assert(tool.targetCalls == 1)
        assert(events.collect { case e: AgentEvent.PermissionRequired => e }.isEmpty,
            "no prompt should fire when a grant covers the target")
    }

    test("granted prompt stores the grant and dispatches") {
        val (shell, tool) = shellWith(sensitive = true)
        val store         = GrantableStore(granted = false)
        val coordinator   = new PermissionCoordinator("run-prompt-granted")
        val events        = ListBuffer.empty[AgentEvent]

        val (_, resp) = shell.executeNative("test_gated", "{}",
            ctx(store, coordinator, events, Some(GrantDecision.Granted(GrantTTL.ForSession, None))))

        assert(!resp.text.contains("error:"), s"expected success, got: ${resp.text}")
        assert(events.collect { case e: AgentEvent.PermissionRequired => e }.length == 1)
        assert(store.addGrantCalls == 1)
        assert(tool.executeCalls == 1)
    }

    test("denied prompt short-circuits with permission_denied and skips dispatch") {
        val (shell, tool) = shellWith(sensitive = true)
        val coordinator   = new PermissionCoordinator("run-denied")
        val events        = ListBuffer.empty[AgentEvent]

        val (_, resp) = shell.executeNative("test_gated", "{}",
            ctx(GrantableStore(granted = false), coordinator, events, Some(GrantDecision.Denied)))

        assert(resp.text.contains("error: permission_denied"),
            s"expected permission_denied, got: ${resp.text}")
        assert(events.collect { case e: AgentEvent.PermissionRequired => e }.length == 1)
        assert(tool.executeCalls == 0, "dispatch must not run on denial")
    }

    test("non-sensitive tool passes through with no target lookup and no prompt") {
        val (shell, tool) = shellWith(sensitive = false)
        val coordinator   = new PermissionCoordinator("run-nonsensitive")
        val events        = ListBuffer.empty[AgentEvent]

        shell.executeNative("test_gated", "{}",
            ctx(GrantableStore(granted = false), coordinator, events, None))

        assert(tool.executeCalls == 1)
        assert(tool.targetCalls == 1, "permissionTarget is still consulted; its None means ungated")
        assert(events.collect { case e: AgentEvent.PermissionRequired => e }.isEmpty)
    }

    test("multiple targets are checked in declaration order") {
        val extra = PermissionTarget(grantKey = "grant://second", displayPath = Some("second/path"))
        val tool  = new GatedTool(sensitive = true, extraTargets = List(extra))
        val reg   = new CommandRegistry()
        reg.register(tool)
        val shell       = new VirtualShell(reg)
        val store       = GrantableStore(granted = true)
        val coordinator = new PermissionCoordinator("run-multitarget")
        val events      = ListBuffer.empty[AgentEvent]

        shell.executeNative("test_gated", "{}", ctx(store, coordinator, events, None))

        assert(tool.executeCalls == 1)
        assert(store.checked.toList == List("grant://key", "grant://second"))
        assert(events.collect { case e: AgentEvent.PermissionRequired => e }.isEmpty)
    }

    test("target default prefix scopes a grant when the client omits one") {
        val extra = PermissionTarget(
            grantKey      = "grant://second",
            displayPath   = Some("second/path"),
            defaultPrefix = Some("grant://second")
        )
        val tool = new GatedTool(sensitive = true, extraTargets = List(extra))
        val reg  = new CommandRegistry()
        reg.register(tool)
        val shell       = new VirtualShell(reg)
        val store       = GrantableStore(granted = false)
        val coordinator = new PermissionCoordinator("run-default-prefix")
        val events      = ListBuffer.empty[AgentEvent]

        shell.executeNative("test_gated", "{}",
            ctx(store, coordinator, events,
                Some(GrantDecision.Granted(GrantTTL.ForSession, None))))

        assert(store.addGrantCalls == 2)
        assert(store.lastDecision.flatMap(_.pathPrefix).contains("grant://second"))
        val prompts = events.collect { case e: AgentEvent.PermissionRequired => e }
        assert(prompts.length == 1)
        assert(prompts.head.path.contains("target/path + second/path"))
        assert(prompts.head.targets.map(_.key) == List("grant://key", "grant://second"))
        assert(prompts.head.targets.map(_.label) == List("target/path", "second/path"))
    }

    test("one decision grants every missing target") {
        val extra = PermissionTarget(grantKey = "grant://second", displayPath = Some("second/path"))
        val tool  = new GatedTool(sensitive = true, extraTargets = List(extra))
        val reg   = new CommandRegistry()
        reg.register(tool)
        val shell       = new VirtualShell(reg)
        val store       = GrantableStore(granted = false)
        val coordinator = new PermissionCoordinator("run-combined-grant")
        val events      = ListBuffer.empty[AgentEvent]

        val (_, resp) = shell.executeNative("test_gated", "{}",
            ctx(store, coordinator, events,
                Some(GrantDecision.Granted(GrantTTL.Once, None))))

        assert(!resp.text.contains("error:"))
        assert(store.addGrantCalls == 2)
        assert(tool.executeCalls == 1)
    }

    test("per-target decisions apply independent TTLs") {
        val extra = PermissionTarget(grantKey = "grant://second", displayPath = Some("second/path"))
        val tool  = new GatedTool(sensitive = true, extraTargets = List(extra))
        val reg   = new CommandRegistry()
        reg.register(tool)
        val shell       = new VirtualShell(reg)
        val store       = GrantableStore(granted = false)
        val coordinator = new PermissionCoordinator("run-pertarget-grant")
        val events      = ListBuffer.empty[AgentEvent]

        val (_, resp) = shell.executeNative("test_gated", "{}",
            ctx(store, coordinator, events,
                Some(GrantDecision.PerTarget(List(
                    PermissionTargetDecision("grant://key", Some(GrantTTL.ForSession)),
                    PermissionTargetDecision("grant://second", Some(GrantTTL.Once))
                )))))

        assert(!resp.text.contains("error:"))
        assert(store.decisions.map(_.ttl).toList == List(GrantTTL.ForSession, GrantTTL.Once))
        assert(tool.executeCalls == 1)
    }

    test("per-target denial skips dispatch but preserves explicitly approved grants") {
        val extra = PermissionTarget(grantKey = "grant://second", displayPath = Some("second/path"))
        val tool  = new GatedTool(sensitive = true, extraTargets = List(extra))
        val reg   = new CommandRegistry()
        reg.register(tool)
        val shell       = new VirtualShell(reg)
        val store       = GrantableStore(granted = false)
        val coordinator = new PermissionCoordinator("run-pertarget-denial")
        val events      = ListBuffer.empty[AgentEvent]

        val (_, resp) = shell.executeNative("test_gated", "{}",
            ctx(store, coordinator, events,
                Some(GrantDecision.PerTarget(List(
                    PermissionTargetDecision("grant://key", Some(GrantTTL.ForSession)),
                    PermissionTargetDecision("grant://second", None)
                )))))

        assert(resp.text.contains("error: permission_denied"))
        assert(resp.text.contains("second/path"))
        assert(store.addGrantCalls == 1)
        assert(store.decisions.map(_.ttl).toList == List(GrantTTL.ForSession))
        assert(tool.executeCalls == 0)
    }

    test("suspicious URL grants are constrained to once even when always is returned") {
        val suspicious = PermissionTarget(
            grantKey      = "web_fetch:suspicious:example.com",
            displayPath   = Some("suspicious outbound URL: example.com"),
            defaultPrefix = Some("web_fetch:suspicious:example.com"),
            kind          = PermissionTargetKind.SuspiciousURL,
            fullURL       = Some("https://example.com/report?token=opaque"),
            reason        = Some("high-entropy query value")
        )
        val tool = new GatedTool(sensitive = false, extraTargets = List(suspicious))
        val reg  = new CommandRegistry()
        reg.register(tool)
        val shell       = new VirtualShell(reg)
        val store       = GrantableStore(granted = false)
        val coordinator = new PermissionCoordinator("run-suspicious-once")
        val events      = ListBuffer.empty[AgentEvent]

        shell.executeNative("test_gated", "{}",
            ctx(store, coordinator, events,
                Some(GrantDecision.Granted(GrantTTL.Always, None))))

        assert(store.decisions.map(_.ttl).toList == List(GrantTTL.Once))
        val prompt = events.collectFirst { case e: AgentEvent.PermissionRequired => e }.get
        assert(prompt.targets.head.kind == PermissionTargetKind.SuspiciousURL)
        assert(prompt.targets.head.fullURL.contains("https://example.com/report?token=opaque"))
        assert(prompt.targets.head.reason.contains("high-entropy query value"))
    }

    test("denial on combined targets skips dispatch") {
        val extra = PermissionTarget(grantKey = "grant://second", displayPath = Some("second/path"))
        val tool  = new GatedTool(sensitive = true, extraTargets = List(extra))
        val reg   = new CommandRegistry()
        reg.register(tool)
        val shell       = new VirtualShell(reg)
        val store       = GrantableStore(granted = false)
        val coordinator = new PermissionCoordinator("run-multitarget-denied")
        val events      = ListBuffer.empty[AgentEvent]

        val (_, resp) = shell.executeNative("test_gated", "{}",
            ctx(store, coordinator, events, Some(GrantDecision.Denied)))

        assert(resp.text.contains("error: permission_denied"))
        assert(store.checked.toList == List("grant://key", "grant://second"))
        assert(tool.executeCalls == 0)
    }

    test("permissionTarget is not consulted when arguments fail validation") {
        val (shell, tool) = shellWith(sensitive = true)
        val coordinator   = new PermissionCoordinator("run-badargs")
        val events        = ListBuffer.empty[AgentEvent]

        val (_, resp) = shell.executeNative("test_gated", """{"bad":"x"}""",
            ctx(GrantableStore(granted = false), coordinator, events, Some(GrantDecision.Denied)))

        assert(resp.text.contains("error:"), s"expected an error result, got: ${resp.text}")
        assert(tool.targetCalls == 0, "permissionTarget must not run on invalid args")
        assert(events.collect { case e: AgentEvent.PermissionRequired => e }.isEmpty)
    }
}
