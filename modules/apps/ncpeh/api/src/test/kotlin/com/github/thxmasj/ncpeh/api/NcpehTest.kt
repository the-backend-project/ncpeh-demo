package com.github.thxmasj.ncpeh.api

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.Migration
import com.github.thxmasj.ncpeh.sources.Patients
import com.github.thxmasj.ncpeh.sources.Sources
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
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
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode

/// Runs the API against the test database and the test broker, the way it is deployed: migrate as admin, then serve as
/// an ordinary login, with the stubs of the national services, and an identity provider of the test's own, whose keys
/// sign the access tokens the test binds to its key by DPoP
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NcpehTest {

  private val schema = UUID.randomUUID().toString()
  private val topic = "ncpeh.disclosures.$schema"
  private val issuer = "https://idp.example.com"
  private val signingKey: RSAKey = RSAKeyGenerator(2048).keyID("test").generate()
  private val clientKey: ECKey = ECKeyGenerator(Curve.P_256).generate()
  private lateinit var url: String
  private lateinit var sources: HttpServer
  private lateinit var keys: HttpServer
  private lateinit var running: Ncpeh.Running
  private lateinit var consumer: KafkaConsumer<String, String>

  @BeforeAll
  fun setUp() {
    sources = Sources.start(0, Sources.Config(recordDelay = Duration.ofSeconds(5)))
    keys = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
      createContext("/jwks") { exchange ->
        val body = JWKSet(signingKey.toPublicJWK()).toString().toByteArray(UTF_8)
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
      }
      start()
    }
    Migration.migrate(environment("testadmin", "Please_hide_me_too!", 0), Config.DEFAULT_SCHEMA)
    // The port is chosen first, as the API must know the URL its DPoP proofs are made for
    val port = java.net.ServerSocket(0).use { it.localPort }
    url = "http://localhost:$port"
    running = Ncpeh.start(Config.fromEnvironment(environment("testlogin", "Please_hide_me!", port)))
    // The summaries are answered within the server's response timeout however busy the machine is, as the profiles
    // are parsed by then
    running.warmUp.get(5, TimeUnit.MINUTES)
    consumer = KafkaConsumer<String, String>(mapOf(
      "bootstrap.servers" to "localhost:19092",
      "group.id" to schema,
      "auto.offset.reset" to "earliest",
      "key.deserializer" to StringDeserializer::class.java,
      "value.deserializer" to StringDeserializer::class.java,
    )).apply { subscribe(listOf(topic)) }
  }

  @AfterAll
  fun tearDown() {
    if (::consumer.isInitialized) consumer.close()
    if (::running.isInitialized) running.close()
    if (::keys.isInitialized) keys.stop(0)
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
      "TOKEN_KEYS_URL" to "http://localhost:${keys.address.port}/jwks",
      "REGISTER_URL" to "$sourcesUrl/register",
      "RECORD_URL" to "$sourcesUrl/record",
      "MEDICATIONS_URL" to "$sourcesUrl/medications",
      "SOURCE_TIMEOUT_MILLIS" to "2000",
      "KAFKA_BOOTSTRAP_SERVERS" to "localhost:19092",
      "KAFKA_TOPIC" to topic,
    )
  }

  @Test
  fun `a summary has the sections of the national services, transcoded`() {
    val response = summary(Patients.Complete)
    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(response.headers().firstValue("Content-Type")).hasValue("application/fhir+json;charset=UTF-8")
    val bundle = json(response.body())
    assertThat(bundle.path("type").asString()).isEqualTo("document")
    val composition = bundle.path("entry").path(0).path("resource")
    assertThat(composition.path("resourceType").asString()).isEqualTo("Composition")
    assertThat(sections(composition)).containsEntry("48765-2", 1).containsEntry("11450-4", 3).containsEntry("10160-0", 2)
      .containsEntry("104605-1", 1).containsEntry("47519-4", 0).containsEntry("46264-8", 0)
    // T90 is recorded in ICPC-2, and transcoded to ICD-10, while L84 isn't in the table
    assertThat(response.body()).contains("\"code\":\"T90\"").contains("\"code\":\"E11\"").contains("not transcoded")
    // The patient has their name, but not their address of the population register
    assertThat(response.body()).contains("Haugen").doesNotContain("Storgata")

    val notice = notice(bundle.path("id").asString())
    assertThat(notice.path("patient").asString()).isEqualTo(Patients.Complete)
    assertThat(notice.path("country").asString()).isEqualTo("SE")
    assertThat(notice.path("client").asString()).isEqualTo("ncp-se")
    assertThat(notice.path("professional").path("name").asString()).isEqualTo("Astrid Lindqvist")
    assertThat(notice.path("purpose").asString()).isEqualTo("TREAT")
    assertThat(notice.path("partial").asBoolean()).isFalse()
  }

  @Test
  fun `a request sent again gets the summary of the first, without another disclosure`() {
    val requestId = UUID.randomUUID().toString()
    val first = summary(Patients.NoKnownAllergies, requestId = requestId)
    val second = summary(Patients.NoKnownAllergies, requestId = requestId)
    assertThat(first.statusCode()).isEqualTo(200)
    assertThat(second.statusCode()).isEqualTo(200)
    assertThat(second.body()).isEqualTo(first.body())
  }

  @Test
  fun `a national service failing leaves its sections unavailable`() {
    val response = summary(Patients.MedicationsFail)
    assertThat(response.statusCode()).isEqualTo(200)
    val bundle = json(response.body())
    val medications = section(bundle.path("entry").path(0).path("resource"), "10160-0")
    assertThat(medications.path("emptyReason").path("coding").path(0).path("code").asString()).isEqualTo("unavailable")
    assertThat(notice(bundle.path("id").asString()).path("partial").asBoolean()).isTrue()
  }

  @Test
  fun `a national service answering too late leaves its sections unavailable`() {
    val response = summary(Patients.RecordSlow)
    assertThat(response.statusCode()).isEqualTo(200)
    val composition = json(response.body()).path("entry").path(0).path("resource")
    assertThat(section(composition, "48765-2").path("emptyReason").path("coding").path(0).path("code").asString()).isEqualTo("unavailable")
    assertThat(sections(composition)).containsEntry("10160-0", 1)
  }

  @Test
  fun `a summary which isn't valid is not disclosed`() {
    val response = summary(Patients.Invalid)
    assertThat(response.statusCode()).isEqualTo(500)
    assertThat(json(response.body()).path("resourceType").asString()).isEqualTo("OperationOutcome")
  }

  @Test
  fun `an unknown patient is not found`() {
    val response = summary("01017012345")
    assertThat(response.statusCode()).isEqualTo(404)
    assertThat(json(response.body()).path("issue").path(0).path("code").asString()).isEqualTo("not-found")
  }

  @Test
  fun `a patient who opted out is refused`() {
    assertThat(summary(Patients.OptedOut).statusCode()).isEqualTo(403)
  }

  @Test
  fun `a country outside MyHealth@EU, or a purpose other than treatment, is refused`() {
    assertThat(summary(Patients.Complete, country = "US").statusCode()).isEqualTo(403)
    assertThat(summary(Patients.Complete, purpose = "HMARKT").statusCode()).isEqualTo(403)
  }

  @Test
  fun `a request without a DPoP-bound token with a country is unauthorized`() {
    assertThat(summary(Patients.Complete, proof = false).statusCode()).isEqualTo(401)
    assertThat(summary(Patients.Complete, country = null).statusCode()).isEqualTo(401)
    assertThat(summary(Patients.Complete, scope = "other").statusCode()).isEqualTo(403)
  }

  @Test
  fun `a request without an identifier or a professional is invalid`() {
    assertThat(summary("123").statusCode()).isEqualTo(400)
    assertThat(summary(Patients.Complete, professional = false).statusCode()).isEqualTo(400)
  }

  @Test
  fun `the capability statement is served without a token`() {
    val response = send(HttpRequest.newBuilder(URI.create("$url/metadata")).build())
    assertThat(response.statusCode()).isEqualTo(200)
    assertThat(json(response.body()).path("resourceType").asString()).isEqualTo("CapabilityStatement")
  }

  private fun summary(
    patient: String,
    requestId: String = UUID.randomUUID().toString(),
    country: String? = "SE",
    purpose: String = "TREAT",
    scope: String = Api.SCOPE,
    proof: Boolean = true,
    professional: Boolean = true,
  ): HttpResponse<String> {
    val path = "/Patient/\$summary"
    val identifier = URLEncoder.encode("urn:oid:2.16.578.1.12.4.1.4.1|$patient", UTF_8)
    val token = token(country, scope)
    val request = HttpRequest.newBuilder(URI.create("$url$path?identifier=$identifier"))
      .header("X-Request-Id", requestId)
      .header("X-Purpose-Of-Use", purpose)
      .header("Authorization", "DPoP $token")
    if (proof)
      request.header("DPoP", proof("GET", "$url$path", token))
    if (professional)
      request.header("X-Professional-Id", "se-hcp-1001").header("X-Professional-Name", "Astrid Lindqvist")
        .header("X-Professional-Role", "Physician").header("X-Professional-Organisation", "Karolinska Universitetssjukhuset")
    return send(request.build())
  }

  /// An access token of the contact point of Sweden, bound to its key
  private fun token(country: String?, scope: String): String {
    val claims = JWTClaimsSet.Builder()
      .issuer(issuer)
      .subject("ncp-se")
      .claim("client_id", "ncp-se")
      .claim("scope", scope)
      .claim("cnf", mapOf("jkt" to clientKey.computeThumbprint().toString()))
      .expirationTime(Date.from(Instant.now().plusSeconds(300)))
      .issueTime(Date())
      .jwtID(UUID.randomUUID().toString())
    if (country != null)
      claims.claim("country", country)
    val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType("at+jwt")).keyID(signingKey.keyID).build(), claims.build())
    jwt.sign(RSASSASigner(signingKey))
    return jwt.serialize()
  }

  private fun proof(method: String, uri: String, token: String): String {
    val jwt = SignedJWT(
      JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("dpop+jwt")).jwk(clientKey.toPublicJWK()).build(),
      JWTClaimsSet.Builder()
        .jwtID(UUID.randomUUID().toString())
        .claim("htm", method)
        .claim("htu", uri)
        .issueTime(Date())
        .claim("ath", Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(UTF_8))).toString())
        .build(),
    )
    jwt.sign(ECDSASigner(clientKey))
    return jwt.serialize()
  }

  /// The notice of the disclosure of the summary published, which the broker may take a moment to deliver
  private fun notice(document: String): JsonNode {
    val deadline = System.currentTimeMillis() + 30_000
    while (System.currentTimeMillis() < deadline) {
      synchronized(notices) {
        notices[document]?.let { return it }
        consumer.poll(Duration.ofMillis(200)).forEach { record ->
          val notice = json(record.value())
          notices[notice.path("request").asString()] = notice
        }
      }
    }
    throw AssertionError("No disclosure of $document was published")
  }

  private val notices = mutableMapOf<String, JsonNode>()

  private fun sections(composition: JsonNode): Map<String, Int> =
    composition.path("section").associate { it.path("code").path("coding").path(0).path("code").asString() to it.path("entry").size() }

  private fun section(composition: JsonNode, code: String): JsonNode =
    composition.path("section").first { it.path("code").path("coding").path(0).path("code").asString() == code }

  private fun json(s: String): JsonNode = DataType.objectMapper.readTree(s)

  private fun send(request: HttpRequest): HttpResponse<String> =
    HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
}
