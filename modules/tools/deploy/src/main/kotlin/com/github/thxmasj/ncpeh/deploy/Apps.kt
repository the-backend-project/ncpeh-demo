package com.github.thxmasj.ncpeh.deploy

import com.github.thxmasj.backend.deploy.EventHubsAccess
import com.github.thxmasj.backend.deploy.FunctionsAppArgs
import com.github.thxmasj.backend.deploy.FunctionsAppArgs.Alerts.alerts
import com.github.thxmasj.backend.deploy.FunctionsAppArgs.Database.database
import com.github.thxmasj.backend.deploy.FunctionsAppArgs.Environment.environment
import com.github.thxmasj.backend.deploy.FunctionsAppArgs.Functions.functions
import com.github.thxmasj.backend.deploy.FunctionsAppArgs.Scale.scale
import com.github.thxmasj.backend.deploy.FunctionsAppArgs.functionsAppArgs
import com.github.thxmasj.backend.deploy.KafkaTrigger
import com.google.gson.GsonBuilder
import com.pulumi.core.Output

/// What each app of the demo is given: its image, its schema of the shared database, its environment, with the URLs of
/// the apps it talks to, and its functions, as compose.yaml gives them locally. The apps are deployed in the order of
/// the properties, as each fetches from those before it when it starts. Each is integrated with the virtual network,
/// the stubs too, so that they all send their outbound traffic the same way, and those with a database reach it there.
///
/// @param urls       the URLs of the apps, known before they are deployed
/// @param databaseId the resource id of the database the apps with a database share, each in a schema of its own
/// @param virtualNetworkId the resource id of the virtual network the function apps, and those provisioning the
///                   database and running the migrate admin processes, are integrated with, in which the database has
///                   its private endpoint
/// @param disclosures how the disclosures go from the API to the portal
internal class Apps(
  urls: Urls,
  settings: Settings,
  databaseId: Output<String>,
  virtualNetworkId: Output<String>,
  disclosures: Disclosures,
) {

  /// How the disclosures go from the API to the portal
  sealed interface Disclosures {

    /// Delivered by the API to the portal over HTTP, with access tokens it gets as the client [API_CLIENT_ID] with its
    /// key, which costs nothing when unused
    data object Http : Disclosures

    /// Published by the API to an Event Hubs namespace with the Kafka outbox, which the Functions host of the portal
    /// consumes with a Kafka trigger, as the demo does with Kafka locally, at the fixed price of the namespace
    ///
    /// @param api    the access of the API to the namespace, which it publishes the disclosures to
    /// @param portal the access of the portal to the namespace, whose Kafka trigger consumes the disclosures
    data class Kafka(val api: EventHubsAccess, val portal: EventHubsAccess) : Disclosures
  }

  /// The URLs of the apps, `https://` and the host name, without a slash at the end
  data class Urls(
    val identityProvider: Output<String>,
    val sources: Output<String>,
    val api: Output<String>,
    val treatment: Output<String>,
    val portal: Output<String>,
  )

  /// The stubs of the national services, and of the eID of the doctors and the citizens, which keep nothing, so that
  /// any instance can redeem a code another issued: the eID's codes are encrypted with a key derived from its client's
  /// secret, and its ID tokens signed with the key every instance is given.
  val sources: FunctionsAppArgs = functionsAppArgs(settings.images.sources)
    .environment(environment()
      .variables(mapOf("EID_CLIENT_ID" to "idp"))
      .outputs(mapOf("EID_ISSUER" to urls.sources.applyValue { "$it/eid" }))
      .secrets(secrets("EID_CLIENT_SECRET" to settings.eidClientSecret, "EID_SIGNING_KEY" to settings.eidSigningKey)))
    .alerts(alerts(settings))
    .virtualNetworkId(virtualNetworkId)
    .build()

  /// The identity provider of the backend project, which signs doctors and patients in with the eID stub and imports
  /// the clients of the treatment app and the citizen portal. The bootstrap client registers ncp-se once it is
  /// deployed.
  val identityProvider: FunctionsAppArgs = functionsAppArgs(settings.images.identityProvider)
    .database(database("identity_provider", "IdentityProvider", databaseId, settings))
    .environment(environment()
      .variables(mapOf("UPSTREAM_CLIENT_ID" to "idp"))
      .urlVariables(listOf("ISSUER"))
      .outputs(mapOf(
        "UPSTREAM_ISSUER" to urls.sources.applyValue { "$it/eid" },
        "CLIENTS" to urls.treatment.apply { treatment -> urls.portal.applyValue { portal -> clients(treatment, portal, settings) } },
      ))
      // The bootstrap client id is no secret, but the identity provider requires both or none, also when it migrates,
      // which isn't given the secrets
      .secrets(secrets(
        "SIGNING_KEYS" to settings.signingKeys,
        "BOOTSTRAP_CLIENT_ID" to Output.of(BOOTSTRAP_CLIENT_ID),
        "BOOTSTRAP_CLIENT_SECRET" to settings.bootstrapClientSecret,
        "UPSTREAM_CLIENT_SECRET" to settings.eidClientSecret,
      )))
    .alerts(alerts(settings))
    .virtualNetworkId(virtualNetworkId)
    .build()

  /// The API of the contact point, which delivers the disclosures to the portal over HTTP, or publishes them to Event
  /// Hubs with the Kafka outbox. Loading the validator allocates heavily, and an instance has more processors with more
  /// memory.
  val api: FunctionsAppArgs = functionsAppArgs(settings.images.api)
    .database(database("ncpeh", "NcpehApi", databaseId, settings))
    .environment(environment()
      .variables(when (disclosures) {
        Disclosures.Http -> mapOf("CLIENT_ID" to API_CLIENT_ID)
        is Disclosures.Kafka -> mapOf(
          "KAFKA_TOPIC" to TOPIC,
          "KAFKA_SECURITY_PROTOCOL" to "SASL_SSL",
          "KAFKA_SASL_MECHANISM" to "PLAIN",
        )
      })
      .urlVariables(listOf("API_URL"))
      .outputs(mapOf(
        "TOKEN_ISSUER" to urls.identityProvider,
        "REGISTER_URL" to urls.sources.applyValue { "$it/register/Patient" },
        "RECORD_URL" to urls.sources.applyValue { "$it/record/critical-information" },
        "MEDICATIONS_URL" to urls.sources.applyValue { "$it/medications/MedicationStatement" },
      ) + when (disclosures) {
        Disclosures.Http -> mapOf("PORTAL_URL" to urls.portal)
        is Disclosures.Kafka -> mapOf("KAFKA_BOOTSTRAP_SERVERS" to disclosures.api.bootstrapServers())
      })
      .secrets(when (disclosures) {
        Disclosures.Http -> secrets("CLIENT_KEY" to settings.required(settings.apiClientKey, "apiClientKey"))
        is Disclosures.Kafka -> secrets("KAFKA_SASL_JAAS_CONFIG" to disclosures.api.saslJaasConfig())
      }))
    .scale(scale().instanceMemory(settings.apiInstanceMemory))
    .alerts(alerts(settings))
    .virtualNetworkId(virtualNetworkId)
    .build()

  /// The application of the country of treatment, which signs doctors in at the identity provider, and asks the API
  /// for summaries as ncp-se
  val treatment: FunctionsAppArgs = functionsAppArgs(settings.images.treatment)
    .database(database("ncpeh_treatment", "NcpehTreatment", databaseId, settings))
    .environment(environment()
      .variables(mapOf(
        "CLIENT_ID" to "treatment",
        "NCP_CLIENT_ID" to "ncp-se",
        "PROFESSIONAL_ORGANISATION" to settings.professionalOrganisation,
      ))
      .urlVariables(listOf("URL"))
      .outputs(mapOf("ISSUER" to urls.identityProvider, "NCPEH_URL" to urls.api))
      .secrets(secrets(
        "CLIENT_SECRET" to settings.treatmentClientSecret,
        "NCP_CLIENT_KEY" to settings.ncpClientKey,
      )))
    .alerts(alerts(settings))
    .virtualNetworkId(virtualNetworkId)
    .build()

  /// The access log of the citizen portal, where patients sign in at the identity provider as the client
  /// `citizen-portal`, which the API delivers the disclosures to over HTTP, or to which the Functions host delivers
  /// them with the Kafka trigger of the function [DISCLOSURES_FUNCTION]
  val portal: FunctionsAppArgs = when (disclosures) {
    Disclosures.Http -> functionsAppArgs(settings.images.portal)
      .database(database("ncpeh_portal", "NcpehPortal", databaseId, settings))
      .environment(environment()
        .variables(mapOf("CLIENT_ID" to PORTAL_CLIENT_ID))
        .urlVariables(listOf("URL"))
        .outputs(mapOf("TOKEN_ISSUER" to urls.identityProvider))
        .secrets(secrets("CLIENT_SECRET" to settings.citizenPortalClientSecret)))
    is Disclosures.Kafka -> functionsAppArgs(settings.images.portal)
      .database(database("ncpeh_portal", "NcpehPortal", databaseId, settings))
      .environment(environment()
        .variables(mapOf("CLIENT_ID" to PORTAL_CLIENT_ID, "KAFKA_TOPIC" to TOPIC, "DISCLOSURES_FUNCTION" to DISCLOSURES_FUNCTION))
        .urlVariables(listOf("URL"))
        .outputs(mapOf("TOKEN_ISSUER" to urls.identityProvider))
        .secrets(settings.citizenPortalClientSecret.apply { secret ->
          disclosures.portal.triggerEnvironment().applyValue { it + ("CLIENT_SECRET" to secret) }
        }))
      .functions(functions()
        .definitions(listOf(KafkaTrigger(DISCLOSURES_FUNCTION, TOPIC, "ncpeh-portal").definition()))
        .hostExtensions(KafkaTrigger.HOST_EXTENSIONS))
  }
    .alerts(alerts(settings))
    .virtualNetworkId(virtualNetworkId)
    .build()

  companion object {
    /// The topic of the disclosures, an event hub of the namespace
    const val TOPIC = "ncpeh.disclosures"
    /// The function whose Kafka trigger delivers the disclosures to the portal
    const val DISCLOSURES_FUNCTION = "disclosures"
    /// The client of the identity provider which registers the others
    const val BOOTSTRAP_CLIENT_ID = "admin"
    /// The client the API gets the access tokens it delivers the disclosures to the portal with as, which
    /// compose/register-clients.sh registers with its public keys
    const val API_CLIENT_ID = "ncpeh-api"
    /// The client of the citizen portal, which signs patients in and looks up the access logs
    const val PORTAL_CLIENT_ID = "citizen-portal"

    /// The clients the identity provider imports: the treatment app, which signs doctors in, and the citizen portal,
    /// which signs patients in and looks up the access logs, as in compose.yaml
    fun clients(treatmentUrl: String, portalUrl: String, settings: Settings): String = GsonBuilder().disableHtmlEscaping().create().toJson(listOf(
      mapOf(
        "client_id" to "treatment",
        "secret_hash" to settings.treatmentClientSecretHash,
        "grant_types" to listOf("authorization_code"),
        "redirect_uris" to listOf("$treatmentUrl/callback"),
      ),
      mapOf(
        "client_id" to PORTAL_CLIENT_ID,
        "secret_hash" to settings.citizenPortalClientSecretHash,
        "scope" to "access-log",
        "grant_types" to listOf("client_credentials", "authorization_code"),
        "redirect_uris" to listOf("$portalUrl/callback"),
      ),
    ))

    /// The app's schema of the shared database, and the role the migrate admin process grants access to it, as in
    /// compose.yaml. The schema is the one the app uses when none is given.
    private fun database(
      schema: String,
      role: String,
      databaseId: Output<String>,
      settings: Settings,
    ): FunctionsAppArgs.Database.Builder {
      val database = database(schema, role, databaseId)
      settings.deployerIp?.let { database.deployerIp(it) }
      return database
    }

    private fun alerts(settings: Settings): FunctionsAppArgs.Alerts.Builder {
      val alerts = alerts().emails(settings.alertEmails)
      settings.alertFrequency?.let { alerts.frequency(it) }
      return alerts
    }

    /// The secrets as the environment variables of an app
    private fun secrets(vararg secrets: Pair<String, Output<String>>): Output<Map<String, String>> =
      Output.all(secrets.map { it.second }).applyValue { values -> secrets.map { it.first }.zip(values).toMap() }
  }
}
