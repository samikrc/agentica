package agentica.testutil

import com.github.javakeyring.{Keyring, PasswordAccessException}
import com.github.javakeyring.internal.KeyringBackend
import scala.collection.mutable

/**
 *  Test helper that builds a real [[Keyring]] around an in-memory backend.
 *  Used to test keychain behavior without touching the host OS credential store.
 */
class FakeKeyring
{
    /** Stored secrets keyed by `service:account`. */
    val values: mutable.Map[String, String] = mutable.Map.empty

    /** Action executed when the synthetic probe account is read. */
    var probeAction: () => Unit = () => ()

    /** Number of probe reads performed. */
    var probeCalls: Int = 0

    /** Number of non-probe reads performed. */
    var getCalls: Int = 0

    /**
     *  Builds a [[Keyring]] backed by this fake store.
     *
     *  @return  Keyring instance using the in-memory backend.
     */
    def keyring(): Keyring =
    {
        val backend = new KeyringBackend
        {
            /**
             *  Reads a secret or runs the probe action for the probe account.
             *
             *  @param service  Service name.
             *  @param account  Account name.
             *  @return         Stored secret.
             *  @throws PasswordAccessException when the account is absent.
             */
            def getPassword(service: String, account: String): String =
            {
                if (account == "__agentica_probe__")
                {
                    probeCalls += 1
                    probeAction()
                    throw PasswordAccessException("probe account absent")
                }
                getCalls += 1
                values.getOrElse(s"$service:$account", throw PasswordAccessException("secret not found"))
            }

            /**
             *  Writes a secret into the fake store.
             *
             *  @param service  Service name.
             *  @param account  Account name.
             *  @param value    Secret value.
             */
            def setPassword(service: String, account: String, value: String): Unit =
                values(s"$service:$account") = value

            /**
             *  Deletes a secret from the fake store.
             *
             *  @param service  Service name.
             *  @param account  Account name.
             */
            def deletePassword(service: String, account: String): Unit =
                values.remove(s"$service:$account")

            /** Closes the fake backend; no resources to release. */
            def close(): Unit = ()
        }
        val constructor = classOf[Keyring].getDeclaredConstructor(classOf[KeyringBackend])
        constructor.setAccessible(true)
        constructor.newInstance(backend)
    }
}
