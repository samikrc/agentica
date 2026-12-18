package agentica.web.search

import org.scalatest.funsuite.AnyFunSuite

/** Unit tests for the search-engine circuit breaker. */
class SearchHealthTest extends AnyFunSuite
{

    test("circuit opens after consecutive failures and blocks attempts during cooldown") {
        var now = 0L
        val health = new SearchHealth(maxConsecutiveFailures = 2, cooldownMs = 100, nowMillis = () => now)

        assert(health.canAttempt("engine"))
        health.recordFailure("engine", SearchFailureKind.Timeout)
        assert(health.canAttempt("engine"))
        health.recordFailure("engine", SearchFailureKind.Timeout)
        assert(!health.canAttempt("engine"))

        now = 99
        assert(!health.canAttempt("engine"))
    }

    test("half-open admits only one probe and failure reopens the circuit") {
        var now = 0L
        val health = new SearchHealth(maxConsecutiveFailures = 2, cooldownMs = 100, nowMillis = () => now)
        health.recordFailure("engine", SearchFailureKind.Server)
        health.recordFailure("engine", SearchFailureKind.Server)

        now = 100
        assert(health.canAttempt("engine"))
        assert(!health.canAttempt("engine"))
        health.recordFailure("engine", SearchFailureKind.Server)
        assert(!health.canAttempt("engine"))

        now = 200
        assert(health.canAttempt("engine"))
    }

    test("success closes the circuit and resets consecutive failures") {
        var now = 0L
        val health = new SearchHealth(maxConsecutiveFailures = 2, cooldownMs = 100, nowMillis = () => now)
        health.recordFailure("engine", SearchFailureKind.Server)
        health.recordFailure("engine", SearchFailureKind.Server)
        now = 100
        assert(health.canAttempt("engine"))

        health.recordSuccess("engine")
        assert(health.canAttempt("engine"))
        assert(!health.snapshot.contains("engine"))
    }

    test("malformed parser failures count as remote engine health failures") {
        val health = new SearchHealth(maxConsecutiveFailures = 1, cooldownMs = 100)
        health.recordFailure("keyless", SearchFailureKind.Malformed)
        assert(!health.canAttempt("keyless"))
    }

    test("authentication failures do not count as remote engine health failures") {
        val health = new SearchHealth(maxConsecutiveFailures = 1, cooldownMs = 100)
        health.recordFailure("keyed", SearchFailureKind.Auth)
        assert(health.canAttempt("keyed"))
        assert(!health.snapshot.contains("keyed"))
    }

    test("authentication failure during a half-open probe releases the probe reservation") {
        var now = 0L
        val health = new SearchHealth(maxConsecutiveFailures = 1, cooldownMs = 100, nowMillis = () => now)
        health.recordFailure("keyed", SearchFailureKind.Timeout)
        now = 100
        assert(health.canAttempt("keyed"))
        assert(!health.canAttempt("keyed"))

        health.recordFailure("keyed", SearchFailureKind.Auth)
        assert(health.canAttempt("keyed"))
    }

    test("reset clears one engine without affecting another") {
        val health = new SearchHealth(maxConsecutiveFailures = 1, cooldownMs = 100)
        health.recordFailure("a", SearchFailureKind.Server)
        health.recordFailure("b", SearchFailureKind.Server)
        health.reset("a")
        assert(health.canAttempt("a"))
        assert(!health.canAttempt("b"))
    }
}
