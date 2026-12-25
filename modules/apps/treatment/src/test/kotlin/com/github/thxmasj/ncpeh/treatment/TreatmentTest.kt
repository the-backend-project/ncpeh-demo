package com.github.thxmasj.ncpeh.treatment

import com.github.thxmasj.backend.core.Migration
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/// Runs the application against the test database the way it is deployed, migrate as admin, then serve as an ordinary
/// login, with an identity provider and a Norwegian contact point of the test's own, and signs in and looks up patients
/// as a doctor's browser would
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TreatmentTest {

  private val schema = UUID.randomUUID().toString()
  private val signingKey: RSAKey = RSAKeyGenerator(2048).keyID("idp").generate()
  private val ncpKey: ECKey = ECKeyGenerator(Curve.P_256).keyID("ncp-se").generate()
  private lateinit var url: String
  private lateinit var issuer: String
  private lateinit var idp: HttpServer
  private lateinit var ncpeh: HttpServer
  private lateinit var running: Treatment.Running

  /// The codes the identity provider issued, with the nonce and code challenge of their authorization request
  private val codes = ConcurrentHashMap<String, Pair<String, String>>()
  /// The requests the contact point received, by their identifier
  private val lookups = CopyOnWriteArrayList<Pair<String, Map<String, String?>>>()
  private val assertionsVerified = CopyOnWriteArrayList<String>()
  /// The subject of the ID tokens the identity provider issues
  @Volatile private var subject = "doctor-1"

  @BeforeAll
  fun setUp() {
    idp = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
      createContext("/") { exchange -> identityProvider(exchange) }
      start()
    }
    issuer = "http://localhost:${idp.address.port}"
    ncpeh = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
      createContext("/") { exchange -> contactPoint(exchange) }
      start()
    }
    Migration.migrate(environment("testadmin", "Please_hide_me_too!", 0), Config.DEFAULT_SCHEMA)
    // The port is chosen first, as the redirect URI registered at the identity provider has it
    val port = java.net.ServerSocket(0).use { it.localPort }
    url = "http://localhost:$port"
    running = Treatment.start(Config.fromEnvironment(environment("testlogin", "Please_hide_me!", port)))
  }

  @AfterAll
  fun tearDown() {
    if (::running.isInitialized) running.close()
    if (::ncpeh.isInitialized) ncpeh.stop(0)
    if (::idp.isInitialized) idp.stop(0)
  }

  private fun environment(user: String, password: String, port: Int) = mapOf(
    "PORT" to port.toString(),
    "DATABASE_HOST" to "localhost",
    "DATABASE_PORT" to "11433",
    "DATABASE_NAME" to "work",
    "DATABASE_USER" to user,
    "DATABASE_PASSWORD" to password,
    "DATABASE_TRUST_SERVER_CERTIFICATE" to "true",
    "DATABASE_SCHEMA" to schema,
    "DATABASE_ROLE" to "Test",
    "URL" to "http://localhost:$port",
    "ISSUER" to issuer,
    "CLIENT_ID" to "treatment",
    "CLIENT_SECRET" to "treatment-secret",
    "NCP_CLIENT_KEY" to ncpKey.toJSONString(),
    "NCPEH_URL" to "http://localhost:${ncpeh.address.port}/fhir",
    "PROFESSIONAL_ORGANISATION" to "Karolinska",
    "LOOKUP_TIMEOUT_MILLIS" to "5000",
  )

  @Test
  fun `a database which answers at the start shows no page of the start-up`() {
    assertThat(running.wakeup.isAwake).isTrue()
    val start = HttpClient.newHttpClient().send(
      HttpRequest.newBuilder(URI.create("$url/")).header("Accept", "text/html").GET().build(),
      HttpResponse.BodyHandlers.ofString(),
    )
    assertThat(start.statusCode()).isEqualTo(200)
    assertThat(start.body()).contains("Sign in").doesNotContain("Starting up")
  }

  @Test
  fun `a doctor signs in and sees the summary of a patient`() {
    val browser = Browser()
    browser.signIn()
    val home = browser.get("/")
    assertThat(home.statusCode()).isEqualTo(200)
    assertThat(home.body()).contains("Astrid Lindqvist").contains("action=\"/summary\"")

    val summary = browser.get("/summary?identifier=$KNOWN")
    assertThat(summary.statusCode()).isEqualTo(200)
    assertThat(summary.body())
      .contains("Kari Nordmann").contains("1975-03-14").contains("female")
      .contains("<h2>Allergies and intolerances</h2>").contains("<td>Penicillin</td>")
      .contains("No known problems")
      .doesNotContain("<script").doesNotContain("onclick").doesNotContain("alert(")
    assertThat(summary.headers().firstValue("Content-Security-Policy").orElse("")).contains("default-src 'none'")

    val (identifier, headers) = lookups.last()
    assertThat(identifier).isEqualTo("urn:oid:2.16.578.1.12.4.1.4.1|$KNOWN")
    assertThat(headers["authorization"]).startsWith("DPoP ncp-access-token")
    assertThat(headers["dpop"]).isNotBlank()
    assertThat(UUID.fromString(headers["x-request-id"])).isNotNull()
    assertThat(headers["x-professional-id"]).isEqualTo("doctor-1")
    assertThat(headers["x-professional-name"]).isEqualTo("Astrid Lindqvist")
    assertThat(headers["x-professional-role"]).isEqualTo("Physician")
    assertThat(headers["x-professional-organisation"]).isEqualTo("Karolinska")
    assertThat(headers["x-purpose-of-use"]).isEqualTo("TREAT")
    assertThat(assertionsVerified).contains("ncp-se")
  }

  @Test
  fun `a lookup in an emergency is for emergency treatment`() {
    val browser = Browser()
    browser.signIn()
    assertThat(browser.get("/summary?identifier=$KNOWN&emergency=on").statusCode()).isEqualTo(200)
    assertThat(lookups.last().second["x-purpose-of-use"]).isEqualTo("ETREAT")
  }

  @Test
  fun `a patient the contact point doesn't know is not found`() {
    val browser = Browser()
    browser.signIn()
    val response = browser.get("/summary?identifier=$UNKNOWN")
    assertThat(response.statusCode()).isEqualTo(404)
    assertThat(response.body()).contains("Patient not found").contains("No patient has the identifier")
  }

  @Test
  fun `an identifier which isn't 11 digits is refused without asking the contact point`() {
    val browser = Browser()
    browser.signIn()
    val before = lookups.size
    val response = browser.get("/summary?identifier=123")
    assertThat(response.statusCode()).isEqualTo(400)
    assertThat(response.body()).contains("11 digits")
    assertThat(lookups).hasSize(before)
  }

  @Test
  fun `a lookup without a session is redirected to the start page`() {
    val browser = Browser()
    val start = browser.get("/")
    assertThat(start.statusCode()).isEqualTo(200)
    assertThat(start.body()).contains("href=\"/signin\"")
    val response = browser.get("/summary?identifier=$KNOWN")
    assertThat(response.statusCode()).isEqualTo(303)
    assertThat(response.headers().firstValue("Location")).hasValue("/")
  }

  @Test
  fun `a doctor signed out can't look up with the old cookie`() {
    val browser = Browser()
    browser.signIn()
    val token = browser.cookies.getValue(Sessions.SESSION_COOKIE)
    val signedOut = browser.post("/signout")
    assertThat(signedOut.statusCode()).isEqualTo(303)
    assertThat(browser.cookies).doesNotContainKey(Sessions.SESSION_COOKIE)
    browser.cookies[Sessions.SESSION_COOKIE] = token
    val response = browser.get("/summary?identifier=$KNOWN")
    assertThat(response.statusCode()).isEqualTo(303)
    assertThat(response.headers().firstValue("Location")).hasValue("/")
  }

  @Test
  fun `a citizen, whose subject is a national identity number, is refused`() {
    val browser = Browser()
    subject = KNOWN
    val callback = try {
      val signIn = browser.get("/signin")
      val authorize = browser.get(signIn.headers().firstValue("Location").orElseThrow())
      browser.get(authorize.headers().firstValue("Location").orElseThrow())
    } finally {
      subject = "doctor-1"
    }
    assertThat(callback.statusCode()).isEqualTo(403)
    assertThat(callback.body()).contains("Only doctors can sign in here")
    assertThat(browser.cookies).doesNotContainKey(Sessions.SESSION_COOKIE)
  }

  @Test
  fun `the health check answers`() {
    val response = Browser().get("/health")
    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.body()).isEqualTo("OK")
  }

  /// A browser, which keeps its cookies, and whose redirects the test follows
  private inner class Browser {
    val cookies = LinkedHashMap<String, String>()
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    fun get(path: String): HttpResponse<String> = send(HttpRequest.newBuilder(URI.create(if (path.startsWith("http")) path else url + path)).GET())

    fun post(path: String): HttpResponse<String> = send(HttpRequest.newBuilder(URI.create(url + path)).POST(HttpRequest.BodyPublishers.noBody()))

    private fun send(builder: HttpRequest.Builder): HttpResponse<String> {
      if (cookies.isNotEmpty())
        builder.header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
      val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
      response.headers().allValues("Set-Cookie").forEach { cookie ->
        val (name, value) = cookie.substringBefore(';').split('=', limit = 2)
        if (cookie.contains("Max-Age=0")) cookies.remove(name) else cookies[name] = value
      }
      return response
    }

    /// Signs in as the doctor, through the identity provider, which signs the doctor in at once
    fun signIn() {
      val signIn = get("/signin")
      assertThat(signIn.statusCode()).isEqualTo(303)
      val authorize = get(signIn.headers().firstValue("Location").orElseThrow())
      assertThat(authorize.statusCode()).isEqualTo(302)
      val callback = get(authorize.headers().firstValue("Location").orElseThrow())
      assertThat(callback.statusCode()).describedAs(callback.body()).isEqualTo(303)
      assertThat(callback.headers().firstValue("Location")).hasValue("/")
      assertThat(cookies).containsKey(Sessions.SESSION_COOKIE)
      assertThat(cookies.keys).noneMatch { it.startsWith(Sessions.SIGN_IN_COOKIE_PREFIX) }
    }
  }

  private fun identityProvider(exchange: HttpExchange) {
    val path = exchange.requestURI.path
    when {
      path == "/.well-known/openid-configuration" -> json(exchange, 200, """
        {"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token","jwks_uri":"$issuer/jwks"}
      """)
      path == "/jwks" -> json(exchange, 200, JWKSet(signingKey.toPublicJWK()).toString())
      path == "/authorize" -> {
        val query = form(exchange.requestURI.rawQuery)
        val code = UUID.randomUUID().toString()
        codes[code] = query.getValue("nonce") to query.getValue("code_challenge")
        val location = query.getValue("redirect_uri") + "?code=$code&state=" + URLEncoder.encode(query.getValue("state"), UTF_8)
        exchange.responseHeaders.add("Location", location)
        exchange.sendResponseHeaders(302, -1)
        exchange.close()
      }
      path == "/token" -> {
        val form = form(exchange.requestBody.readAllBytes().toString(UTF_8))
        when (form["grant_type"]) {
          "authorization_code" -> {
            val (nonce, challenge) = codes.remove(form["code"]) ?: return json(exchange, 400, """{"error":"invalid_grant"}""")
            val verifier = form.getValue("code_verifier")
            val hash = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(UTF_8)))
            if (hash != challenge)
              return json(exchange, 400, """{"error":"invalid_grant"}""")
            val idToken = SignedJWT(
              JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.keyID).build(),
              JWTClaimsSet.Builder()
                .issuer(issuer).audience("treatment").subject(subject).claim("name", "Astrid Lindqvist").claim("nonce", nonce)
                .issueTime(Date.from(Instant.now())).expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build(),
            ).apply { sign(RSASSASigner(signingKey)) }.serialize()
            json(exchange, 200, """{"access_token":"user-token","token_type":"Bearer","expires_in":300,"id_token":"$idToken"}""")
          }
          "client_credentials" -> {
            // The assertion must be signed with the key of the contact point of Sweden, and the token bound by DPoP
            val assertion = SignedJWT.parse(form.getValue("client_assertion"))
            if (!assertion.verify(ECDSAVerifier(ncpKey.toPublicJWK())) || exchange.requestHeaders.getFirst("DPoP") == null)
              return json(exchange, 401, """{"error":"invalid_client"}""")
            assertionsVerified.add(assertion.jwtClaimsSet.issuer)
            json(exchange, 200, """{"access_token":"ncp-access-token","token_type":"DPoP","expires_in":300}""")
          }
          else -> json(exchange, 400, """{"error":"unsupported_grant_type"}""")
        }
      }
      else -> json(exchange, 404, "{}")
    }
  }

  private fun contactPoint(exchange: HttpExchange) {
    if (exchange.requestURI.path != "/fhir/Patient/\$summary")
      return json(exchange, 404, "{}")
    val identifier = form(exchange.requestURI.rawQuery)["identifier"] ?: ""
    val headers = listOf("Authorization", "DPoP", "X-Request-Id", "X-Professional-Id", "X-Professional-Name", "X-Professional-Role", "X-Professional-Organisation", "X-Purpose-Of-Use")
      .associate { it.lowercase() to exchange.requestHeaders.getFirst(it) }
    lookups.add(identifier to headers)
    when (identifier.substringAfter('|')) {
      KNOWN -> json(exchange, 200, bundle)
      else -> json(exchange, 404, """
        {"resourceType":"OperationOutcome","issue":[{"severity":"error","code":"not-found","diagnostics":"No patient has the identifier"}]}
      """)
    }
  }

  private fun json(exchange: HttpExchange, status: Int, body: String) {
    val bytes = body.trim().toByteArray(UTF_8)
    exchange.responseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }

  private fun form(raw: String?): Map<String, String> =
    raw.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
      val (name, value) = it.split('=', limit = 2) + ""
      URLDecoder.decode(name, UTF_8) to URLDecoder.decode(value, UTF_8)
    }

  companion object {
    const val KNOWN = "13037512345"
    const val UNKNOWN = "01019912345"

    /// A summary, whose narrative has a script and an event handler, which must not reach the doctor's browser
    private val bundle = """
      {"resourceType":"Bundle","type":"document","entry":[
        {"resource":{"resourceType":"Composition","title":"Patient Summary","section":[
          {"title":"Allergies and intolerances","text":{"status":"generated","div":"<div xmlns=\"http://www.w3.org/1999/xhtml\"><table><tbody><tr><td onclick=\"alert(1)\">Penicillin</td></tr></tbody></table><script>alert(2)</script><img src=\"https://evil.example/x.png\"/></div>"}},
          {"title":"Problem list","emptyReason":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/list-empty-reason","code":"nilknown","display":"No known problems"}]}}
        ]}},
        {"resource":{"resourceType":"Patient","name":[{"family":"Nordmann","given":["Kari"]}],"birthDate":"1975-03-14","gender":"female"}}
      ]}
    """
  }
}
