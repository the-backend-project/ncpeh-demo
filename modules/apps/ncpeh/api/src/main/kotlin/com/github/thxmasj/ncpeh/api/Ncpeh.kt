package com.github.thxmasj.ncpeh.api

import com.github.thxmasj.backend.core.JsonLinesListener
import com.github.thxmasj.backend.core.Migration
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
import com.github.thxmasj.backend.http.outbox.AccessTokenSupplier
import com.github.thxmasj.backend.http.outbox.JdkHttpClient
import com.github.thxmasj.backend.http.outbox.NettyHttpClient
import com.github.thxmasj.backend.http.outbox.NettyHttpClientBuilder
import com.github.thxmasj.backend.transport.kafka.outbox.KafkaOutboxProducer
import com.github.thxmasj.ncpeh.PatientSummaries
import com.github.thxmasj.ncpeh.SummaryValidator
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import kotlin.system.exitProcess
import reactor.core.publisher.Mono

/// The API of the National Contact Point for eHealth: the contact points of the countries of treatment ask it for the
/// Patient Summaries of Norwegian patients.
///
/// Usage:
///
/// - `ncpeh-api` serves the API on `$PORT` until terminated. It publishes the disclosures to Kafka if
///   `KAFKA_BOOTSTRAP_SERVERS` is set, as in Compose, and otherwise delivers them to the citizen portal at `PORTAL_URL`
///   over HTTP, with an access token of the identity provider it gets as the client `CLIENT_ID`, authenticated with
///   the private key `CLIENT_KEY`, as on Azure, which spares the deployment a Kafka broker.
/// - `ncpeh-api migrate` creates the database schema, for the role in `DATABASE_ROLE`, and exits, with 1 if it fails.
///   It reads only the database's settings, and tries again while the database is unavailable, as a serverless Azure
///   SQL database is while it resumes from auto-pause, for `MIGRATE_TIMEOUT_SECONDS` in all, 180 by default. Run it as
///   a one-off admin process before serving.
object Ncpeh {

  // The application is configured and deployed for SQL Server, including Azure SQL
  private val database: Database = MssqlDatabase()

  @JvmStatic
  fun main(args: Array<String>) {
    val t0 = System.nanoTime()
    when (args.firstOrNull() ?: "serve") {
      "serve" -> {
        val running = start(Config.fromEnvironment(System.getenv()))
        println("Listening on port ${running.server.port()} after ${Duration.ofNanos(System.nanoTime() - t0).toMillis()} ms")
        // A container runtime stops the process with SIGTERM, which runs the shutdown hooks
        Runtime.getRuntime().addShutdownHook(Thread { running.close() })
        running.server.awaitClosed()
      }
      "migrate" -> Migration.run(System.getenv(), Config.DEFAULT_SCHEMA)
      else -> {
        System.err.println("Usage: ncpeh-api [serve|migrate]")
        exitProcess(2)
      }
    }
  }

  /// The API serving, with its state machine and the producer of the disclosures, if they are published to Kafka,
  /// which are closed in this order
  ///
  /// @param warmUp the warm-up of the validator, which completes once it is done
  internal class Running(
    val server: HttpServer.Listening,
    val stateMachine: StateMachine,
    val producer: KafkaOutboxProducer?,
    val warmUp: CompletableFuture<Void>,
  ) {
    fun close() {
      runCatching { server.close() }.onFailure { System.err.println("Failed to stop listening: $it") }
      runCatching { stateMachine.close() }.onFailure { System.err.println("Failed to stop the state machine: $it") }
      runCatching { producer?.close() }.onFailure { System.err.println("Failed to stop the Kafka producer: $it") }
    }
  }

  internal fun start(config: Config): Running {
    // Reads the indexes of the FHIR packages, and parses the profiles the summaries are validated against when it is
    // warmed up, once the API listens
    val validator = SummaryValidator.create()
    val producer = config.kafka.takeIf { it.isNotEmpty() }?.let(::KafkaOutboxProducer)
    val publication = if (producer != null) PatientSummaries.Publication.Kafka(producer, config.topic) else portal(config)
    val summaries = PatientSummaries(
      PatientSummaries.NationalServices(
        config.required(config.register, "REGISTER_URL"),
        config.required(config.record, "RECORD_URL"),
        config.required(config.medications, "MEDICATIONS_URL"),
        config.sourceTimeout,
        JdkHttpClient(),
      ),
      validator,
      publication,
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
    val server = serve(stateMachine, inbox, config.port)
    return Running(server, stateMachine, producer, warmUp(validator))
  }

  /// Warms the validator up on a thread of its own, so that starting isn't slowed down by it, while the first summary
  /// asked for, if it comes before the warm-up is done, waits only for what is still to be parsed
  private fun warmUp(validator: SummaryValidator): CompletableFuture<Void> {
    val t0 = System.nanoTime()
    return CompletableFuture.runAsync(validator::warmUp) { Thread.ofPlatform().name("validator-warm-up").daemon().start(it) }
      .whenComplete { _, e ->
        if (e == null) println("Warmed up the validator after ${Duration.ofNanos(System.nanoTime() - t0).toMillis()} ms")
        else System.err.println("Failed to warm up the validator: $e")
      }
  }

  /// The delivery of the disclosures to the portal over HTTP, with access tokens of the scope `disclosures`, which the
  /// client gets at the identity provider's token endpoint with a client assertion signed by its key
  private fun portal(config: Config): PatientSummaries.Publication.Http {
    val portal = config.portal
      ?: throw IllegalArgumentException("Environment variable KAFKA_BOOTSTRAP_SERVERS or PORTAL_URL is required")
    val issuer = config.required(config.issuer, "TOKEN_ISSUER")
    val http = NettyHttpClientBuilder().responseTimeout(Duration.ofSeconds(30)).build()
    val tokens = AccessTokenSupplier.Builder(NettyHttpClient(http), URI.create("${issuer.toString().trimEnd('/')}/token"))
      .privateKeyJwt(config.clientId, config.required(config.clientKey, "CLIENT_KEY"), issuer)
      .scopes(listOf(DISCLOSURES_SCOPE))
      .build()
    return PatientSummaries.Publication.Http(portal, NettyHttpClient(http, tokens))
  }

  /// The scope of the portal's access tokens for delivering disclosures
  private const val DISCLOSURES_SCOPE = "disclosures"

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
