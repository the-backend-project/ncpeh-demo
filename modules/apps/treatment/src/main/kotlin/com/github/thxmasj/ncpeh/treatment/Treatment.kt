package com.github.thxmasj.ncpeh.treatment

import com.github.thxmasj.backend.core.JsonLinesListener
import com.github.thxmasj.backend.core.StateMachine
import com.github.thxmasj.backend.core.database.DataSourceBuilder
import com.github.thxmasj.backend.core.database.Database
import com.github.thxmasj.backend.database.mssql.MssqlDatabase
import com.github.thxmasj.backend.http.inbox.HttpInbox
import com.github.thxmasj.backend.http.inbox.HttpServer
import com.github.thxmasj.backend.http.inbox.NettyHttpServer
import com.github.thxmasj.backend.http.inbox.OpenIdConnectClient
import com.github.thxmasj.backend.http.outbox.AccessTokenSupplier
import com.github.thxmasj.backend.http.outbox.JdkHttpClient
import com.github.thxmasj.backend.http.outbox.NettyHttpClient
import com.github.thxmasj.backend.http.outbox.NettyHttpClientBuilder
import java.net.URI
import java.time.Clock
import java.time.Duration
import kotlin.system.exitProcess

/// The web application of the country of treatment, Sweden, where a doctor signs in and looks up the Patient Summary of
/// a Norwegian patient at the Norwegian National Contact Point for eHealth, as the contact point of Sweden, `ncp-se`.
///
/// Usage:
///
/// - `ncpeh-treatment` serves the application on `$PORT` until terminated.
/// - `ncpeh-treatment migrate` creates the database schema and exits. Run it as a one-off admin process before serving.
object Treatment {

  // The application is configured and deployed for SQL Server, including Azure SQL
  private val database: Database = MssqlDatabase()

  /// The scope of the access tokens to the Norwegian contact point
  private const val SCOPE = "patient-summary"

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
        System.err.println("Usage: ncpeh-treatment [serve|migrate]")
        exitProcess(2)
      }
    }
  }

  /// The application serving, with its state machine and the supplier of its access tokens, which are closed in this
  /// order
  internal class Running(val server: HttpServer.Listening, val stateMachine: StateMachine, val tokens: AccessTokenSupplier) {
    fun close() {
      runCatching { server.close() }.onFailure { System.err.println("Failed to stop listening: $it") }
      runCatching { stateMachine.close() }.onFailure { System.err.println("Failed to stop the state machine: $it") }
      runCatching { tokens.close() }.onFailure { System.err.println("Failed to stop the access token supplier: $it") }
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
    val url = config.required(config.url, "URL")
    val issuer = config.required(config.issuer, "ISSUER")
    val provider = OpenIdConnectClient(OpenIdConnectClient.Config(
      issuer,
      config.required(config.clientId, "CLIENT_ID"),
      config.clientSecret,
      "openid profile",
      URI.create("$url/callback"),
    ))
    // The access tokens of the application as the contact point of Sweden, fetched with a client assertion signed
    // with its key, and bound to a key of the supplier's own by DPoP, so that one which leaks can't be used without it
    val tokens = AccessTokenSupplier.Builder(JdkHttpClient(), config.required(config.tokenUrl, "TOKEN_URL"))
      .privateKeyJwt(config.ncpClientId, config.required(config.ncpClientKey, "NCP_CLIENT_KEY"), issuer)
      .scopes(listOf(SCOPE))
      .dpop()
      .build()
    val contactPoint = NettyHttpClient(NettyHttpClientBuilder().responseTimeout(config.lookupTimeout).build(), tokens)
    val lookups = Lookups(config.required(config.ncpehUrl, "NCPEH_URL"), config.lookupTimeout, contactPoint)
    val sessions = Sessions(
      provider,
      lookups,
      Sessions.Settings(config.professionalRole, config.organisation, config.sessionLifetime, config.secure),
      JdkHttpClient(),
    )
    val stateMachine = stateMachine(config, sessions.inbox)
    // A request of a lookup waits for the contact point, so it is answered after the lookup has timed out
    val server = NettyHttpServer(stateMachine, sessions.inbox, config.lookupTimeout.plusSeconds(10)).listen(config.port)
    return Running(server, stateMachine, tokens)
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
}
