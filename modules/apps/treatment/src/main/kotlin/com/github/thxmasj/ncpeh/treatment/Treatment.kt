package com.github.thxmasj.ncpeh.treatment

import com.github.thxmasj.backend.core.JsonLinesListener
import com.github.thxmasj.backend.core.Migration
import com.github.thxmasj.backend.core.StateMachine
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
import javax.sql.DataSource
import kotlin.system.exitProcess

/// The web application of the country of treatment, Sweden, where a doctor signs in and looks up the Patient Summary of
/// a Norwegian patient at the Norwegian National Contact Point for eHealth, as the contact point of Sweden, `ncp-se`.
///
/// Usage:
///
/// - `ncpeh-treatment` serves the application on `$PORT` until terminated.
/// - `ncpeh-treatment migrate` creates the database schema, for the role in `DATABASE_ROLE`, and exits, with 1 if it
///   fails. It reads only the database's settings, and tries again while the database is unavailable, as a serverless
///   Azure SQL database is while it resumes from auto-pause, for `MIGRATE_TIMEOUT_SECONDS` in all, 180 by default. Run
///   it as a one-off admin process before serving.
object Treatment {

  // The application is configured and deployed for SQL Server, including Azure SQL
  private val database: Database = MssqlDatabase()

  /// The scope of the access tokens to the Norwegian contact point
  private const val SCOPE = "patient-summary"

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
        System.err.println("Usage: ncpeh-treatment [serve|migrate]")
        exitProcess(2)
      }
    }
  }

  /// The application serving, with the wake-up of its database, its state machine and the supplier of its access
  /// tokens, which are closed in this order
  internal class Running(
    val server: HttpServer.Listening,
    val wakeup: Wakeup,
    val stateMachine: StateMachine,
    val tokens: AccessTokenSupplier,
  ) {
    fun close() {
      runCatching { server.close() }.onFailure { System.err.println("Failed to stop listening: $it") }
      wakeup.close()
      runCatching { stateMachine.close() }.onFailure { System.err.println("Failed to stop the state machine: $it") }
      runCatching { tokens.close() }.onFailure { System.err.println("Failed to stop the access token supplier: $it") }
    }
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
    // The application starts without waiting for the database, which may be paused, and shows a page while it wakes
    // up, if it doesn't answer before the application listens
    val pool = Wakeup.pool(database, config.database)
    val wakeup = Wakeup(pool, Wakeup.EXPECTED, Clock.systemUTC())
    val inbox = HttpInbox.of(listOf(WakeupPage(wakeup).request) + sessions.requests)
    val stateMachine = stateMachine(config, inbox, pool)
    // A request of a lookup waits for the contact point, so it is answered after the lookup has timed out
    val server = NettyHttpServer(stateMachine, inbox, config.lookupTimeout.plusSeconds(10))
    wakeup.await(Wakeup.GRACE)
    return Running(server.listen(config.port), wakeup, stateMachine, tokens)
  }

  /// The state machine on the pool, which is built without connecting to the database, as the database is named
  private fun stateMachine(config: Config, inbox: HttpInbox, pool: DataSource) =
    StateMachine.builder(inbox.entityTypes(), database, database.client(pool), config.schema)
      // The schema is created by the migrate admin process
      .clock(Clock.systemUTC())
      // Writes the events to stdout, one line per event, and leaves routing and storage of the stream to the
      // execution environment
      .listener(JsonLinesListener())
      .build()
}
