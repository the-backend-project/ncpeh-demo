package com.github.thxmasj.ncpeh.treatment

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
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

/// Starts the application with a database which doesn't answer, as a paused database doesn't while it resumes, and
/// asks for pages as a browser would. Nothing listens on the database's port, nor at the identity provider or the
/// contact point, which the pages asked for here don't need.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WakeupTest {

  private lateinit var url: String
  private lateinit var running: Treatment.Running
  private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

  @BeforeAll
  fun setUp() {
    val port = ServerSocket(0).use { it.localPort }
    val unused = ServerSocket(0).use { it.localPort }
    url = "http://localhost:$port"
    running = Treatment.start(Config.fromEnvironment(mapOf(
      "PORT" to port.toString(),
      "DATABASE_HOST" to "localhost",
      "DATABASE_PORT" to unused.toString(),
      "DATABASE_NAME" to "work",
      "DATABASE_USER" to "testlogin",
      "DATABASE_PASSWORD" to "Please_hide_me!",
      "DATABASE_TRUST_SERVER_CERTIFICATE" to "true",
      "URL" to url,
      "ISSUER" to "http://localhost:$unused",
      "CLIENT_ID" to "treatment",
      "NCP_CLIENT_KEY" to ECKeyGenerator(Curve.P_256).keyID("ncp-se").generate().toJSONString(),
      "NCPEH_URL" to "http://localhost:$unused/fhir",
    )))
  }

  @AfterAll
  fun tearDown() {
    if (::running.isInitialized) running.close()
  }

  private fun get(path: String, accept: String?): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI.create(url + path)).GET()
    accept?.let { request.header("Accept", it) }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
  }

  @Test
  fun `the application listens while the database doesn't answer`() {
    assertThat(running.wakeup.isAwake).isFalse()
  }

  @Test
  fun `a page a browser asks for says that the system is starting up, and reloads itself`() {
    val page = get("/summary?identifier=14835840264", "text/html,application/xhtml+xml,*/*;q=0.8")
    assertThat(page.statusCode()).isEqualTo(503)
    assertThat(page.headers().firstValue("Retry-After")).hasValue("5")
    assertThat(page.headers().firstValue("Cache-Control")).hasValue("no-store")
    assertThat(page.body())
      .contains("<h1>Starting up</h1>")
      .contains("inactive for a while")
      .contains("<meta http-equiv=\"refresh\" content=\"5\">")
      .containsPattern("About [0-9]+ seconds left\\.")
      .doesNotContain("14835840264")
    val secondsLeft = Regex("About ([0-9]+) seconds left").find(page.body())!!.groupValues[1].toInt()
    assertThat(secondsLeft).isBetween(1, 60)
  }

  @Test
  fun `the health check and requests of other clients aren't answered with the page`() {
    assertThat(get("/health", null).let { it.statusCode() to it.body() }).isEqualTo(200 to "OK")
    assertThat(get("/", "*/*").statusCode()).isEqualTo(200)
  }
}
