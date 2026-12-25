package com.github.thxmasj.ncpeh.portal

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.EntitySelector.idEvent
import com.github.thxmasj.backend.core.EntitySelector.newEntity
import com.github.thxmasj.backend.core.JsonLinesListener
import com.github.thxmasj.backend.core.Migration
import com.github.thxmasj.backend.core.StateMachine
import com.github.thxmasj.backend.core.Validated.valid
import com.github.thxmasj.backend.core.database.Database
import com.github.thxmasj.backend.core.database.DatabaseClient
import com.github.thxmasj.backend.database.mssql.MssqlDatabase
import com.github.thxmasj.backend.http.Headers
import com.github.thxmasj.backend.http.HttpRequest.Method
import com.github.thxmasj.backend.http.HttpResponse
import com.github.thxmasj.backend.http.inbox.AccessTokenVerifier
import com.github.thxmasj.backend.http.inbox.Cookies
import com.github.thxmasj.backend.http.inbox.HttpInbox
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest.parseMessageId
import com.github.thxmasj.backend.http.inbox.HttpServer
import com.github.thxmasj.backend.http.inbox.NettyHttpServer
import com.github.thxmasj.backend.http.inbox.OpenIdConnectClient
import com.github.thxmasj.backend.http.outbox.JdkHttpClient
import com.github.thxmasj.backend.transport.kafka.functions.KafkaTriggerFilter
import com.github.thxmasj.backend.transport.kafka.inbox.KafkaInbox
import com.github.thxmasj.backend.transport.kafka.inbox.KafkaInboxConsumer
import com.github.thxmasj.backend.transport.kafka.inbox.KafkaInboxRequest
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlin.system.exitProcess
import reactor.core.publisher.Mono

/// The log of who has seen the summaries of a patient, standing in for that of a citizen portal: it takes the
/// disclosures of the contact point, and answers lookups of the log of a patient.
///
/// | Request                                    | Response                                                     |
/// |--------------------------------------------|--------------------------------------------------------------|
/// | `GET /patients/{identifier}/disclosures`   | `200 OK` with the disclosures of the patient's summary, as JSON |
/// | `PUT /disclosures/{request}`               | `201 Created` once the disclosure of the request is logged, also when it is delivered again |
/// | `GET /log`                                 | `200 OK` with the page of the log of the patient signed in, newest first, as HTML, or the start page |
/// | `GET /signin`                              | `303 See Other` to the identity provider, where the patient signs in with the eID |
/// | `GET /callback`                            | `303 See Other` to `/log`, with a session cookie, once the patient has signed in |
/// | `POST /signout`                            | `303 See Other` to `/log`, without the session cookie        |
/// | `GET /`                                    | `303 See Other` to `/log`                                    |
///
/// A lookup takes an access token of the identity provider with the scope `access-log`, of the citizen portal it
/// stands in for. A disclosure delivered over HTTP takes one with the scope `disclosures`, of the contact point, and is
/// logged once, however often it is delivered.
///
/// The page shows a patient their own log only: they sign in at the identity provider, as the client
/// `citizen-portal`, which signs them in with the eID, and the page shows the log of the national identity number of
/// the ID token (see [Sessions]).
///
/// Usage:
///
/// - `ncpeh-portal` serves the lookups, the page and the disclosures delivered over HTTP on `$PORT` until terminated,
///   and consumes the disclosures published to Kafka, if `KAFKA_BOOTSTRAP_SERVERS` is set, as in Compose. On Azure
///   Functions, where the app scales to zero and a consumer would stop with it, the Functions host may consume them
///   with the Kafka trigger of the function named in `DISCLOSURES_FUNCTION`, and post them to the portal instead. By
///   default, the contact point delivers them over HTTP there, as the deployment has no Kafka broker.
/// - `ncpeh-portal migrate` creates the database schema, for the role in `DATABASE_ROLE`, and exits, with 1 if it
///   fails. It reads only the database's settings, and tries again while the database is unavailable, as a serverless
///   Azure SQL database is while it resumes from auto-pause, for `MIGRATE_TIMEOUT_SECONDS` in all, 180 by default.
object Portal {

  const val SCOPE = "access-log"

  /// The scope of the access tokens of the contact point delivering disclosures
  const val DISCLOSURES_SCOPE = "disclosures"

  private val database: Database = MssqlDatabase()

