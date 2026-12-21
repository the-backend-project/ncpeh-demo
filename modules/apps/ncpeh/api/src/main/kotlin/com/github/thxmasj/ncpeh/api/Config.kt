package com.github.thxmasj.ncpeh.api

import com.github.thxmasj.backend.core.database.DatabaseClient
import java.net.URI
import java.time.Duration

/// The configuration of the API, read from environment variables. What serving requires is null if it isn't set, and
/// checked when serving starts.
///
/// @param url         the URL the contact points of the countries of treatment call the API at, which their DPoP
///                    proofs are for
/// @param issuer      the identity provider issuing their access tokens
/// @param keys        where the identity provider publishes the keys of the tokens
/// @param audience    the audience the tokens must have, or null for any
/// @param kafka       the properties of the Kafka producer publishing the disclosures, e.g. `bootstrap.servers`, or
///                    none to deliver them to the portal over HTTP
/// @param portal      the URL of the citizen portal, which the disclosures are delivered to over HTTP without Kafka
/// @param clientId    the client the API gets access tokens for the portal as, at the identity provider
/// @param clientKey   the private key of the client as a JWK, which it authenticates with (`private_key_jwt`)
internal data class Config(
  val port: Int,
  val database: DatabaseClient.Config,
  val schema: String,
  val url: URI?,
  val issuer: URI?,
  val keys: URI?,
  val audience: String?,
  val register: URI?,
  val record: URI?,
  val medications: URI?,
  val sourceTimeout: Duration,
  val kafka: Map<String, String>,
  val topic: String,
  val portal: URI?,
  val clientId: String,
  val clientKey: String?,
) {

  /// The value of a setting serving needs, which fails if it isn't set
  fun <T> required(value: T?, variable: String): T =
    value ?: throw IllegalArgumentException("Environment variable $variable is required")

  companion object {

    /// The schema of the app, unless `DATABASE_SCHEMA` names another, which `migrate` creates too
    const val DEFAULT_SCHEMA = "ncpeh"

    fun fromEnvironment(env: Map<String, String>): Config {
      val issuer = env["TOKEN_ISSUER"]?.let(URI::create)
      return Config(
        port = env.getOrDefault("PORT", "8080").toInt(),
        database = DatabaseClient.Config.fromEnvironment(env, "mssql"),
        schema = env.getOrDefault("DATABASE_SCHEMA", DEFAULT_SCHEMA),
        url = env["API_URL"]?.let(URI::create),
        issuer = issuer,
        keys = env["TOKEN_KEYS_URL"]?.let(URI::create) ?: issuer?.let { URI.create("${it.toString().trimEnd('/')}/.well-known/jwks.json") },
        audience = env["TOKEN_AUDIENCE"]?.takeIf { it.isNotBlank() },
        register = env["REGISTER_URL"]?.let(URI::create),
        record = env["RECORD_URL"]?.let(URI::create),
        medications = env["MEDICATIONS_URL"]?.let(URI::create),
        sourceTimeout = Duration.ofMillis(env.getOrDefault("SOURCE_TIMEOUT_MILLIS", "3000").toLong()),
        // KAFKA_BOOTSTRAP_SERVERS and the like, as the properties of the producer, e.g. bootstrap.servers
        kafka = env.filterKeys { it.startsWith("KAFKA_") && it != "KAFKA_TOPIC" }
          .mapKeys { it.key.removePrefix("KAFKA_").lowercase().replace('_', '.') },
        topic = env.getOrDefault("KAFKA_TOPIC", "ncpeh.disclosures"),
        portal = env["PORTAL_URL"]?.takeIf { it.isNotBlank() }?.let(URI::create),
        clientId = env.getOrDefault("CLIENT_ID", "ncpeh-api"),
        clientKey = env["CLIENT_KEY"]?.takeIf { it.isNotBlank() },
      )
    }
  }
}
