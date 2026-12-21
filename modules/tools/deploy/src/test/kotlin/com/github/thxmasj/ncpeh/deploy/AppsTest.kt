package com.github.thxmasj.ncpeh.deploy

import com.github.thxmasj.backend.deploy.EventHubsAccess
import com.github.thxmasj.backend.deploy.FunctionsAppArgs
import com.github.thxmasj.backend.deploy.FunctionsAppArgs.Scale.scale
import com.github.thxmasj.backend.deploy.FunctionsAppName
import com.github.thxmasj.backend.deploy.SqlDatabaseArgs.sqlDatabaseArgs
import com.google.gson.JsonParser
import com.pulumi.core.Output
import com.pulumi.resources.ComponentResourceOptions
import com.pulumi.test.Mocks
import com.pulumi.test.PulumiTest
import java.util.Optional
import java.util.concurrent.CompletableFuture
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/// What each app is given, with the URLs of the others, under Pulumi's mocks, which give every name the suffix
/// `k3x9q0ab` and every authorization rule of Event Hubs the same keys, with the disclosures delivered over HTTP, as by
/// default, and published to Event Hubs. Nothing is deployed: `FunctionsApp`, which would run Docker and the Azure CLI,
/// isn't made.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AppsTest {

  private val namespace = "/subscriptions/0000/resourceGroups/ncpeh-events1234/providers/Microsoft.EventHub/namespaces/ncpeh-events5678"
  private val databaseId = "/subscriptions/0000/resourceGroups/ncpeh-db1234/providers/Microsoft.Sql/servers/ncpeh-db5678/databases/ncpeh-db9012"
  private val virtualNetworkId = "/subscriptions/0000/resourceGroups/ncpeh-network1234/providers/Microsoft.Network/virtualNetworks/ncpeh-network5678"
  private val connectionString = "Endpoint=sb://ncpeh-events5678.servicebus.windows.net/;SharedAccessKeyName=r;SharedAccessKey=k"
  private val settings = Settings(
    images = Settings.Images("api:amd64", "sources:amd64", "portal:amd64", "treatment:amd64", "idp:amd64"),
    signingKeys = Output.of("""{"keys":[]}"""),
    bootstrapClientSecret = Output.of("bootstrap-secret"),
    eidClientSecret = Output.of("eid-secret"),
    eidSigningKey = Output.of("eid-key"),
    treatmentClientSecret = Output.of("treatment-secret"),
    treatmentClientSecretHash = "\$2a\$10\$treatment",
    citizenPortalClientSecret = Output.of("portal-secret"),
    citizenPortalClientSecretHash = "\$2a\$10\$portal",
    ncpClientKey = Output.of("ncp-key"),
    ncpJwks = """{"keys":[]}""",
    professionalOrganisation = "Karolinska University Hospital (demo)",
    apiInstanceMemory = 4096,
    database = sqlDatabaseArgs().build(),
    disclosures = "http",
    apiClientKey = Output.of("api-key"),
    apiJwks = """{"keys":[{"kid":"api"}]}""",
    deployerIp = "192.0.2.1",
    alertEmails = listOf("ops@example.com"),
    alertFrequency = null,
  )

  /// The environment of each app, by the app's image, with its outputs and secrets resolved, of the disclosures
  /// published to Event Hubs, and of those delivered over HTTP
  private val environments = mutableMapOf<String, Map<String, String>>()
  private val httpEnvironments = mutableMapOf<String, Map<String, String>>()
  /// The database each app with a database is given, by the app's image
  private val shared = mutableMapOf<String, String>()
  /// The virtual network each app is given, by the app's image, of the disclosures published to Event Hubs, and of
  /// those delivered over HTTP
  private val networks = mutableMapOf<String, String>()
  private val httpNetworks = mutableMapOf<String, String>()
  private val args = mutableMapOf<String, FunctionsAppArgs>()
  private val httpArgs = mutableMapOf<String, FunctionsAppArgs>()

  private fun url(app: String) = "https://$app-k3x9q0ab.azurewebsites.net"

  @BeforeAll
  fun setUp() {
    val mocks = object : Mocks {
      override fun newResourceAsync(args: Mocks.ResourceArgs): CompletableFuture<Mocks.ResourceResult> {
        val outputs = HashMap(args.inputs)
        if (args.type == "random:index/randomString:RandomString")
          outputs["result"] = "k3x9q0ab"
        outputs.putIfAbsent("name", args.name)
        return CompletableFuture.completedFuture(Mocks.ResourceResult.of(Optional.of(args.name + "-id"), outputs))
      }

      override fun callAsync(args: Mocks.CallArgs): CompletableFuture<Map<String, Any>> =
        CompletableFuture.completedFuture(mapOf("primaryConnectionString" to connectionString))
    }
    PulumiTest.withMocks(mocks).runTest { _ ->
      val name = { app: String -> FunctionsAppName(app, ComponentResourceOptions.Empty).url() }
      val urls = Apps.Urls(name("ncpeh-idp"), name("ncpeh-sources"), name("ncpeh-api"), name("ncpeh-treatment"), name("ncpeh-portal"))
      val kafka = Apps(
        urls,
        settings.copy(disclosures = "kafka", apiClientKey = null, apiJwks = null),
        Output.of(databaseId),
        Output.of(virtualNetworkId),
        Apps.Disclosures.Kafka(
          EventHubsAccess("ncpeh-api", Output.of(namespace), ComponentResourceOptions.Empty),
          EventHubsAccess("ncpeh-portal", Output.of(namespace), ComponentResourceOptions.Empty),
        ),
      )
      val http = Apps(urls, settings, Output.of(databaseId), Output.of(virtualNetworkId), Apps.Disclosures.Http)
      for (app in listOf(kafka.sources, kafka.identityProvider, kafka.api, kafka.treatment, kafka.portal)) {
        args[app.image()] = app
        app.database()?.let { db -> db.databaseId().applyValue { shared[app.image()] = it; null } }
        app.virtualNetworkId()?.applyValue { networks[app.image()] = it; null }
        resolve(app, environments)
      }
      for (app in listOf(http.sources, http.identityProvider, http.api, http.treatment, http.portal)) {
        httpArgs[app.image()] = app
        app.virtualNetworkId()?.applyValue { httpNetworks[app.image()] = it; null }
        resolve(app, httpEnvironments)
      }
    }.throwOnError()
  }

  /// The environment of the app, with its outputs and secrets, once they are resolved
  private fun resolve(app: FunctionsAppArgs, into: MutableMap<String, Map<String, String>>) {
    val environment = app.environment()
    val outputs = environment.outputs().entries.toList()
    Output.tuple(Output.all(outputs.map { it.value }), environment.secrets()).applyValue { t ->
      into[app.image()] = environment.variables() + outputs.map { it.key }.zip(t.t1!!).toMap() + t.t2!!
      null
    }
  }

  @AfterAll
  fun cleanUp() {
    PulumiTest.cleanup()
  }

  @Test
  fun `the stubs have no database, scale as deploy-azure's default, and are the eID's issuer`() {
    val sources = args.getValue("sources:amd64")
    assertThat(sources.database()).isNull()
    // The eID keeps nothing, so it isn't held to one instance
    assertThat(sources.scale()).isEqualTo(scale().build())
    assertThat(environments["sources:amd64"]).isEqualTo(mapOf(
      "EID_ISSUER" to "${url("ncpeh-sources")}/eid",
      "EID_CLIENT_ID" to "idp",
      "EID_CLIENT_SECRET" to "eid-secret",
      "EID_SIGNING_KEY" to "eid-key",
    ))
  }

  @Test
  fun `the identity provider signs in with the eID, and imports the treatment app with its redirect URI`() {
    val idp = args.getValue("idp:amd64")
    assertThat(idp.database()!!.role()).isEqualTo("IdentityProvider")
    assertThat(idp.environment().urlVariables()).containsExactly("ISSUER")
    assertThat(idp.environment().secrets()).isNotNull()
    val environment = environments.getValue("idp:amd64")
    assertThat(environment).containsAllEntriesOf(mapOf(
      "UPSTREAM_ISSUER" to "${url("ncpeh-sources")}/eid",
      "UPSTREAM_CLIENT_ID" to "idp",
      "UPSTREAM_CLIENT_SECRET" to "eid-secret",
      "BOOTSTRAP_CLIENT_ID" to "admin",
      "BOOTSTRAP_CLIENT_SECRET" to "bootstrap-secret",
      "SIGNING_KEYS" to """{"keys":[]}""",
    ))
    val clients = JsonParser.parseString(environment.getValue("CLIENTS")).asJsonArray
    val treatment = clients.map { it.asJsonObject }.single { it["client_id"].asString == "treatment" }
    assertThat(treatment["secret_hash"].asString).isEqualTo("\$2a\$10\$treatment")
    assertThat(treatment["redirect_uris"].asJsonArray.single().asString).isEqualTo("${url("ncpeh-treatment")}/callback")
    assertThat(treatment["grant_types"].asJsonArray.single().asString).isEqualTo("authorization_code")
    val portal = clients.map { it.asJsonObject }.single { it["client_id"].asString == "citizen-portal" }
    assertThat(portal["scope"].asString).isEqualTo("access-log")
    assertThat(portal["grant_types"].asJsonArray.map { it.asString }).containsExactly("client_credentials", "authorization_code")
    assertThat(portal["redirect_uris"].asJsonArray.single().asString).isEqualTo("${url("ncpeh-portal")}/callback")
  }

  @Test
  fun `the secrets of the identity provider aren't given to its migrate admin process`() {
    // Only the secrets are left out of the migration, so the outputs and variables must not hold any
    val idp = args.getValue("idp:amd64").environment()
    assertThat(idp.outputs().keys + idp.variables().keys)
      .doesNotContain("SIGNING_KEYS", "BOOTSTRAP_CLIENT_SECRET", "UPSTREAM_CLIENT_SECRET", "BOOTSTRAP_CLIENT_ID")
  }

  @Test
  fun `the API knows the identity provider and the national services, and publishes to Event Hubs`() {
    val api = args.getValue("api:amd64")
    assertThat(api.database()!!.role()).isEqualTo("NcpehApi")
    assertThat(api.database()!!.deployerIp()).isEqualTo("192.0.2.1")
    assertThat(api.scale().instanceMemory()).isEqualTo(4096)
    assertThat(api.environment().urlVariables()).containsExactly("API_URL")
    assertThat(environments["api:amd64"]).isEqualTo(mapOf(
      "TOKEN_ISSUER" to url("ncpeh-idp"),
      "REGISTER_URL" to "${url("ncpeh-sources")}/register/Patient",
      "RECORD_URL" to "${url("ncpeh-sources")}/record/critical-information",
      "MEDICATIONS_URL" to "${url("ncpeh-sources")}/medications/MedicationStatement",
      "KAFKA_TOPIC" to "ncpeh.disclosures",
      "KAFKA_BOOTSTRAP_SERVERS" to "ncpeh-events5678.servicebus.windows.net:9093",
      "KAFKA_SECURITY_PROTOCOL" to "SASL_SSL",
      "KAFKA_SASL_MECHANISM" to "PLAIN",
      "KAFKA_SASL_JAAS_CONFIG" to "org.apache.kafka.common.security.plain.PlainLoginModule required " +
        "username=\"\$ConnectionString\" password=\"$connectionString\";",
    ))
  }

  @Test
  fun `the treatment app signs doctors in at the identity provider and asks the API as ncp-se`() {
    val treatment = args.getValue("treatment:amd64")
    assertThat(treatment.database()!!.role()).isEqualTo("NcpehTreatment")
    assertThat(treatment.environment().urlVariables()).containsExactly("URL")
    assertThat(environments["treatment:amd64"]).isEqualTo(mapOf(
      "ISSUER" to url("ncpeh-idp"),
      "NCPEH_URL" to url("ncpeh-api"),
      "CLIENT_ID" to "treatment",
      "CLIENT_SECRET" to "treatment-secret",
      "NCP_CLIENT_ID" to "ncp-se",
      "NCP_CLIENT_KEY" to "ncp-key",
      "PROFESSIONAL_ORGANISATION" to "Karolinska University Hospital (demo)",
    ))
  }

  @Test
  fun `the Functions host delivers the disclosures to the portal with the trigger of its function`() {
    val portal = args.getValue("portal:amd64")
    assertThat(portal.database()!!.role()).isEqualTo("NcpehPortal")
    assertThat(environments.getValue("portal:amd64")).containsAllEntriesOf(mapOf(
      "TOKEN_ISSUER" to url("ncpeh-idp"),
      "KAFKA_TOPIC" to "ncpeh.disclosures",
      "DISCLOSURES_FUNCTION" to "disclosures",
      "EVENTHUBS_KAFKA_BROKERS" to "ncpeh-events5678.servicebus.windows.net:9093",
      "EVENTHUBS_CONNECTION_STRING" to connectionString,
    ))
    // No Kafka client of its own, which would need the bootstrap servers
    assertThat(environments.getValue("portal:amd64")).doesNotContainKey("KAFKA_BOOTSTRAP_SERVERS")
    val function = portal.functions().definitions().single()
    assertThat(function.name()).isEqualTo("disclosures")
    val trigger = JsonParser.parseString(function.functionJson()).asJsonObject["bindings"].asJsonArray.single().asJsonObject
    assertThat(trigger["topic"].asString).isEqualTo("ncpeh.disclosures")
    assertThat(trigger["consumerGroup"].asString).isEqualTo("ncpeh-portal")
    assertThat(trigger["dataType"].asString).isEqualTo("string")
    assertThat(portal.functions().hostExtensions()).containsKey("kafka")
  }

  @Test
  fun `over HTTP, the API delivers the disclosures to the portal as its own client, and neither has Kafka`() {
    assertThat(httpEnvironments["api:amd64"]).isEqualTo(mapOf(
      "TOKEN_ISSUER" to url("ncpeh-idp"),
      "REGISTER_URL" to "${url("ncpeh-sources")}/register/Patient",
      "RECORD_URL" to "${url("ncpeh-sources")}/record/critical-information",
      "MEDICATIONS_URL" to "${url("ncpeh-sources")}/medications/MedicationStatement",
      "PORTAL_URL" to url("ncpeh-portal"),
      "CLIENT_ID" to "ncpeh-api",
      "CLIENT_KEY" to "api-key",
    ))
    assertThat(httpEnvironments["portal:amd64"]).isEqualTo(mapOf(
      "TOKEN_ISSUER" to url("ncpeh-idp"),
      "CLIENT_ID" to "citizen-portal",
      "CLIENT_SECRET" to "portal-secret",
    ))
    assertThat(httpArgs.getValue("portal:amd64").environment().urlVariables()).containsExactly("URL")
    assertThat(httpArgs.getValue("portal:amd64").functions().definitions()).isEmpty()
    assertThat(httpArgs.getValue("api:amd64").database()!!.schema()).isEqualTo("ncpeh")
  }

  @Test
  fun `the apps with a database share one database, each in a schema and role of its own`() {
    val databases = listOf("idp:amd64", "api:amd64", "treatment:amd64", "portal:amd64")
      .associateWith { args.getValue(it).database()!! }
    assertThat(databases.mapValues { it.value.schema() to it.value.role() }).isEqualTo(mapOf(
      "idp:amd64" to ("identity_provider" to "IdentityProvider"),
      "api:amd64" to ("ncpeh" to "NcpehApi"),
      "treatment:amd64" to ("ncpeh_treatment" to "NcpehTreatment"),
      "portal:amd64" to ("ncpeh_portal" to "NcpehPortal"),
    ))
    assertThat(shared.keys).containsExactlyInAnyOrderElementsOf(databases.keys)
    assertThat(shared.values).allSatisfy { assertThat(it).isEqualTo(databaseId) }
  }

  @Test
  fun `every app, the stubs included, is integrated with the virtual network`() {
    val apps = listOf("sources:amd64", "idp:amd64", "api:amd64", "treatment:amd64", "portal:amd64")
    assertThat(networks).isEqualTo(apps.associateWith { virtualNetworkId })
    assertThat(httpNetworks).isEqualTo(apps.associateWith { virtualNetworkId })
  }

  @Test
  fun `every app is alerted to the same addresses`() {
    assertThat((args.values + httpArgs.values).map { it.alerts().emails() }).allSatisfy { assertThat(it).containsExactly("ops@example.com") }
  }
}
