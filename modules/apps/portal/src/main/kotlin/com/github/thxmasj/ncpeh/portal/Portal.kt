package com.github.thxmasj.ncpeh.portal

import com.github.thxmasj.backend.core.DataType
import com.github.thxmasj.backend.core.EntitySelector.idEvent
import com.github.thxmasj.backend.core.EntitySelector.newEntity
import com.github.thxmasj.backend.core.JsonLinesListener
import com.github.thxmasj.backend.core.StateMachine
import com.github.thxmasj.backend.core.Validated
import com.github.thxmasj.backend.core.Validated.invalid
import com.github.thxmasj.backend.core.Validated.valid
import com.github.thxmasj.backend.core.database.DataSourceBuilder
import com.github.thxmasj.backend.core.database.Database
import com.github.thxmasj.backend.core.database.DatabaseClient
import com.github.thxmasj.backend.database.mssql.MssqlDatabase
import com.github.thxmasj.backend.http.Headers
import com.github.thxmasj.backend.http.HttpRequest
import com.github.thxmasj.backend.http.HttpRequest.Method
import com.github.thxmasj.backend.http.HttpResponse
import com.github.thxmasj.backend.http.inbox.AccessTokenVerifier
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
import tools.jackson.core.JacksonException

/// The log of who has seen the summaries of a patient, standing in for that of a citizen portal: it takes the
/// disclosures of the contact point, and answers lookups of the log of a patient.
///
/// | Request                                    | Response                                                     |
/// |--------------------------------------------|--------------------------------------------------------------|
/// | `GET /patients/{identifier}/disclosures`   | `200 OK` with the disclosures of the patient's summary, as JSON |
/// | `PUT /disclosures/{request}`               | `201 Created` once the disclosure of the request is logged, also when it is delivered again |
///
/// A lookup takes an access token of the identity provider with the scope `access-log`, of the citizen portal it
/// stands in for, which would show a patient their own log only. A disclosure delivered over HTTP takes one with the
/// scope `disclosures`, of the contact point, and is logged once, however often it is delivered.
///
/// Usage:
///
/// - `ncpeh-portal` serves the lookups and the disclosures delivered over HTTP on `$PORT` until terminated, and
///   consumes the disclosures published to Kafka, if `KAFKA_BOOTSTRAP_SERVERS` is set, as in Compose. On Azure
///   Functions, where the app scales to zero and a consumer would stop with it, the Functions host may consume them
///   with the Kafka trigger of the function named in `DISCLOSURES_FUNCTION`, and post them to the portal instead. By
///   default, the contact point delivers them over HTTP there, as the deployment has no Kafka broker.
/// - `ncpeh-portal migrate` creates the database schema and exits.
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
    val role: String?,
    val issuer: URI?,
    val keys: URI?,
    val kafka: Map<String, String>,
    val topic: String,
    val function: String?,
  ) {
    companion object {
      fun fromEnvironment(env: Map<String, String>): Config {
        val issuer = env["TOKEN_ISSUER"]?.let(URI::create)
        return Config(
          port = env.getOrDefault("PORT", "8080").toInt(),
          database = DatabaseClient.Config.fromEnvironment(env, "mssql"),
          schema = env.getOrDefault("DATABASE_SCHEMA", "ncpeh_portal"),
          role = env["DATABASE_ROLE"],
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
    val config = Config.fromEnvironment(System.getenv())
    when (args.firstOrNull() ?: "serve") {
      "serve" -> {
        val running = start(config)
        println("Listening on port ${running.server.port()} after ${Duration.ofNanos(System.nanoTime() - t0).toMillis()} ms")
        Runtime.getRuntime().addShutdownHook(Thread { running.close() })
        running.server.awaitClosed()
      }
      "migrate" -> {
        migrate(config)
        println("Migrated schema ${config.schema}")
      }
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

  internal fun migrate(config: Config) {
    val role = config.role ?: throw IllegalArgumentException("Environment variable DATABASE_ROLE is required for migration")
    database.createSchema(DataSourceBuilder(database, config.database).build(), config.schema, role)
      .timeout(Duration.ofSeconds(30))
      .block()
  }

  internal fun start(config: Config): Running {
    val issuer = config.issuer ?: throw IllegalArgumentException("Environment variable TOKEN_ISSUER is required")
    val verifier = AccessTokenVerifier.fetchingKeys(config.keys!!, issuer, null, Clock.systemUTC())
    val kafkaInbox = KafkaInbox.of(listOf(disclosures(config.topic)))
    val httpInbox = HttpInbox.of(listOf(lookup(verifier), delivery(verifier)))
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

  /// The disclosure in the body of a delivery, parsed by Jackson rather than by `HttpInbox.jsonParser`, whose Hibernate
  /// Validator finds its logger by reflection, which fails in the native image. The constructor of [Disclosure] refuses
  /// what is missing.
  private fun disclosure(request: HttpRequest<ByteArray>): Validated<Disclosure> =
    try {
      valid(DataType.objectMapper.readValue(request.body() ?: ByteArray(0), Disclosure::class.java))
    } catch (e: JacksonException) {
      invalid("Not a disclosure: ${e.originalMessage}")
    }

  /// A disclosure delivered by the contact point over HTTP, by the id of its request, which it is deduplicated on, as
  /// the contact point delivers it again until it is answered with 2xx
  private fun delivery(verifier: AccessTokenVerifier): HttpInboxRequest<Disclosure> =
    HttpInboxRequest
      .matching { m -> m.method() == Method.PUT && deliveryPath.matches(m.uri().path) }
      .contentParser(::disclosure)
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
