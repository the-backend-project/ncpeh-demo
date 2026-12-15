package com.github.thxmasj.ncpeh.portal

import com.github.thxmasj.backend.core.DataType
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.Date
import java.util.UUID
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode

/// Runs the portal against the test database and the test broker, with the disclosures published as the contact point
/// publishes them, and an identity provider of the test's own signing the access tokens of the lookups
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalTest {

  private val schema = UUID.randomUUID().toString()
  private val topic = "ncpeh.disclosures.$schema"
  private val issuer = "https://idp.example.com"
  private val signingKey: RSAKey = RSAKeyGenerator(2048).keyID("test").generate()
  private lateinit var keys: HttpServer
  private lateinit var running: Portal.Running
  private lateinit var producer: KafkaProducer<String, String>

  @BeforeAll
  fun setUp() {
    keys = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
      createContext("/jwks") { exchange ->
        val body = JWKSet(signingKey.toPublicJWK()).toString().toByteArray(UTF_8)
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
      }
      start()
    }
    Portal.migrate(config("testadmin", "Please_hide_me_too!"))
    running = Portal.start(config("testlogin", "Please_hide_me!"))
    producer = KafkaProducer(mapOf(
      "bootstrap.servers" to "localhost:19092",
      "key.serializer" to StringSerializer::class.java,
      "value.serializer" to StringSerializer::class.java,
    ))
  }

  @AfterAll
  fun tearDown() {
    if (::producer.isInitialized) producer.close()
    if (::running.isInitialized) running.close()
    if (::keys.isInitialized) keys.stop(0)
  }

  private fun config(user: String, password: String) = Portal.Config.fromEnvironment(mapOf(
    "PORT" to "0",
    "DATABASE_HOST" to "localhost",
    "DATABASE_PORT" to "11433",
    "DATABASE_NAME" to "work",
    "DATABASE_USER" to user,
    "DATABASE_PASSWORD" to password,
    "DATABASE_TRUST_SERVER_CERTIFICATE" to "true",
    "DATABASE_SCHEMA" to schema,
    "DATABASE_ROLE" to "Test",
    "TOKEN_ISSUER" to issuer,
    "TOKEN_KEYS_URL" to "http://localhost:${keys.address.port}/jwks",
    "KAFKA_BOOTSTRAP_SERVERS" to "localhost:19092",
    "KAFKA_GROUP_ID" to schema,
    "KAFKA_TOPIC" to topic,
  ))

  @Test
  fun `the disclosures of a patient are logged in order, once each`() {
    val patient = "14835840264"
    val first = disclosure(patient, "Astrid Lindqvist", "SE")
    val second = disclosure(patient, "Jens Hansen", "DK")
    val firstId = UUID.randomUUID().toString()
    publish(first, firstId)
    publish(second, UUID.randomUUID().toString())
    // Sent again by the outbox, with the message id it keeps
    publish(first, firstId)

    val log = await(patient, 2)
    val names: List<String> = log.path("disclosures").toList().map { it.path("professional").path("name").asString() }
    assertThat(names).containsExactly("Astrid Lindqvist", "Jens Hansen")
    assertThat(log.path("disclosures").path(1).path("country").asString()).isEqualTo("DK")
    Thread.sleep(1000)
    assertThat(lookup(patient).let { json(it.body()) }.path("disclosures").size()).isEqualTo(2)
  }

  @Test
  fun `a patient without disclosures has no log`() {
    // The inbox answers a request for an entity that doesn't exist with 400
    assertThat(lookup("02918511353").statusCode()).isEqualTo(400)
  }

  @Test
  fun `a lookup without a token with the scope is unauthorized`() {
    assertThat(lookup("02918511353", token = null).statusCode()).isEqualTo(401)
    assertThat(lookup("02918511353", token = token("other")).statusCode()).isEqualTo(403)
  }

  private fun disclosure(patient: String, professional: String, country: String) = DataType.objectMapper.writeValueAsString(mapOf(
    "request" to UUID.randomUUID().toString(),
    "patient" to patient,
    "disclosedAt" to Instant.now().toString(),
    "country" to country,
    "client" to "ncp-${country.lowercase()}",
    "professional" to mapOf("id" to "hcp-1", "name" to professional, "role" to "Physician", "organisation" to null),
    "purpose" to "TREAT",
    "sections" to listOf("Allergies and Intolerances", "Problem List"),
    "partial" to false,
  ))

  private fun publish(value: String, messageId: String) {
    val record = ProducerRecord<String, String>(topic, json(value).path("patient").asString(), value)
    record.headers().add("message-id", messageId.toByteArray(UTF_8))
    producer.send(record).get()
  }

  /// The log of the patient, once it has the number of disclosures, which the consumer takes a moment to log
  private fun await(patient: String, disclosures: Int): JsonNode {
    val deadline = System.currentTimeMillis() + 30_000
    var log: JsonNode
    do {
      log = json(lookup(patient).body())
      if (log.path("disclosures").size() >= disclosures)
        return log
      Thread.sleep(200)
    } while (System.currentTimeMillis() < deadline)
    throw AssertionError("The log has ${log.path("disclosures").size()} disclosures, not $disclosures")
  }

  private fun lookup(patient: String, token: String? = token(Portal.SCOPE)): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI.create("http://localhost:${running.server.port()}/patients/$patient/disclosures"))
    if (token != null)
      request.header("Authorization", "Bearer $token")
    return HttpClient.newHttpClient().use { it.send(request.build(), HttpResponse.BodyHandlers.ofString()) }
  }

  private fun token(scope: String): String {
    val jwt = SignedJWT(
      JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType("at+jwt")).keyID(signingKey.keyID).build(),
      JWTClaimsSet.Builder()
        .issuer(issuer)
        .subject("citizen-portal")
        .claim("client_id", "citizen-portal")
        .claim("scope", scope)
        .expirationTime(Date.from(Instant.now().plusSeconds(300)))
        .build(),
    )
    jwt.sign(RSASSASigner(signingKey))
    return jwt.serialize()
  }

  private fun json(s: String): JsonNode = DataType.objectMapper.readTree(s)
}
