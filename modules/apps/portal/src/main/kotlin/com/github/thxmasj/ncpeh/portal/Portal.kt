package com.github.thxmasj.ncpeh.portal

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.EntitySelector.idEvent
import com.github.thxmasj.backend.core.EntitySelector.newEntity
import com.github.thxmasj.backend.core.JsonLinesListener
import com.github.thxmasj.backend.core.Migration
import com.github.thxmasj.backend.core.StateMachine
import com.github.thxmasj.backend.core.Validated.valid
import com.github.thxmasj.backend.core.database.DataSourceBuilder
import com.github.thxmasj.backend.core.database.Database
import com.github.thxmasj.backend.core.database.DatabaseClient
import com.github.thxmasj.backend.database.mssql.MssqlDatabase
import com.github.thxmasj.backend.http.Headers
import com.github.thxmasj.backend.http.HttpRequest
import com.github.thxmasj.backend.http.HttpRequest.Method
import com.github.thxmasj.backend.http.HttpResponse
import com.github.thxmasj.backend.http.Masking
import com.github.thxmasj.backend.http.inbox.AccessTokenVerifier
import com.github.thxmasj.backend.http.inbox.Form
import com.github.thxmasj.backend.http.inbox.HttpInbox
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest.parseMessageId
import com.github.thxmasj.backend.http.inbox.HttpServer
import com.github.thxmasj.backend.http.inbox.NettyHttpServer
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
/// | `GET /log?identifier={identifier}`         | `200 OK` with the page of the patient's log, newest first, as HTML |
/// | `GET /log`                                 | `200 OK` with the form of the page                           |
/// | `GET /`                                    | `303 See Other` to `/log`                                    |
///
/// A lookup takes an access token of the identity provider with the scope `access-log`, of the citizen portal it
/// stands in for, which would show a patient their own log only. A disclosure delivered over HTTP takes one with the
/// scope `disclosures`, of the contact point, and is logged once, however often it is delivered.
///
/// The page takes no token, and shows the log of any patient by their identity number: it is a demo view, which says
/// so, as the patient's side of the demo can't be shown in a browser otherwise. A real citizen portal would sign the
/// patient in, and show them their own log only.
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
    val kafka: Map<String, String>,
    val topic: String,
    val function: String?,
  ) {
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

  /// The portal running: its server, the consumer of the disclosures, if it has one of its own, and the state machine,
  /// which are closed in this order
  internal class Running(val server: HttpServer.Listening, val consumer: KafkaInboxConsumer.Running?, val stateMachine: StateMachine) {
    fun close() {
      runCatching { server.close() }.onFailure { System.err.println("Failed to stop listening: $it") }
      runCatching { consumer?.close() }.onFailure { System.err.println("Failed to stop consuming: $it") }
      runCatching { stateMachine.close() }.onFailure { System.err.println("Failed to stop the state machine: $it") }
    }
  }

  internal fun start(config: Config): Running {
    val issuer = config.issuer ?: throw IllegalArgumentException("Environment variable TOKEN_ISSUER is required")
    val verifier = AccessTokenVerifier.fetchingKeys(config.keys!!, issuer, null, Clock.systemUTC())
    val kafkaInbox = KafkaInbox.of(listOf(disclosures(config.topic)))
    val httpInbox = HttpInbox.of(listOf(lookup(verifier), delivery(verifier), page()))
    val stateMachine = StateMachine(
      null,
      (kafkaInbox.entityTypes() + httpInbox.entityTypes()).distinct(),
      DataSourceBuilder(database, config.database).buildPooled(),
      null, // The schema is created by the migrate admin process
      config.schema,
      null,
      Clock.systemUTC(),
      JsonLinesListener(),
    )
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
      // The form of the page, and the start page, which leads to it, are answered without the state machine, as is a
      // request of the page with an identifier which isn't one, with the form and an error
      .filter { request, next ->
        if (request.method() != Method.GET)
          next.apply(request)
        else when (request.uri().path) {
          "/" -> Mono.just(HttpResponse(303, "See Other", pageHeaders("Location", "/log"), null))
          "/log" -> when (val identifier = identifier(request)) {
            null -> Mono.just(html(200, Pages.form(), null))
            is Identifier.Invalid -> Mono.just(html(400, Pages.form("A Norwegian national identity number or D number has 11 digits.", identifier.text), null))
            is Identifier.Valid -> next.apply(request)
          }
          else -> next.apply(request)
        }
      }
      .listen(config.port)
    return Running(server, consumer, stateMachine)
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

  /// The identifier of the query of a request of the page, if it has one
  private sealed interface Identifier {
    data class Valid(val text: String) : Identifier
    data class Invalid(val text: String) : Identifier
  }

  private val identifierPattern = Regex("[0-9]{11}")

  private fun identifier(request: HttpRequest<ByteArray>): Identifier? {
    val query = try {
      Form.parse(request.uri().rawQuery)
    } catch (_: IllegalArgumentException) {
      emptyMap()
    }
    val text = query["identifier"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (identifierPattern.matches(text)) Identifier.Valid(text) else Identifier.Invalid(text)
  }

  /// No script at all, and styles only of the page itself
  private fun pageHeaders(vararg fields: String): Headers = Headers.builder()
    .add("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
    .add("X-Content-Type-Options", "nosniff")
    .add("Referrer-Policy", "same-origin")
    .add("Cache-Control", "no-store")
    .also { b -> fields.toList().chunked(2).forEach { (name, value) -> b.add(name, value) } }
    .build()

  private fun html(status: Int, page: String, correlationId: String?): HttpResponse<ByteArray> = HttpResponse(
    status,
    if (status == 200) "OK" else "Bad Request",
    pageHeaders("Content-Type", "text/html;charset=UTF-8", *(correlationId?.let { arrayOf("X-Correlation-Id", it) } ?: arrayOf())),
    page.toByteArray(UTF_8),
  )

  /// A view of the access log of a patient in the page, by their identity number, which the filter in front of the
  /// inbox has checked. A patient whose summary has never been disclosed has no log, and is viewed as a new entity,
  /// which is not stored, so that the page says so. The identifier is masked in the events of the request, and the
  /// page is not kept at all.
  private fun page(): HttpInboxRequest<String> =
    HttpInboxRequest
      .matching { m -> m.method() == Method.GET && m.uri().path == "/log" && identifier(m) is Identifier.Valid }
      .contentParser { r -> valid((identifier(r) as Identifier.Valid).text) }
      .masking(Masking.queryParameters("identifier").andResponseBody())
      .notStored()
      .process(
        AccessLogs.AccessLogViewed,
        AccessLogs.entityType,
        { r -> r.body() },
        { _, patient -> valid(idEvent(AccessLogs.PatientIdentifierClaimed, patient, newEntity())) },
      )
      .response(AccessLogs.AccessLogReported) { c -> html(200, Pages.log(c.input()), c.correlationId()) }
      .build("Access log page", UUID.fromString("512fd086-44e2-4f5d-a9ef-42054d9efbdc"))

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
