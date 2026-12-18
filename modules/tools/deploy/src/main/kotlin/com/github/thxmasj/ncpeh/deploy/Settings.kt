package com.github.thxmasj.ncpeh.deploy

import com.github.thxmasj.backend.deploy.SqlDatabaseArgs
import com.github.thxmasj.backend.deploy.SqlDatabaseArgs.sqlDatabaseArgs
import com.pulumi.Config
import com.pulumi.core.Output
import com.pulumi.core.TypeShape

/// The settings of the stack configuration, described in `Pulumi.yaml`
///
/// @param images                  the images of the apps, for `linux/amd64`: local, or in a registry, which the deployment
///                                pulls them from
/// @param ncpJwks                 the public JWK set of ncp-se, the contact point of Sweden
/// @param treatmentClientSecretHash the BCrypt hash of the secret of the client the treatment app signs doctors in as,
///                                which the identity provider imports
/// @param citizenPortalClientSecretHash the BCrypt hash of the secret of the client which looks up the access logs
/// @param database                the settings of the database the apps share
/// @param deployerIp              the address of the deploying machine, or null to look it up
/// @param alertEmails             who is notified of the alerts on events
/// @param alertFrequency          minutes between the evaluations of the alerts, or null for the default
internal data class Settings(
  val images: Images,
  val signingKeys: Output<String>,
  val bootstrapClientSecret: Output<String>,
  val eidClientSecret: Output<String>,
  val treatmentClientSecret: Output<String>,
  val treatmentClientSecretHash: String,
  val citizenPortalClientSecretHash: String,
  val ncpClientKey: Output<String>,
  val ncpJwks: String,
  val professionalOrganisation: String,
  val apiInstanceMemory: Int,
  val database: SqlDatabaseArgs,
  val deployerIp: String?,
  val alertEmails: List<String>,
  val alertFrequency: Int?,
) {

  data class Images(val api: String, val sources: String, val portal: String, val treatment: String, val identityProvider: String)

  companion object {

    /// The settings of the stack, with the defaults of `Pulumi.yaml` for those it doesn't have
    fun of(config: Config) = Settings(
      images = Images(
        api = config.get("apiImage").orElse("ncpeh-api:amd64"),
        sources = config.get("sourcesImage").orElse("ncpeh-sources:amd64"),
        portal = config.get("portalImage").orElse("ncpeh-portal:amd64"),
        treatment = config.get("treatmentImage").orElse("ncpeh-treatment:amd64"),
        identityProvider = config.get("identityProviderImage").orElse("ncpeh-identity-provider:amd64"),
      ),
      signingKeys = config.requireSecret("signingKeys"),
      bootstrapClientSecret = config.requireSecret("bootstrapClientSecret"),
      eidClientSecret = config.requireSecret("eidClientSecret"),
      treatmentClientSecret = config.requireSecret("treatmentClientSecret"),
      treatmentClientSecretHash = config.require("treatmentClientSecretHash"),
      citizenPortalClientSecretHash = config.require("citizenPortalClientSecretHash"),
      ncpClientKey = config.requireSecret("ncpClientKey"),
      ncpJwks = config.require("ncpJwks"),
      professionalOrganisation = config.get("professionalOrganisation").orElse("Karolinska University Hospital (demo)"),
      apiInstanceMemory = config.getInteger("apiInstanceMemory").orElse(4096),
      database = database(config),
      deployerIp = config.get("deployerIp").filter { it.isNotBlank() }.orElse(null),
      alertEmails = config.getObject("alertEmails", TypeShape.list(String::class.java)).orElse(listOf()),
      alertFrequency = config.getInteger("alertFrequency").orElse(null),
    )

    /// The settings of the database the stack configuration has, with deploy-azure's defaults for the others, but for
    /// the free offer, which the database uses unless the configuration says otherwise
    private fun database(config: Config): SqlDatabaseArgs {
      val database = sqlDatabaseArgs()
      config.getInteger("databaseAutoPauseDelay").ifPresent { database.autoPauseDelay(it) }
      database.useFreeLimit(config.getBoolean("databaseUseFreeLimit").orElse(true))
      config.getInteger("databaseMaxSize").ifPresent { database.maxSize(it) }
      return database.build()
    }
  }
}
