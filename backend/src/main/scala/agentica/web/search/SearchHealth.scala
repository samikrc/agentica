package agentica.web.search

/**
 *  Circuit-breaker state for one remote search engine.
 *  @param consecutiveFailures       Number of consecutive failures while closed.
 *  @param openedAt                  Millisecond timestamp when the circuit opened.
 *  @param halfOpenProbeInFlight     Whether the single half-open probe is already reserved.
 */
case class EngineHealth(
    consecutiveFailures: Int = 0,
    openedAt: Option[Long] = None,
    halfOpenProbeInFlight: Boolean = false
)

/**
 *  Thread-safe process-wide circuit-breaker registry for remote search engines.
 *  Search blocks are normally IP-level, so health intentionally survives individual
 *  agent runs when the owning `WebSearch` tool instance is reused.
 *  @param maxConsecutiveFailures  Failures required before a circuit opens.
 *  @param cooldownMs              Milliseconds before an open circuit admits one probe.
 *  @param nowMillis               Millisecond clock, injectable for deterministic tests.
 */
class SearchHealth(
    maxConsecutiveFailures: Int = 2,
    cooldownMs: Long = 5 * 60 * 1000L,
    nowMillis: () => Long = () => System.currentTimeMillis()
)
{
    private val states = scala.collection.mutable.Map.empty[String, EngineHealth]

    /**
     *  Determines whether an engine may be attempted and atomically reserves a half-open probe.
     *  @param engine  Engine name.
     *  @return        `true` when the circuit is closed or this caller owns the half-open probe.
     */
    def canAttempt(engine: String): Boolean = synchronized {
        val state = states.getOrElse(engine, EngineHealth())
        state.openedAt match
        {
            case None => true
            case Some(openedAt) if nowMillis() - openedAt >= cooldownMs =>
                if (state.halfOpenProbeInFlight) false
                else
                {
                    states.update(engine, state.copy(halfOpenProbeInFlight = true))
                    true
                }
            case Some(_) => false
        }
    }

    /**
     *  Closes an engine circuit after a successful invocation.
     *  @param engine  Engine name.
     */
    def recordSuccess(engine: String): Unit = synchronized {
        states.remove(engine)
        ()
    }

    /**
     *  Determines whether a failure class represents remote engine health rather than local configuration.
     *  @param kind  Classified failure kind.
     *  @return      `true` when the failure should count toward opening the circuit.
     */
    private def tripsCircuit(kind: SearchFailureKind): Boolean =
        kind match
        {
            case SearchFailureKind.Auth | SearchFailureKind.CircuitOpen => false
            case _                                                      => true
        }

    /**
     *  Records one failed engine invocation and opens or refreshes the circuit as needed.
     *  Empty result sets are successes and must not be passed here. Authentication and
     *  circuit-open pseudo-failures are local/configuration conditions and do not count.
     *  @param engine  Engine name.
     *  @param kind    Classified failure kind.
     */
    def recordFailure(engine: String, kind: SearchFailureKind): Unit = synchronized {
        val current = states.getOrElse(engine, EngineHealth())
        if (tripsCircuit(kind))
        {
            val failures =
                if (current.openedAt.nonEmpty) maxConsecutiveFailures
                else current.consecutiveFailures + 1
            val openedAt =
                if (current.openedAt.nonEmpty || failures >= maxConsecutiveFailures) Some(nowMillis())
                else None
            states.update(engine, EngineHealth(
                consecutiveFailures    = failures,
                openedAt               = openedAt,
                halfOpenProbeInFlight  = false
            ))
        }
        else if (current.halfOpenProbeInFlight) {
            states.update(engine, current.copy(halfOpenProbeInFlight = false))
        }
    }

    /**
     *  Returns an immutable point-in-time health snapshot for diagnostics.
     *  @return  Engine health keyed by engine name.
     */
    def snapshot: Map[String, EngineHealth] = synchronized {
        states.toMap
    }

    /**
     *  Clears all health state for one engine, normally after its configuration changes.
     *  @param engine  Engine name.
     */
    def reset(engine: String): Unit = synchronized {
        states.remove(engine)
        ()
    }
}
