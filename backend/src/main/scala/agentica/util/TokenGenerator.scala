package agentica.util

import java.security.SecureRandom

/** Generates random bearer tokens for local API authentication. */
object TokenGenerator
{
    /** Number of random bytes in a 64-bit token. */
    val TokenBytes: Int = 8

    private val secureRandom = new SecureRandom()

    /**
     *  Generates a random 64-bit token as 16 lowercase hex characters.
     *
     *  @return Random token string.
     */
    def nextToken(): String =
    {
        val bytes = new Array[Byte](TokenBytes)
        secureRandom.nextBytes(bytes)
        bytes.map("%02x".format(_)).mkString
    }
}
