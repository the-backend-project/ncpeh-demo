package com.github.thxmasj.ncpeh.deploy

import com.github.thxmasj.backend.deploy.ContainerRegistry
import com.github.thxmasj.backend.deploy.EventHubs
import com.github.thxmasj.backend.deploy.EventHubsAccess
import com.github.thxmasj.backend.deploy.FunctionsApp
import com.github.thxmasj.backend.deploy.FunctionsAppName
import com.github.thxmasj.backend.deploy.SqlDatabase
import com.pulumi.Context
import com.pulumi.Pulumi
import com.pulumi.command.local.Command
import com.pulumi.command.local.CommandArgs
import com.pulumi.core.Output
import com.pulumi.resources.ComponentResourceOptions
import com.pulumi.resources.CustomResourceOptions
import com.pulumi.resources.Resource
import java.nio.file.Path
import kotlin.system.exitProcess
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder

/// The Pulumi program deploying ncpeh-demo to Azure Functions, configured by the stack configuration described in
/// `Pulumi.yaml`, which `bin/configure-azure.sh` sets up. Each process, and the identity provider of the backend
/// project, is a function app of its own, made with the `FunctionsApp` component of deploy-azure. The apps but the
/// stubs keep their state in one database, each in a schema of its own as in compose.yaml, and their migrate admin
/// processes are run from one container registry. The API delivers the disclosures to the portal over HTTP, or, with the
/// setting `disclosures` `kafka`, publishes them to an Event Hubs namespace, which speaks Kafka. [Apps] says what each
/// is given.
///
/// The names of the apps, and with them their URLs, are made first, so that the identity provider and the treatment
/// app can know each other's. An app that fetches from another when it starts, as the API, the portal and the
/// treatment app fetch the keys of the identity provider, and the identity provider the discovery document of the eID
/// stub, is deployed after it. Once the identity provider is deployed, `compose/register-clients.sh` registers ncp-se,
/// the contact point of Sweden, which the treatment app asks for summaries as, and, with HTTP, ncpeh-api, which the API
/// delivers the disclosures as.
///
/// Usage:
///
/// - Run by Pulumi, with no arguments, from `Pulumi.yaml`.
/// - `java -jar target/ncpeh-deploy.jar hash-secret` prints the BCrypt hash of the secret on standard input, which the
///   identity provider imports a client with. Used by `bin/configure-azure.sh`.
object Deploy {

  @JvmStatic
  fun main(args: Array<String>) {
    when (args.firstOrNull()) {
      null -> Pulumi.run(::stack)
      "hash-secret" -> println(BCryptPasswordEncoder().encode(readln()))
      else -> {
        System.err.println("Usage: ncpeh-deploy [hash-secret]")
        exitProcess(2)
      }
    }
  }

  private fun stack(ctx: Context) {
    val settings = Settings.of(ctx.config())

    val idpName = FunctionsAppName("ncpeh-idp", ComponentResourceOptions.Empty)
    val sourcesName = FunctionsAppName("ncpeh-sources", ComponentResourceOptions.Empty)
    val apiName = FunctionsAppName("ncpeh-api", ComponentResourceOptions.Empty)
    val treatmentName = FunctionsAppName("ncpeh-treatment", ComponentResourceOptions.Empty)
    val portalName = FunctionsAppName("ncpeh-portal", ComponentResourceOptions.Empty)
    val http = settings.disclosures == "http"

    val database = SqlDatabase("ncpeh-db", settings.database, ComponentResourceOptions.Empty)
    val registry = ContainerRegistry("ncpeh-registry", ComponentResourceOptions.Empty)
    val eventHubs = if (http) null else EventHubs("ncpeh-events", listOf(Apps.TOPIC), 1, ComponentResourceOptions.Empty)
    val apps = Apps(
      Apps.Urls(idpName.url(), sourcesName.url(), apiName.url(), treatmentName.url(), portalName.url()),
      settings,
      database.databaseId(),
      registry.registryId(),
      if (eventHubs == null)
        Apps.Disclosures.Http
      else
        Apps.Disclosures.Kafka(
          EventHubsAccess("ncpeh-api", eventHubs.namespaceId(), ComponentResourceOptions.Empty),
          EventHubsAccess("ncpeh-portal", eventHubs.namespaceId(), ComponentResourceOptions.Empty),
        ),
    )
    // The public keys of the clients registered: ncp-se, and the API's own, which it delivers the disclosures as
    val apiJwks = if (http) settings.required(settings.apiJwks, "apiJwks") else ""

    val sources = FunctionsApp(sourcesName, apps.sources, ComponentResourceOptions.Empty)
    val idp = FunctionsApp(idpName, apps.identityProvider, after(sources))
    val register = Command("ncpeh-register-ncp-se", CommandArgs.builder()
      .create("sh ${Path.of("../../../compose/register-clients.sh").toAbsolutePath().normalize()}")
      .environment(Output.tuple(idpName.url(), settings.bootstrapClientSecret).applyValue { t ->
        mapOf(
          "ISSUER" to t.t1,
          "BOOTSTRAP_CLIENT_ID" to Apps.BOOTSTRAP_CLIENT_ID,
          "BOOTSTRAP_CLIENT_SECRET" to t.t2,
          "NCP_JWKS" to settings.ncpJwks,
          "API_JWKS" to apiJwks,
          // A cold start of the identity provider, and of its database if it is paused, may take a minute or two
          "ATTEMPTS" to "300",
        )
      })
      // Registered again with new keys, which the identity provider refuses as the client ids are taken, which the
      // script tells
      .triggers(Output.of(listOf<Any>(settings.ncpJwks, apiJwks)))
      .build(), CustomResourceOptions.builder().dependsOn(idp).build())
    // After the API's client is registered, which it gets the tokens for the portal as
    val api = FunctionsApp(apiName, apps.api, after(idp, sources, register))
    val treatment = FunctionsApp(treatmentName, apps.treatment, after(idp, register))
    val portal = FunctionsApp(portalName, apps.portal, after(idp))

    ctx.export("identityProviderUrl", idp.url())
    ctx.export("sourcesUrl", sources.url())
    ctx.export("apiUrl", api.url())
    ctx.export("treatmentUrl", treatment.url())
    ctx.export("portalUrl", portal.url())
    eventHubs?.let { ctx.export("eventHubsNamespace", it.namespaceId()) }
    ctx.export("databaseId", database.databaseId())
    ctx.export("registryId", registry.registryId())
  }

  /// Deployed after the resources
  private fun after(vararg resources: Resource): ComponentResourceOptions =
    ComponentResourceOptions.builder().dependsOn(*resources).build()
}
