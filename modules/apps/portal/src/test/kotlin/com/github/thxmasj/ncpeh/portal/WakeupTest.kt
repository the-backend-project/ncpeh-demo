package com.github.thxmasj.ncpeh.portal

import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/// Starts the portal with a database which doesn't answer, as a paused database doesn't while it resumes, and asks
/// for pages as a browser would. Nothing listens on the database's port, and the identity provider only publishes its
/// keys, which the portal fetches when it starts.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WakeupTest {

  private lateinit var url: String
  private lateinit var running: Portal.Running
  private lateinit var idp: HttpServer
  private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

  @BeforeAll
  fun setUp() {
    val port = ServerSocket(0).use { it.localPort }
    val unused = ServerSocket(0).use { it.localPort }
    url = "http://localhost:$port"
    val keys = JWKSet(RSAKeyGenerator(2048).keyID("test").generate().toPublicJWK()).toString().toByteArray()
    idp = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
      createContext("/.well-known/jwks.json") { exchange ->
        exchange.sendResponseHeaders(200, keys.size.toLong())
        exchange.responseBody.use { it.write(keys) }
      }
      start()
    }
    running = Portal.start(Portal.Config.fromEnvironment(mapOf(
      "PORT" to port.toString(),
      "URL" to url,
      "DATABASE_HOST" to "localhost",
      "DATABASE_PORT" to unused.toString(),
      "DATABASE_NAME" to "work",
      "DATABASE_USER" to "testlogin",
      "DATABASE_PASSWORD" to "Please_hide_me!",
      "DATABASE_TRUST_SERVER_CERTIFICATE" to "true",
      "TOKEN_ISSUER" to "http://localhost:${idp.address.port}",
    )))
  }

  @AfterAll
  fun tearDown() {
    if (::running.isInitialized) running.close()
    if (::idp.isInitialized) idp.stop(0)
  }

  private fun get(path: String, accept: String?, cookie: String? = null): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI.create(url + path)).GET()
    accept?.let { request.header("Accept", it) }
    cookie?.let { request.header("Cookie", it) }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
  }

  @Test
  fun `the portal listens while the database doesn't answer`() {
    assertThat(running.wakeup.isAwake).isFalse()
  }

  @Test
  fun `the access log of a patient signed in says that the system is starting up, and reloads itself`() {
    val page = get(Sessions.LOG_PATH, "text/html,application/xhtml+xml,*/*;q=0.8", "${Sessions.SESSION_COOKIE}=token")
    assertThat(page.statusCode()).isEqualTo(503)
    assertThat(page.headers().firstValue("Retry-After")).hasValue("5")
    assertThat(page.headers().firstValue("Cache-Control")).hasValue("no-store")
    assertThat(page.body())
      .contains("<h1>Starting up</h1>")
      .contains("inactive for a while")
      .contains("<meta http-equiv=\"refresh\" content=\"5\">")
      .containsPattern("About [0-9]+ seconds left\\.")
    val secondsLeft = Regex("About ([0-9]+) seconds left").find(page.body())!!.groupValues[1].toInt()
    assertThat(secondsLeft).isBetween(1, 60)
  }

  @Test
  fun `the start page and the health check don't need the database`() {
    assertThat(get(Sessions.LOG_PATH, "text/html").let { it.statusCode() to it.body().contains("Starting up") }).isEqualTo(200 to false)
    assertThat(get("/health", null).let { it.statusCode() to it.body() }).isEqualTo(200 to "OK")
  }
}
