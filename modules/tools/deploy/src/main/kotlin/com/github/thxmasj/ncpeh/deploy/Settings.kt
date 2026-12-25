package com.github.thxmasj.ncpeh.deploy

import com.github.thxmasj.backend.deploy.Release
import com.github.thxmasj.backend.deploy.SqlDatabaseArgs
import com.github.thxmasj.backend.deploy.SqlDatabaseArgs.sqlDatabaseArgs
import com.pulumi.Config
import com.pulumi.Context
import com.pulumi.core.Output
import com.pulumi.core.TypeShape

/// The settings of the stack configuration, described in `Pulumi.yaml`
///
/// @param images                  the images of the apps, for `linux/amd64`: those of the release, or those the stack
///                                sets, local or in a registry, which the deployment pulls them from
/// @param eidSigningKey           the private RSA key, as a JWK, which the eID stub signs its ID tokens with on every
///                                instance
/// @param ncpJwks                 the public JWK set of ncp-se, the contact point of Sweden
/// @param treatmentClientSecretHash the BCrypt hash of the secret of the client the treatment app signs doctors in as,
///                                which the identity provider imports
/// @param citizenPortalClientSecret the secret of the client the citizen portal signs patients in and looks up the
///                                access logs as
/// @param citizenPortalClientSecretHash its BCrypt hash, which the identity provider imports
/// @param database                the settings of the database the apps share, reached in the virtual network
/// @param disclosures             how the disclosures go from the API to the portal: `http`, or `kafka` by Event Hubs
/// @param apiClientKey            the private key of the client the API delivers the disclosures to the portal as, over
///                                HTTP, or null if they go by Event Hubs
/// @param apiJwks                 the public JWK set of that client, which it is registered with, or null
/// @param deployerIp              the address of the deploying machine, the only one let through to the function apps
///                                provisioning the database and running the migrate admin processes, or null to look
///                                it up
/// @param alertEmails             who is notified of the alerts on events
/// @param alertFrequency          minutes between the evaluations of the alerts, or null for the default
internal data class Settings(
  val images: Images,
  val signingKeys: Output<String>,
  val bootstrapClientSecret: Output<String>,
  val eidClientSecret: Output<String>,
  val eidSigningKey: Output<String>,
  val treatmentClientSecret: Output<String>,
  val treatmentClientSecretHash: String,
  val citizenPortalClientSecret: Output<String>,
  val citizenPortalClientSecretHash: String,
  val ncpClientKey: Output<String>,
  val ncpJwks: String,
  val professionalOrganisation: String,
  val apiInstanceMemory: Int,
  val database: SqlDatabaseArgs,
  val disclosures: String,
  val apiClientKey: Output<String>?,
  val apiJwks: String?,
  val deployerIp: String?,
  val alertEmails: List<String>,
  val alertFrequency: Int?,
) {

  /// The value of a setting the stack needs, which fails if it isn't set
  fun <T> required(value: T?, key: String): T =
    value ?: throw IllegalArgumentException("The stack setting $key is required with disclosures $disclosures")

  data class Images(val api: String, val sources: String, val portal: String, val treatment: String, val identityProvider: String)

  companion object {

    /// The image of the identity provider that the release of the backend project of `backend.version` published, as
    /// in `compose.yaml` and `Pulumi.yaml`, pinned by the digest of its index, as a tag can be pushed again
    private const val IDENTITY_PROVIDER_IMAGE =
      "ghcr.io/the-backend-project/identity-provider-api:0.6.3@sha256:a71dec6fe3e5d631524f1a2d756873f21af0c3859d6e57ab37097b7ee0d85529"

    /// The settings of the stack, with the defaults of `Pulumi.yaml` for those it doesn't have. The images of the four
    /// processes are those of the release in `release`, or of the latest one, published to the registry `registry` by
    /// `release.yml`, pinned by digest, but for those the stack sets, as deploy-azure's `Release` finds them. The
    /// identity provider isn't one of the release's packages, and is read as a setting of its own.
    ///
    /// @param virtualNetworkId the resource id of the virtual network the database gets its private endpoint in
    fun of(ctx: Context, virtualNetworkId: Output<String>): Settings {
      val config = ctx.config()
      val disclosures = config.get("disclosures").orElse("http")
      require(disclosures == "http" || disclosures == "kafka") { "The stack setting disclosures is http or kafka, not $disclosures" }
      val release = Release.of(ctx)
        .image("apiImage", "ncpeh-api")
        .image("sourcesImage", "ncpeh-sources")
        .image("portalImage", "ncpeh-portal")
        .image("treatmentImage", "ncpeh-treatment")
        .resolve()
      val images = Images(
        api = release.get("apiImage"),
        sources = release.get("sourcesImage"),
        portal = release.get("portalImage"),
        treatment = release.get("treatmentImage"),
        identityProvider = config.get("identityProviderImage").filter { it.isNotBlank() }.orElse(IDENTITY_PROVIDER_IMAGE),
      )
      return of(config, images, disclosures, virtualNetworkId)
    }

    private fun of(config: Config, images: Images, disclosures: String, virtualNetworkId: Output<String>) = Settings(
      images = images,
      signingKeys = config.requireSecret("signingKeys"),
      bootstrapClientSecret = config.requireSecret("bootstrapClientSecret"),
      eidClientSecret = config.requireSecret("eidClientSecret"),
      eidSigningKey = config.requireSecret("eidSigningKey"),
      treatmentClientSecret = config.requireSecret("treatmentClientSecret"),
      treatmentClientSecretHash = config.require("treatmentClientSecretHash"),
      citizenPortalClientSecret = config.requireSecret("citizenPortalClientSecret"),
      citizenPortalClientSecretHash = config.require("citizenPortalClientSecretHash"),
      ncpClientKey = config.requireSecret("ncpClientKey"),
      ncpJwks = config.require("ncpJwks"),
      professionalOrganisation = config.get("professionalOrganisation").orElse("Karolinska University Hospital (demo)"),
      apiInstanceMemory = config.getInteger("apiInstanceMemory").orElse(4096),
      database = database(config, virtualNetworkId),
      disclosures = disclosures,
      // Only the API's client delivering the disclosures over HTTP needs them
      apiClientKey = if (disclosures == "http") config.requireSecret("apiClientKey") else null,
      apiJwks = if (disclosures == "http") config.require("apiJwks") else null,
      deployerIp = config.get("deployerIp").filter { it.isNotBlank() }.orElse(null),
      alertEmails = config.getObject("alertEmails", TypeShape.list(String::class.java)).orElse(listOf()),
      alertFrequency = config.getInteger("alertFrequency").orElse(null),
    )

    /// The settings of the database the stack configuration has, with deploy-azure's defaults for the others, but for
    /// the free offer, which the database uses unless the configuration says otherwise, and the virtual network, which
    /// it is reached in at a private endpoint
    private fun database(config: Config, virtualNetworkId: Output<String>): SqlDatabaseArgs {
      val database = sqlDatabaseArgs().virtualNetworkId(virtualNetworkId)
      config.getInteger("databaseAutoPauseDelay").ifPresent { database.autoPauseDelay(it) }
      database.useFreeLimit(config.getBoolean("databaseUseFreeLimit").orElse(true))
      config.getInteger("databaseMaxSize").ifPresent { database.maxSize(it) }
      return database.build()
    }
  }
}