  /// The configuration, read from environment variables
  ///
  /// @param issuer   the identity provider, of `TOKEN_ISSUER`, which issues the access tokens and signs the patients in
  /// @param url      the URL the patients use the portal at, of `URL`, whose `/callback` is the redirect URI registered
  ///                 at the identity provider
  /// @param clientId the client id of the portal at the identity provider, of `CLIENT_ID`
  /// @param clientSecret its secret, of `CLIENT_SECRET`, or null for a public client
  /// @param sessionLifetime how long a patient stays signed in, of `SESSION_LIFETIME_SECONDS`
  /// @param kafka    the properties of the Kafka consumer, e.g. `bootstrap.servers`, of `KAFKA_*` variables, without
  ///                 which the portal consumes nothing of its own
  /// @param function the function whose Kafka trigger delivers the disclosures, of `DISCLOSURES_FUNCTION`, or null to
  ///                 consume them with a consumer of the portal's own, if it has one
  internal data class Config(
    val port: Int,
    val database: DatabaseClient.Config,
    val schema: String,
    val issuer: URI?,
    val keys: URI?,
    val url: URI?,
    val clientId: String,
    val clientSecret: String?,
    val sessionLifetime: Duration,
    val kafka: Map<String, String>,
    val topic: String,
    val function: String?,
  ) {
    /// Whether the cookies are only sent over HTTPS, which they are unless the portal is served over plain HTTP, e.g.
    /// locally
    val secure: Boolean get() = url?.scheme == "https"

    companion object {

      /// The schema of the portal, unless `DATABASE_SCHEMA` names another, which `migrate` creates too
      const val DEFAULT_SCHEMA = "ncpeh_portal"

      fun fromEnvironment(env: Map<String, String>): Config {
        val issuer = env["TOKEN_ISSUER"]?.let(URI::create)
        return Config(
          port = env.getOrDefault("PORT", "8080").toInt(),
          database = DatabaseClient.Config.fromEnvironment(env, "mssql"),
          schema = env.getOrDefault("DATABASE_SCHEMA", DEFAULT_SCHEMA),
          issuer = issuer,
          keys = env["TOKEN_KEYS_URL"]?.let(URI::create) ?: issuer?.let { URI.create("${it.toString().trimEnd('/')}/.well-known/jwks.json") },
          url = env["URL"]?.trimEnd('/')?.let(URI::create),
          clientId = env.getOrDefault("CLIENT_ID", "citizen-portal"),
          clientSecret = env["CLIENT_SECRET"]?.takeIf { it.isNotBlank() },
          sessionLifetime = Duration.ofSeconds(env.getOrDefault("SESSION_LIFETIME_SECONDS", "3600").toLong()),
          kafka = mapOf("group.id" to "ncpeh-portal", "auto.offset.reset" to "earliest") +
            env.filterKeys { it.startsWith("KAFKA_") && it != "KAFKA_TOPIC" }
              .mapKeys { it.key.removePrefix("KAFKA_").lowercase().replace('_', '.') },
          topic = env.getOrDefault("KAFKA_TOPIC", "ncpeh.disclosures"),
          function = env["DISCLOSURES_FUNCTION"]?.takeIf { it.isNotBlank() },
        )
      }
    }
  }

  @JvmStatic
  fun main(args: Array<String>) {
    val t0 = System.nanoTime()
    when (args.firstOrNull() ?: "serve") {
      "serve" -> {
        val running = start(Config.fromEnvironment(System.getenv()))
        println("Listening on port ${running.server.port()} after ${Duration.ofNanos(System.nanoTime() - t0).toMillis()} ms")
        Runtime.getRuntime().addShutdownHook(Thread { running.close() })
        running.server.awaitClosed()
      }
      "migrate" -> Migration.run(System.getenv(), Config.DEFAULT_SCHEMA)
      else -> {
        System.err.println("Usage: ncpeh-portal [serve|migrate]")
        exitProcess(2)
      }
    }
  }

  /// The portal running: its server, the consumer of the disclosures, if it has one of its own, the wake-up of its
  /// database and the state machine, which are closed in this order
  internal class Running(
    val server: HttpServer.Listening,
    val consumer: KafkaInboxConsumer.Running?,
    val wakeup: Wakeup,
    val stateMachine: StateMachine,
  ) {
    fun close() {
      runCatching { server.close() }.onFailure { System.err.println("Failed to stop listening: $it") }
      runCatching { consumer?.close() }.onFailure { System.err.println("Failed to stop consuming: $it") }
      wakeup.close()
      runCatching { stateMachine.close() }.onFailure { System.err.println("Failed to stop the state machine: $it") }
    }
  }

