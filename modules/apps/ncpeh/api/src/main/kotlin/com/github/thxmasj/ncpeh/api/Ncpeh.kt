package com.github.thxmasj.ncpeh.api

import com.github.thxmasj.backend.core.JsonLinesListener
import com.github.thxmasj.backend.core.StateMachine
import com.github.thxmasj.backend.core.database.DataSourceBuilder
import com.github.thxmasj.backend.core.database.Database
import com.github.thxmasj.backend.database.mssql.MssqlDatabase
import com.github.thxmasj.backend.http.Headers
import com.github.thxmasj.backend.http.HttpRequest.Method
import com.github.thxmasj.backend.http.HttpResponse
import com.github.thxmasj.backend.http.inbox.AccessTokenVerifier
import com.github.thxmasj.backend.http.inbox.DPoPProofs
import com.github.thxmasj.backend.http.inbox.HttpInbox
import com.github.thxmasj.backend.http.inbox.HttpServer
import com.github.thxmasj.backend.http.inbox.NettyHttpServer
import com.github.thxmasj.backend.http.outbox.JdkHttpClient
import com.github.thxmasj.backend.transport.kafka.outbox.KafkaOutboxProducer
import com.github.thxmasj.ncpeh.PatientSummaries
import com.github.thxmasj.ncpeh.SummaryValidator
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.Duration
import kotlin.system.exitProcess
import reactor.core.publisher.Mono

/// The API of the National Contact Point for eHealth: the contact points of the countries of treatment ask it for the
/// Patient Summaries of Norwegian patients.
///
/// Usage:
///
/// - `ncpeh-api` serves the API on `$PORT` until terminated.
/// - `ncpeh-api migrate` creates the database schema and exits. Run it as a one-off admin process before serving.
object Ncpeh {

  // The application is configured and deployed for SQL Server, including Azure SQL
  private val database: Database = MssqlDatabase()

  @JvmStatic
  fun main(args: Array<String>) {
    val t0 = System.nanoTime()
    val config = Config.fromEnvironment(System.getenv())
    when (args.firstOrNull() ?: "serve") {
      "serve" -> {
        val running = start(config)
        println("Listening on port ${running.server.port()} after ${Duration.ofNanos(System.nanoTime() - t0).toMillis()} ms")
        // A container runtime stops the process with SIGTERM, which runs the shutdown hooks
        Runtime.getRuntime().addShutdownHook(Thread { running.close() })
        running.server.awaitClosed()
      }
      "migrate" -> {
        migrate(config)
        println("Migrated schema ${config.schema}")
      }
      else -> {
        System.err.println("Usage: ncpeh-api [serve|migrate]")
        exitProcess(2)
      }
    }
  }

  /// The API serving, with its state machine and the producer of the disclosures, which are closed in this order
  internal class Running(val server: HttpServer.Listening, val stateMachine: StateMachine, val producer: KafkaOutboxProducer) {
    fun close() {
      runCatching { server.close() }.onFailure { System.err.println("Failed to stop listening: $it") }
      runCatching { stateMachine.close() }.onFailure { System.err.println("Failed to stop the state machine: $it") }
      runCatching { producer.close() }.onFailure { System.err.println("Failed to stop the Kafka producer: $it") }
    }
  }

  /// Creates the schema if it does not exist, and fails if it exists with a different structure
  internal fun migrate(config: Config) {
    val role = config.required(config.role, "DATABASE_ROLE")
    database.createSchema(DataSourceBuilder(database, config.database).build(), config.schema, role)
      .timeout(Duration.ofSeconds(30))
      .block()
  }

  internal fun start(config: Config): Running {
    // Loads the profiles before serving, as the first summary would otherwise wait for it
    val validator = SummaryValidator.create()
    val producer = KafkaOutboxProducer(config.kafka.ifEmpty { throw IllegalArgumentException("Environment variable KAFKA_BOOTSTRAP_SERVERS is required") })
    val summaries = PatientSummaries(
      PatientSummaries.NationalServices(
        config.required(config.register, "REGISTER_URL"),
        config.required(config.record, "RECORD_URL"),
        config.required(config.medications, "MEDICATIONS_URL"),
        config.sourceTimeout,
        JdkHttpClient(),
      ),
      validator,
      PatientSummaries.Publication(producer, config.topic),
    )
    val verifier = AccessTokenVerifier.fetchingKeys(
      config.required(config.keys, "TOKEN_ISSUER"),
      config.required(config.issuer, "TOKEN_ISSUER"),
      config.audience,
      Clock.systemUTC(),
    )
    val proofs = DPoPProofs(config.required(config.url, "API_URL"), Clock.systemUTC())
    val inbox = Api.inbox(summaries, verifier, proofs)
    val stateMachine = stateMachine(config, inbox)
    return Running(serve(stateMachine, inbox, config.port), stateMachine, producer)
  }

  private fun stateMachine(config: Config, inbox: HttpInbox) = StateMachine(
    null,
    inbox.entityTypes(),
    DataSourceBuilder(database, config.database).buildPooled(),
    null, // The schema is created by the migrate admin process
    config.schema,
    null,
    Clock.systemUTC(),
    // Writes the events to stdout, one line per event, and leaves routing and storage of the stream to the
    // execution environment
    JsonLinesListener(),
  )

  private fun serve(stateMachine: StateMachine, inbox: HttpInbox, port: Int): HttpServer.Listening =
    NettyHttpServer(stateMachine, inbox)
      .filter { request, next ->
        when {
          request.method() == Method.GET && request.uri().path == "/health" ->
            Mono.just(HttpResponse(200, "OK", Headers.of("Content-Type", "text/plain"), "OK".toByteArray(UTF_8)))
          request.method() == Method.GET && request.uri().path == "/metadata" ->
            Mono.just(HttpResponse(200, "OK", Headers.of("Content-Type", "application/fhir+json;charset=UTF-8"), Api.capabilityStatement))
          else -> next.apply(request)
        }
      }
      .listen(port)
}
