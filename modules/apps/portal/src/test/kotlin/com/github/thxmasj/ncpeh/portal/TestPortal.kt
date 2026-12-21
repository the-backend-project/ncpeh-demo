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
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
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
import tools.jackson.databind.JsonNode

/// The portal on the test database, in a schema of its own, with an identity provider of the test's own, which signs
/// the access tokens of the lookups and the deliveries, and signs the patients in at once, for the tests of the portal
/// consuming the disclosures itself, of the Functions host delivering them, and of the contact point delivering them
/// over HTTP
internal class TestPortal(environment: Map<String, String>) : AutoCloseable {

  val schema = UUID.randomUUID().toString()
  val topic = "ncpeh.disclosures.$schema"
  private val signingKey: RSAKey = RSAKeyGenerator(2048).keyID("test").generate()
  /// The codes the identity provider issued, with the nonce and code challenge of their authorization request, and the
  /// user signed in
  private val codes = ConcurrentHashMap<String, Triple<String, String, Pair<String, String>>>()
  /// Who the identity provider signs in next, by their subject and name
  @Volatile var user: Pair<String, String> = "14835840264" to "Ingrid Haugen"
  private val idp: HttpServer = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
    createContext("/") { exchange -> identityProvider(exchange) }
    start()
  }
  private val issuer = "http://localhost:${idp.address.port}"
  /// The port is chosen first, as the redirect URI has it
  private val port = ServerSocket(0).use { it.localPort }
  val url = "http://localhost:$port"
  val running: Portal.Running

  init {
    try {
      Migration.migrate(env("testadmin", "Please_hide_me_too!", environment), Portal.Config.DEFAULT_SCHEMA)
      running = Portal.start(Portal.Config.fromEnvironment(env("testlogin", "Please_hide_me!", environment)))
    } catch (e: Exception) {
      idp.stop(0)
      throw e
    }
  }

  override fun close() {
    running.close()
    idp.stop(0)
  }

  private fun env(user: String, password: String, environment: Map<String, String>) = mapOf(
    "PORT" to port.toString(),
    "URL" to url,
    "CLIENT_SECRET" to "portal-secret",
    "DATABASE_HOST" to "localhost",
    "DATABASE_PORT" to "11433",
    "DATABASE_NAME" to "work",
    "DATABASE_USER" to user,
    "DATABASE_PASSWORD" to password,
    "DATABASE_TRUST_SERVER_CERTIFICATE" to "true",
    "DATABASE_SCHEMA" to schema,
    "DATABASE_ROLE" to "Test",
    "TOKEN_ISSUER" to issuer,
    "TOKEN_KEYS_URL" to "$issuer/jwks",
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

  /// A browser, which keeps its cookies, and whose redirects the test follows
  inner class Browser {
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

    /// Signs in through the identity provider, which signs in the user at once, and returns the response of the
    /// callback
    fun signIn(subject: String, name: String): HttpResponse<String> {
      user = subject to name
      val signIn = get("/signin")
      check(signIn.statusCode() == 303) { "${signIn.statusCode()} ${signIn.body()}" }
      val authorize = get(signIn.headers().firstValue("Location").orElseThrow())
      check(authorize.statusCode() == 302) { "${authorize.statusCode()} ${authorize.body()}" }
      return get(authorize.headers().firstValue("Location").orElseThrow())
    }
  }

  private fun identityProvider(exchange: HttpExchange) {
    when (exchange.requestURI.path) {
      "/.well-known/openid-configuration" -> respond(exchange, 200, """
        {"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token","jwks_uri":"$issuer/jwks"}
      """)
      "/jwks" -> respond(exchange, 200, JWKSet(signingKey.toPublicJWK()).toString())
      "/authorize" -> {
        val query = form(exchange.requestURI.rawQuery)
        val code = UUID.randomUUID().toString()
        codes[code] = Triple(query.getValue("nonce"), query.getValue("code_challenge"), user)
        exchange.responseHeaders.add("Location", query.getValue("redirect_uri") + "?code=$code&state=" + URLEncoder.encode(query.getValue("state"), UTF_8))
        exchange.sendResponseHeaders(302, -1)
        exchange.close()
      }
      "/token" -> {
        val form = form(exchange.requestBody.readAllBytes().toString(UTF_8))
        val (nonce, challenge, user) = codes.remove(form["code"]) ?: return respond(exchange, 400, """{"error":"invalid_grant"}""")
        val hash = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(form.getValue("code_verifier").toByteArray(UTF_8)))
        if (hash != challenge)
          return respond(exchange, 400, """{"error":"invalid_grant"}""")
        val idToken = SignedJWT(
          JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.keyID).build(),
          JWTClaimsSet.Builder()
            .issuer(issuer).audience("citizen-portal").subject(user.first).claim("name", user.second).claim("nonce", nonce)
            .issueTime(Date.from(Instant.now())).expirationTime(Date.from(Instant.now().plusSeconds(300)))
            .build(),
        ).apply { sign(RSASSASigner(signingKey)) }.serialize()
        respond(exchange, 200, """{"access_token":"user-token","token_type":"Bearer","expires_in":300,"id_token":"$idToken"}""")
      }
      else -> respond(exchange, 404, "{}")
    }
  }

  private fun respond(exchange: HttpExchange, status: Int, body: String) {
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