  internal fun start(config: Config): Running {
    val issuer = config.issuer ?: throw IllegalArgumentException("Environment variable TOKEN_ISSUER is required")
    val url = config.url ?: throw IllegalArgumentException("Environment variable URL is required")
    val verifier = AccessTokenVerifier.fetchingKeys(config.keys!!, issuer, null, Clock.systemUTC())
    val provider = OpenIdConnectClient(OpenIdConnectClient.Config(issuer, config.clientId, config.clientSecret, "openid profile", URI.create("$url/callback")))
    val sessions = Sessions(provider, Sessions.Settings(config.sessionLifetime, config.secure), JdkHttpClient())
    val kafkaInbox = KafkaInbox.of(listOf(disclosures(config.topic)))
    // The portal starts without waiting for the database, which may be paused, and shows a page while it wakes up,
    // if it doesn't answer before the portal listens
    val pool = Wakeup.pool(database, config.database)
    val wakeup = Wakeup(pool, Wakeup.EXPECTED, Clock.systemUTC())
    val httpInbox = HttpInbox.of(listOf(WakeupPage(wakeup).request) + sessions.requests + listOf(lookup(verifier), delivery(verifier)))
    // Built without connecting to the database, as the database is named. The schema is created by the migrate admin
    // process.
    val stateMachine = StateMachine.builder(
      (kafkaInbox.entityTypes() + httpInbox.entityTypes()).distinct(),
      database,
      database.client(pool),
      config.schema,
    )
      .clock(Clock.systemUTC())
      .listener(JsonLinesListener())
      .build()
    // Either a consumer of the portal's own, or the Functions host posting the disclosures, which comes without
    // credentials, so its filter comes first, or neither, when the contact point delivers them over HTTP
    val consumer = if (config.function == null && config.kafka["bootstrap.servers"] != null)
      KafkaInboxConsumer(stateMachine, kafkaInbox, config.kafka).start()
    else
      null
    val server = NettyHttpServer(stateMachine, httpInbox)
      .let { s -> config.function?.let { s.filter(KafkaTriggerFilter.of(stateMachine, kafkaInbox).function(it)) } ?: s }
      .filter { request, next ->
        if (request.method() == Method.GET && request.uri().path == "/health")
          Mono.just(HttpResponse(200, "OK", Headers.of("Content-Type", "text/plain"), "OK".toByteArray(UTF_8)))
        else
          next.apply(request)
      }
      // The root, which leads to the page, and the page without a session cookie, which is the start page, are
      // answered without the state machine
      .filter { request, next ->
        if (request.method() != Method.GET)
          next.apply(request)
        else when (request.uri().path) {
          "/" -> Mono.just(Replies.response(Replies.redirect(Sessions.LOG_PATH), null))
          Sessions.LOG_PATH ->
            if (Cookies.value(request, Sessions.SESSION_COOKIE) == null) Mono.just(Replies.response(Replies.html(200, Pages.start()), null))
            else next.apply(request)
          else -> next.apply(request)
        }
      }
    wakeup.await(Wakeup.GRACE)
    return Running(server.listen(config.port), consumer, wakeup, stateMachine)
  }

  /// The disclosures published by the contact point, each logged in the access log of its patient, which is created
  /// with the first. They are deduplicated on their header `message-id`, which the contact point's outbox gives them.
  private fun disclosures(topic: String): KafkaInboxRequest<Disclosure> =
    KafkaInboxRequest.topic(topic)
      .contentParser(KafkaInbox.jsonParser(Disclosure::class.java))
      .process(
        AccessLogs.DisclosureLogged,
        AccessLogs.entityType,
        { r -> r.body() },
        { _, d -> valid(idEvent(AccessLogs.PatientIdentifierClaimed, d.patient, newEntity())) },
      )
      .build("Disclosure", UUID.fromString("8e1f7a27-1800-457e-97e7-266e7cf4d222"))

  private val deliveryPath = Regex("/disclosures/[0-9a-f-]{36}")

  /// A disclosure delivered by the contact point over HTTP, by the id of its request, which it is deduplicated on, as
  /// the contact point delivers it again until it is answered with 2xx
  private fun delivery(verifier: AccessTokenVerifier): HttpInboxRequest<Disclosure> =
    HttpInboxRequest
      .matching { m -> m.method() == Method.PUT && deliveryPath.matches(m.uri().path) }
      .contentParser(HttpInbox.jsonParser(Disclosure::class.java))
      .deduplicateOn(parseMessageId("PUT /disclosures/(.*)", 1))
      .authorizer(HttpInbox.bearerToken(verifier, DISCLOSURES_SCOPE))
      .process(
        AccessLogs.DisclosureReceived,
        AccessLogs.entityType,
        { r -> r.body() },
        { _, d -> valid(idEvent(AccessLogs.PatientIdentifierClaimed, d.patient, newEntity())) },
      )
      .build("Disclosure delivery", UUID.fromString("f4a7c2e9-1b3d-4e8f-9a6c-0d5e2b7f8c31"))

  private val path = Regex("/patients/([0-9]{11})/disclosures")

  /// A lookup of the access log of a patient. A patient whose summary has never been disclosed has none, and the inbox
  /// answers the lookup of it with 400 Bad Request, as it does a request for any entity that doesn't exist.
  private fun lookup(verifier: AccessTokenVerifier): HttpInboxRequest<String> =
    HttpInboxRequest
      .matching { m -> m.method() == Method.GET && path.matches(m.uri().path) }
      .contentParser { r -> valid(path.matchEntire(r.uri().path)!!.groupValues[1]) }
      .authorizer(HttpInbox.bearerToken(verifier, SCOPE))
      .notStored()
      .process(
        AccessLogs.AccessLogLookedUp,
        AccessLogs.entityType,
        { r -> r.body() },
        { _, patient -> valid(idEvent(AccessLogs.PatientIdentifierClaimed, patient)) },
      )
      .response(AccessLogs.AccessLogReported) { c ->
        HttpResponse(
          200,
          "OK",
          Headers.of("Content-Type", "application/json;charset=UTF-8", "X-Correlation-Id", c.correlationId()),
          DataType.objectMapper.writeValueAsString(c.input()).toByteArray(UTF_8),
        )
      }
      .build("Access log lookup", UUID.fromString("a7185d28-790d-4feb-8a40-9aefe1dfbb87"))
}
