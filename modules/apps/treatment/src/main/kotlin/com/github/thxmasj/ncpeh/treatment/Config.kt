package com.github.thxmasj.ncpeh.treatment

import com.github.thxmasj.backend.core.database.DatabaseClient
import java.net.URI
import java.time.Duration

/// The configuration of the application, read from environment variables. What serving requires is null if it isn't
/// set, and checked when serving starts.
///
/// @param url              the URL the doctors use the application at, whose `/callback` is the redirect URI
///                         registered at the identity provider
/// @param issuer           the identity provider the doctors sign in with, which also issues the access tokens of the
///                         application as the client of the Norwegian contact point
/// @param clientId         the client id of the application at the identity provider, for signing doctors in
/// @param clientSecret     its secret, or null for a public client
/// @param ncpClientId      the client id of the application as the contact point of the country of treatment
/// @param ncpClientKey     the private JWK its client assertions are signed with
/// @param tokenUrl         the token endpoint the access tokens are fetched from
/// @param ncpehUrl         the FHIR API of the Norwegian contact point
/// @param professionalRole the role of the doctors, `X-Professional-Role`
/// @param organisation     the organisation of the doctors, `X-Professional-Organisation`, or null for none
/// @param lookupTimeout    how long the contact point may take to answer, after which it is unavailable
/// @param sessionLifetime  how long a doctor stays signed in
internal data class Config(
  val port: Int,
  val database: DatabaseClient.Config,
  val schema: String,
  val url: URI?,
  val issuer: URI?,
  val clientId: String?,
  val clientSecret: String?,
  val ncpClientId: String,
  val ncpClientKey: String?,
  val tokenUrl: URI?,
  val ncpehUrl: URI?,
  val professionalRole: String,
  val organisation: String?,
  val lookupTimeout: Duration,
  val sessionLifetime: Duration,
) {

  /// The value of a setting serving needs, which fails if it isn't set
  fun <T> required(value: T?, variable: String): T =
    value ?: throw IllegalArgumentException("Environment variable $variable is required")

  /// Whether the cookies are only sent over HTTPS, which they are unless the application is served over plain HTTP,
  /// e.g. locally
  val secure: Boolean get() = url?.scheme == "https"

  companion object {

    /// The schema of the app, unless `DATABASE_SCHEMA` names another, which `migrate` creates too
    const val DEFAULT_SCHEMA = "ncpeh_treatment"

    fun fromEnvironment(env: Map<String, String>): Config {
      val issuer = env["ISSUER"]?.let(URI::create)
      return Config(
        port = env.getOrDefault("PORT", "8080").toInt(),
        database = DatabaseClient.Config.fromEnvironment(env, "mssql"),
        schema = env.getOrDefault("DATABASE_SCHEMA", DEFAULT_SCHEMA),
        url = env["URL"]?.trimEnd('/')?.let(URI::create),
        issuer = issuer,
        clientId = env["CLIENT_ID"],
        clientSecret = env["CLIENT_SECRET"]?.takeIf { it.isNotBlank() },
        ncpClientId = env.getOrDefault("NCP_CLIENT_ID", "ncp-se"),
        ncpClientKey = env["NCP_CLIENT_KEY"],
        tokenUrl = env["TOKEN_URL"]?.let(URI::create) ?: issuer?.let { URI.create("${it.toString().trimEnd('/')}/token") },
        ncpehUrl = env["NCPEH_URL"]?.let(URI::create),
        professionalRole = env.getOrDefault("PROFESSIONAL_ROLE", "Physician"),
        organisation = env["PROFESSIONAL_ORGANISATION"]?.takeIf { it.isNotBlank() },
        lookupTimeout = Duration.ofMillis(env.getOrDefault("LOOKUP_TIMEOUT_MILLIS", "15000").toLong()),
        sessionLifetime = Duration.ofSeconds(env.getOrDefault("SESSION_LIFETIME_SECONDS", "3600").toLong()),
      )
    }
  }
}
