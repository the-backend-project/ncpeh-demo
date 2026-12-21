package com.github.thxmasj.ncpeh.api

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.Migration
import com.github.thxmasj.ncpeh.sources.Patients
import com.github.thxmasj.ncpeh.sources.Sources
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.util.Base64URL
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
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/// Runs the API as on Azure, without Kafka, against the test database: it delivers the disclosures to a portal of the
/// test's own over HTTP, with an access token it gets from the test's identity provider as the client `ncpeh-api`,
/// authenticated by a client assertion signed with its key. The portal fails the first delivery, which the API sends
/// again.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NcpehPortalTest {

  private val schema = UUID.randomUUID().toString()
  private val signingKey: RSAKey = RSAKeyGenerator(2048).keyID("test").generate()
  /// The key of ncp-se, which its access tokens are bound to
  private val ncpKey: ECKey = ECKeyGenerator(Curve.P_256).generate()
  /// The key of the API's own client, which it signs its client assertions with
  private val apiKey: ECKey = ECKeyGenerator(Curve.P_256).keyID("api").generate()
  private val portalToken = "portal-token"
  private lateinit var url: String
  private lateinit var issuer: String
  private lateinit var sources: HttpServer
  private lateinit var idp: HttpServer
  private lateinit var portal: HttpServer
  private lateinit var running: Ncpeh.Running

  /// The client assertions the identity provider was given, and the deliveries the portal got
  private val assertions = CopyOnWriteArrayList<Map<String, String>>()
  private val deliveries = CopyOnWriteArrayList<Delivery>()
  private val attempts = AtomicInteger()

  private data class Delivery(val method: String, val path: String, val authorization: String?, val body: String, val status: Int)

  @BeforeAll
  fun setUp() {
    sources = Sources.start(0, Sources.Config())
    idp = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
      createContext("/.well-known/jwks.json") { exchange -> respond(exchange, 200, JWKSet(signingKey.toPublicJWK()).toString()) }
      createContext("/token") { exchange ->
        val form = exchange.requestBody.readAllBytes().toString(UTF_8).split('&')
          .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), UTF_8) }
        assertions += form
        respond(exchange, 200, """{"access_token":"$portalToken","token_type":"Bearer","expires_in":300,"scope":"disclosures"}""")
      }
      start()
    }
    issuer = "http://localhost:${idp.address.port}"
    portal = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
      createContext("/") { exchange ->
        // The first attempt fails, as a portal starting up might
        val status = if (attempts.incrementAndGet() == 1) 503 else 201
        deliveries += Delivery(
          exchange.requestMethod,
          exchange.requestURI.path,
          exchange.requestHeaders.getFirst("Authorization"),
          exchange.requestBody.readAllBytes().toString(UTF_8),
          status,
        )
        respond(exchange, status, "")
      }
      start()
    }
    Migration.migrate(environment("testadmin", "Please_hide_me_too!", 0), Config.DEFAULT_SCHEMA)
    val port = java.net.ServerSocket(0).use { it.localPort }
    url = "http://localhost:$port"
    running = Ncpeh.start(Config.fromEnvironment(environment("testlogin", "Please_hide_me!", port)))
    // The summaries are answered within the server's response timeout however busy the machine is, as the profiles
    // are parsed by then
    running.warmUp.get(5, TimeUnit.MINUTES)
  }

  @AfterAll
  fun tearDown() {
    if (::running.isInitialized) running.close()
    if (::portal.isInitialized) portal.stop(0)
    if (::idp.isInitialized) idp.stop(0)
    if (::sources.isInitialized) sources.stop(0)
  }

  private fun environment(user: String, password: String, port: Int): Map<String, String> {
    val sourcesUrl = "http://localhost:${sources.address.port}"
    return mapOf(
      "PORT" to port.toString(),
      "DATABASE_HOST" to "localhost",
      "DATABASE_PORT" to "11433",
      "DATABASE_NAME" to "work",
      "DATABASE_USER" to user,
      "DATABASE_PASSWORD" to password,
      "DATABASE_TRUST_SERVER_CERTIFICATE" to "true",
      "DATABASE_SCHEMA" to schema,
      "DATABASE_ROLE" to "Test",
      "API_URL" to "http://localhost:$port",
      "TOKEN_ISSUER" to issuer,
      "REGISTER_URL" to "$sourcesUrl/register",
      "RECORD_URL" to "$sourcesUrl/record",
      "MEDICATIONS_URL" to "$sourcesUrl/medications",
      "PORTAL_URL" to "http://localhost:${portal.address.port}",
      "CLIENT_ID" to "ncpeh-api",
      "CLIENT_KEY" to apiKey.toJSONString(),
    )
  }

  @Test
  fun `a disclosure is delivered to the portal with a token of the API's client, until the portal takes it`() {
    val response = summary(Patients.Complete)
    assertThat(response.statusCode()).isEqualTo(200)
    val request = DataType.objectMapper.readTree(response.body()).path("id").asString()

    val deadline = System.currentTimeMillis() + 30_000
    while (deliveries.none { it.status == 201 } && System.currentTimeMillis() < deadline)
      Thread.sleep(200)
    assertThat(deliveries.map { it.status }).containsExactly(503, 201)
    assertThat(deliveries).allSatisfy {
      assertThat(it.method).isEqualTo("PUT")
      assertThat(it.path).isEqualTo("/disclosures/$request")
      assertThat(it.authorization).isEqualTo("Bearer $portalToken")
    }
    val notice = DataType.objectMapper.readTree(deliveries.last().body)
    assertThat(notice.path("request").asString()).isEqualTo(request)
    assertThat(notice.path("patient").asString()).isEqualTo(Patients.Complete)
    assertThat(notice.path("professional").path("name").asString()).isEqualTo("Astrid Lindqvist")

    // The token was got with a client assertion of the API's client, signed with its key, for the identity provider
    val form = assertions.first()
    assertThat(form["grant_type"]).isEqualTo("client_credentials")
    assertThat(form["scope"]).isEqualTo("disclosures")
    assertThat(form["client_assertion_type"]).isEqualTo("urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
    val assertion = SignedJWT.parse(form["client_assertion"])
    assertThat(assertion.verify(ECDSAVerifier(apiKey.toPublicJWK()))).isTrue()
    assertThat(assertion.jwtClaimsSet.issuer).isEqualTo("ncpeh-api")
    assertThat(assertion.jwtClaimsSet.subject).isEqualTo("ncpeh-api")
    assertThat(assertion.jwtClaimsSet.audience).containsExactly(issuer)
  }

  private fun summary(patient: String): HttpResponse<String> {
    val path = "/Patient/\$summary"
    val identifier = URLEncoder.encode("urn:oid:2.16.578.1.12.4.1.4.1|$patient", UTF_8)
    val token = token()
    val request = HttpRequest.newBuilder(URI.create("$url$path?identifier=$identifier"))
      .header("X-Request-Id", UUID.randomUUID().toString())
      .header("X-Purpose-Of-Use", "TREAT")
      .header("Authorization", "DPoP $token")
      .header("DPoP", proof("GET", "$url$path", token))
      .header("X-Professional-Id", "se-hcp-1001").header("X-Professional-Name", "Astrid Lindqvist")
      .header("X-Professional-Role", "Physician").header("X-Professional-Organisation", "Karolinska Universitetssjukhuset")
      .build()
    return HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
  }

  /// An access token of the contact point of Sweden, bound to its key
  private fun token(): String {
    val claims = JWTClaimsSet.Builder()
      .issuer(issuer)
      .subject("ncp-se")
      .claim("client_id", "ncp-se")
      .claim("scope", Api.SCOPE)
      .claim("country", "SE")
      .claim("cnf", mapOf("jkt" to ncpKey.computeThumbprint().toString()))
      .expirationTime(Date.from(Instant.now().plusSeconds(300)))
      .issueTime(Date())
      .jwtID(UUID.randomUUID().toString())
      .build()
    val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType("at+jwt")).keyID(signingKey.keyID).build(), claims)
    jwt.sign(RSASSASigner(signingKey))
    return jwt.serialize()
  }

  private fun proof(method: String, uri: String, token: String): String {
    val jwt = SignedJWT(
      JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("dpop+jwt")).jwk(ncpKey.toPublicJWK()).build(),
      JWTClaimsSet.Builder()
        .jwtID(UUID.randomUUID().toString())
        .claim("htm", method)
        .claim("htu", uri)
        .issueTime(Date())
        .claim("ath", Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(UTF_8))).toString())
        .build(),
    )
    jwt.sign(ECDSASigner(ncpKey))
    return jwt.serialize()
  }

  private fun respond(exchange: HttpExchange, status: Int, body: String) {
    val bytes = body.toByteArray(UTF_8)
    exchange.responseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty())
      exchange.responseBody.use { it.write(bytes) }
    exchange.close()
  }
}
