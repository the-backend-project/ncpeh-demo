package com.github.thxmasj.ncpeh.treatment

import com.github.thxmasj.backend.core.database.Database
import com.github.thxmasj.backend.core.database.DatabaseClient
import com.zaxxer.hikari.HikariDataSource
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS

/// The wake-up of the database, which a serverless Azure SQL database needs when it has paused after a period without
/// connections, and which takes about a minute. The application starts without waiting for it, and a thread of its own
/// connects until the database answers, which is what resumes it. Until then, it tells that the database hasn't
/// answered, and how long it is expected to take still, and a connection is waited for a short time only, by the
/// requests and the workers of the state machine, so that they don't hold up its closing.
///
/// @param pool     the pool of the state machine, see [pool], which is connected to until it gives a connection
/// @param expected how long the database is expected to take to answer, from now
internal class Wakeup(pool: HikariDataSource, private val expected: Duration, private val clock: Clock) : AutoCloseable {

  private val started: Instant = clock.instant()
  private val answered = CountDownLatch(1)
  @Volatile private var closed = false
  private val thread = Thread.ofPlatform().name("database-wake-up").daemon().start { wake(pool) }

  /// Whether the database has answered
  val isAwake: Boolean get() = answered.count == 0L

  /// Waits up to the timeout for the database to answer, and tells whether it has
  fun await(timeout: Duration): Boolean = answered.await(timeout.toMillis(), MILLISECONDS)

  /// How much longer the database is expected to take to answer, which is zero once the expected time has passed
  fun remaining(): Duration =
    expected.minus(Duration.between(started, clock.instant())).let { if (it.isNegative) Duration.ZERO else it }

  private fun wake(pool: HikariDataSource) {
    var failures = 0
    while (!closed) {
      try {
        pool.connection.close()
        pool.hikariConfigMXBean.connectionTimeout = AWAKE_TIMEOUT.toMillis()
        answered.countDown()
        if (failures > 0) println("The database answered after ${Duration.between(started, clock.instant()).toMillis()} ms")
        return
      } catch (e: SQLException) {
        if (closed) return
        if (failures++ == 0) println("Waiting for the database to answer: ${e.message}")
        try {
          Thread.sleep(RETRY_INTERVAL)
        } catch (_: InterruptedException) {
          return
        }
      }
    }
  }

  override fun close() {
    closed = true
    thread.interrupt()
  }

  companion object {

    /// How long a paused database takes to answer, which was about 50 seconds when tried in Azure
    val EXPECTED: Duration = Duration.ofSeconds(60)

    /// How long the application waits for the database before it listens, so that the page isn't shown when it is
    /// up, as the host holds the requests until the application listens
    val GRACE: Duration = Duration.ofSeconds(3)

    private val RETRY_INTERVAL: Duration = Duration.ofSeconds(1)

    /// How long a connection is waited for until the database has answered
    private val WAKING_TIMEOUT: Duration = Duration.ofSeconds(2)

    /// How long a connection is waited for once the database has answered, Hikari's default
    private val AWAKE_TIMEOUT: Duration = Duration.ofSeconds(30)

    /// The pool of a state machine which doesn't connect until it is asked for a connection, so that the application
    /// can start while the database is paused. Closing the state machine closes it.
    fun pool(database: Database, config: DatabaseClient.Config): HikariDataSource = HikariDataSource().apply {
      maximumPoolSize = config.maximumPoolSize()
      dataSource = database.dataSource(config)
      initializationFailTimeout = -1
      connectionTimeout = WAKING_TIMEOUT.toMillis()
    }
  }
}
