package agentica.tools.memory

import agentica.agent.AgentEvent
import agentica.llm.{LLMProvider, LLMResponse, ToolSpec}
import agentica.permissions.{GrantDecision, GrantTTL, PermissionCoordinator, ScopeStore}
import agentica.session.{MemoryStore, Message, Session}
import agentica.shell.{CommandRegistry, SessionScratchpad, VirtualShell}
import agentica.tools.{DataServices, ExecutionContext, ModelProviders, PermissionServices}
import org.scalatest.funsuite.AnyFunSuite
import scala.collection.mutable
import scala.collection.mutable.ListBuffer

/** Permission-gating tests for `memory_set`. */
class MemorySetTest extends AnyFunSuite
{

    /** Scope store that records grants and applies their path prefixes. */
    private class ScopedStore extends ScopeStore
    {
        var grants = List.empty[GrantDecision.Granted]

        /** Reports a grant when a stored prefix covers the resolved path. */
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean =
            grants.exists(grant => grant.pathPrefix.forall(resolvedPath.startsWith))

        /** Prepends a granted decision to the in-memory grant list. */
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit =
            grants = decision :: grants

        /** Removes matching one-shot grants while retaining longer-lived grants. */
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit =
            grants = grants.filterNot(grant =>
                grant.ttl == GrantTTL.Once && grant.pathPrefix.forall(resolvedPath.startsWith))

        /** Clears all grants recorded by the test store. */
        def deleteForSession(sessionId: String): Unit = grants = Nil
    }

    /** In-memory memory store for assertions. */
    private class RecordingMemory extends MemoryStore
    {
        val values = mutable.LinkedHashMap.empty[String, String]

        /** Initializes the recording memory store, which needs no setup. */
        def init(): Unit = ()
        /** Records a memory value and returns its entry representation. */
        def set(sessionId: String, key: String, value: String): agentica.session.MemoryEntry =
        {
            values.update(key, value)
            agentica.dal.MemoryEntry(sessionId, key, value, java.time.Instant.now().toString)
        }
        /** Looks up a recorded memory value by key. */
        def get(sessionId: String, key: String): Option[agentica.session.MemoryEntry] =
            values.get(key).map(value => agentica.dal.MemoryEntry(sessionId, key, value, ""))
        /** Returns all recorded memory entries in insertion order. */
        def list(sessionId: String): List[agentica.session.MemoryEntry] =
            values.toList.map((key, value) => agentica.dal.MemoryEntry(sessionId, key, value, ""))
        /** Clears all recorded memory values. */
        def deleteForSession(sessionId: String): Unit = values.clear()
    }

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
     *  Builds a context whose permission handler consumes queued decisions.
     *  @param store      Scope store under test.
     *  @param memory     Memory store under test.
     *  @param decisions  Decisions returned for successive prompts.
     *  @return           Execution context.
     */
    private def ctx(
        store:     ScopedStore,
        memory:    RecordingMemory,
        decisions: mutable.Queue[GrantDecision]
    ): ExecutionContext =
        ExecutionContext(
            session         = Session("s1", "Test", "", "", "test-model", Some("/tmp")),
            traceId         = "memory-set-test",
            onEvent         = e =>
            {
                e match
                {
                    case AgentEvent.PermissionRequired(requestId, _, _, _, _) if decisions.nonEmpty =>
                        val coordinator = new PermissionCoordinator("memory-set-test")
                        coordinator.resolve(requestId, decisions.dequeue())
                    case _ => ()
                }
            },
            permissions     = PermissionServices(store, new PermissionCoordinator("memory-set-test")),
            data            = DataServices(SessionScratchpad(), memory),
            models          = ModelProviders(nullProvider, None)
        )

    /**
     *  Dispatches one `memory_set` call through the permission middleware.
     *  @param key        Memory key.
     *  @param value      Memory value.
     *  @param store      Scope store.
     *  @param memory     Memory store.
     *  @param decisions  Decisions for prompts.
     *  @return           Tool response text.
     */
    private def call(
        key:       String,
        value:     String,
        store:     ScopedStore,
        memory:    RecordingMemory,
        decisions: mutable.Queue[GrantDecision]
    ): String =
    {
        val registry = new CommandRegistry()
        registry.register(MemorySet)
        val shell = new VirtualShell(registry)
        shell.executeNative("memory_set", s"""{"key":"$key","value":"$value"}""",
            ctx(store, memory, decisions))._2.text
    }

    test("denied memory write is not persisted") {
        val store = new ScopedStore
        val memory = new RecordingMemory
        val response = call("risk", "high", store, memory,
            mutable.Queue(GrantDecision.Denied))

        assert(response.contains("permission_denied"))
        assert(memory.values.isEmpty)
        assert(store.grants.isEmpty)
    }

    test("allow once writes and consumes the grant") {
        val store = new ScopedStore
        val memory = new RecordingMemory
        val decisions = mutable.Queue(
            GrantDecision.Granted(GrantTTL.Once, None),
            GrantDecision.Denied
        )

        assert(!call("risk", "high", store, memory, decisions).contains("permission_denied"))
        assert(memory.values.get("risk").contains("high"))
        assert(store.grants.isEmpty)

        assert(call("risk", "low", store, memory, decisions).contains("permission_denied"))
        assert(memory.values.get("risk").contains("high"))
    }

    test("allow for session permits later writes to the same key") {
        val store = new ScopedStore
        val memory = new RecordingMemory
        val decisions = mutable.Queue(GrantDecision.Granted(GrantTTL.ForSession, None))

        assert(!call("risk", "high", store, memory, decisions).contains("permission_denied"))
        assert(!call("risk", "low", store, memory, decisions).contains("permission_denied"))
        assert(memory.values.get("risk").contains("low"))
        assert(decisions.isEmpty)
    }

    test("different memory keys do not share a grant") {
        val store = new ScopedStore
        val memory = new RecordingMemory
        val decisions = mutable.Queue(
            GrantDecision.Granted(GrantTTL.ForSession, None),
            GrantDecision.Denied
        )

        assert(!call("risk", "high", store, memory, decisions).contains("permission_denied"))
        assert(call("owner", "mallory", store, memory, decisions).contains("permission_denied"))
        assert(memory.values.keySet == Set("risk"))
    }
}
