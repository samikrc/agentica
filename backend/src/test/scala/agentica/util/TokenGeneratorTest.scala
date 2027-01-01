package agentica.util

import org.scalatest.funsuite.AnyFunSuite

/** Unit tests for local bearer-token generation. */
class TokenGeneratorTest extends AnyFunSuite
{
    test("nextToken returns distinct 16-character hex tokens") {
        val first  = TokenGenerator.nextToken()
        val second = TokenGenerator.nextToken()
        assert(first.length == 16)
        assert(first.matches("[0-9a-f]{16}"))
        assert(first != second)
    }
}
