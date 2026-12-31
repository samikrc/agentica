package agentica.server

import agentica.secrets.{APIKeyService, APIKeySlugs, KeychainAPIKeyStore}
import agentica.settings.{AppSettings, SettingsStore}
import agentica.testutil.FakeKeyring
import cask.Request
import io.undertow.Undertow
import org.scalatest.funsuite.AnyFunSuite
import java.net.ServerSocket
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.Files

/** Route-level tests for authenticated provider key writes and clears. */
class SecretRoutesTest extends AnyFunSuite
{
    /**
     *  Builds a key service backed by a fake keychain.
     *
     *  @param store    Temporary settings store.
     *  @param fake     Fake keychain backend.
     *  @return         Configured key service.
     */
    private def serviceFor(store: SettingsStore, fake: FakeKeyring): APIKeyService =
    {
        new APIKeyService(store, new KeychainAPIKeyStore("Agentica", 200L, fake.keyring()), _ => None)
    }

    /**
     *  Runs a test against a temporary SecretRoutes server.
     *
     *  @param store    Settings store.
     *  @param service  Key service.
     *  @param body     Test body receiving the server port.
     */
    private def withServer(store: SettingsStore, service: APIKeyService)(body: Int => Unit): Unit =
    {
        val socket = new ServerSocket(0)
        val port   = socket.getLocalPort
        socket.close()
        val auth: Request => Either[String, Unit] = request =>
            if (request.headers.get("authorization").flatMap(_.headOption).contains("Bearer test-token")) Right(())
            else Left("Invalid bearer token")
        val routes = SecretRoutes(store, service, authValidator = auth)
        val app = new cask.Main
        {
            override val allRoutes = Seq(routes)
            override val host = "127.0.0.1"
            override val port = 0
        }
        val server = Undertow.builder()
            .addHttpListener(port, "127.0.0.1")
            .setHandler(app.defaultHandler)
            .build()
        server.start()
        try body(port)
        finally server.stop()
    }

    /**
     *  Sends one HTTP request.
     *
     *  @param port    Server port.
     *  @param method  HTTP method.
     *  @param path    Request path.
     *  @param body    Optional request body.
     *  @param token   Optional bearer token.
     *  @return        HTTP response.
     */
    private def request(port: Int, method: String, path: String, body: Option[String], token: Option[String]): HttpResponse[String] =
    {
        val builder = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json")
        token.foreach(t => builder.header("Authorization", s"Bearer $t"))
        body match
        {
            case Some(text) => builder.method(method, HttpRequest.BodyPublishers.ofString(text))
            case None       => builder.method(method, HttpRequest.BodyPublishers.noBody())
        }
        HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    test("PUT stores a key and DELETE clears it with auth") {
        val path    = Files.createTempFile("secret-routes-", ".json")
        val store   = SettingsStore(path)
        val fake = new FakeKeyring()
        val service = serviceFor(store, fake)
        withServer(store, service) { port =>
            val denied = request(port, "PUT", "/keys/brave", Some("""{"value":"nope"}"""), None)
            assert(denied.statusCode() == 401)
            assert(!fake.values.contains("Agentica:brave"))

            val put = request(port, "PUT", "/keys/brave", Some("""{"value":"route-secret"}"""), Some("test-token"))
            assert(put.statusCode() == 200)
            val putJson = ujson.read(put.body())
            assert(putJson("web")("braveAPIKey").str.isEmpty)
            assert(putJson("web")("braveAPIKeySet").bool)
            assert(putJson("web")("braveAPIKeySource").str == "keychain")
            assert(!put.body().contains("route-secret"))
            assert(fake.values("Agentica:brave") == "route-secret")
            assert(store.load().web.braveAPIKey.isEmpty)

            val deleted = request(port, "DELETE", "/keys/brave", None, Some("test-token"))
            assert(deleted.statusCode() == 200)
            val deleteJson = ujson.read(deleted.body())
            assert(!deleteJson("web")("braveAPIKeySet").bool)
            assert(!fake.values.contains("Agentica:brave"))
        }
        Files.deleteIfExists(path)
    }

    test("PUT falls back to settings when keychain is unavailable") {
        val path    = Files.createTempFile("secret-routes-fallback-", ".json")
        val store   = SettingsStore(path)
        val fake = new FakeKeyring()
        fake.probeAction = () => throw RuntimeException("keychain unavailable")
        val service = serviceFor(store, fake)
        withServer(store, service) { port =>
            val put = request(port, "PUT", "/keys/tavily", Some("""{"value":"fallback-secret"}"""), Some("test-token"))
            assert(put.statusCode() == 200)
            val json = ujson.read(put.body())
            assert(json("web")("tavilyAPIKeySource").str == "config")
            assert(json("keychainAvailable").bool == false)
            assert(store.load().web.tavilyAPIKey == "fallback-secret")
        }
        Files.deleteIfExists(path)
    }

    test("PUT rejects unknown slugs and blank values") {
        val path    = Files.createTempFile("secret-routes-invalid-", ".json")
        val store   = SettingsStore(path)
        val fake = new FakeKeyring()
        val service = serviceFor(store, fake)
        withServer(store, service) { port =>
            val badSlug = request(port, "PUT", "/keys/unknown", Some("""{"value":"x"}"""), Some("test-token"))
            assert(badSlug.statusCode() == 400)
            val blank = request(port, "PUT", "/keys/llm", Some("""{"value":"  "}"""), Some("test-token"))
            assert(blank.statusCode() == 400)
            assert(!fake.values.contains("Agentica:llm"))
        }
        Files.deleteIfExists(path)
    }
}
