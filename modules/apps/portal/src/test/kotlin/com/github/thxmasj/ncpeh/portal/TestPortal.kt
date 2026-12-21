package com.github.thxmasj.ncpeh.portal

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.Migration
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
import tools.jackson.databind.JsonNode

/// The portal on the test database, in a schema of its own, with an identity provider of the test's own signing the
/// access tokens of the lookups and the deliveries, for the tests of the portal consuming the disclosures itself, of
/// the Functions host delivering them, and of the contact point delivering them over HTTP
internal class TestPortal(environment: Map<String, String>) : AutoCloseable {

  val schema = UUID.randomUUID().toString()
  val topic = "ncpeh.disclosures.$schema"
  private val issuer = "https://idp.example.com"
  private val signingKey: RSAKey = RSAKeyGenerator(2048).keyID("test").generate()
  private val keys: HttpServer = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
    createContext("/jwks") { exchange ->
      val body = JWKSet(signingKey.toPublicJWK()).toString().toByteArray(UTF_8)
      exchange.sendResponseHeaders(200, body.size.toLong())
      exchange.responseBody.use { it.write(body) }
    }
    start()
  }
  val running: Portal.Running

  init {
    try {
      Migration.migrate(env("testadmin", "Please_hide_me_too!", environment), Portal.Config.DEFAULT_SCHEMA)
      running = Portal.start(Portal.Config.fromEnvironment(env("testlogin", "Please_hide_me!", environment)))
    } catch (e: Exception) {
      keys.stop(0)
      throw e
    }
  }

  override fun close() {
    running.close()
    keys.stop(0)
  }

  private fun env(user: String, password: String, environment: Map<String, String>) = mapOf(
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
    "KAFKA_TOPIC" to topic,
  ) + environment

  /// A disclosure as the contact point publishes it
  fun disclosure(
    patient: String,
    professional: String,
    country: String,
    disclosedAt: Instant = Instant.now(),
    purpose: String = "TREAT",
    organisation: String? = null,
    partial: Boolean = false,
  ): String = DataType.objectMapper.writeValueAsString(mapOf(
    "request" to UUID.randomUUID().toString(),
    "patient" to patient,
    "disclosedAt" to disclosedAt.toString(),
    "country" to country,
    "client" to "ncp-${country.lowercase()}",
    "professional" to mapOf("id" to "hcp-1", "name" to professional, "role" to "Physician", "organisation" to organisation),
    "purpose" to purpose,
    "sections" to listOf("Allergies and Intolerances", "Problem List"),
    "partial" to partial,
  ))

  /// The log of the patient, once it has the number of disclosures, which the portal may take a moment to log
  fun await(patient: String, disclosures: Int): JsonNode {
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

  /// The names of the professionals of the disclosures in the log
  fun professionals(log: JsonNode): List<String> =
    log.path("disclosures").toList().map { it.path("professional").path("name").asString() }

  fun lookup(patient: String, token: String? = token(Portal.SCOPE)): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI.create("http://localhost:${running.server.port()}/patients/$patient/disclosures"))
    if (token != null)
      request.header("Authorization", "Bearer $token")
    return HttpClient.newHttpClient().use { it.send(request.build(), HttpResponse.BodyHandlers.ofString()) }
  }

  /// A page of the portal, without following redirects, as a browser requests it, without a token
  fun page(pathAndQuery: String): HttpResponse<String> =
    HttpClient.newHttpClient().use {
      it.send(HttpRequest.newBuilder(URI.create("http://localhost:${running.server.port()}$pathAndQuery")).build(), HttpResponse.BodyHandlers.ofString())
    }

  /// The disclosure delivered by `PUT`, as the contact point delivers it over HTTP, by the id of its request
  fun deliver(disclosure: String, token: String? = token(Portal.DISCLOSURES_SCOPE)): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI.create("http://localhost:${running.server.port()}/disclosures/${json(disclosure).path("request").asString()}"))
      .header("Content-Type", "application/json")
      .PUT(HttpRequest.BodyPublishers.ofString(disclosure))
    if (token != null)
      request.header("Authorization", "Bearer $token")
    return HttpClient.newHttpClient().use { it.send(request.build(), HttpResponse.BodyHandlers.ofString()) }
  }

  fun token(scope: String): String {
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

  fun json(s: String): JsonNode = DataType.objectMapper.readTree(s)
}
