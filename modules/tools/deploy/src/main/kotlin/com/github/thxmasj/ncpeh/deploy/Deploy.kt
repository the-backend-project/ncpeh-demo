package com.github.thxmasj.ncpeh.deploy

import com.github.thxmasj.backend.deploy.DeploymentDiagram
import com.github.thxmasj.backend.deploy.EventHubs
import com.github.thxmasj.backend.deploy.EventHubsAccess
import com.github.thxmasj.backend.deploy.FunctionsApp
import com.github.thxmasj.backend.deploy.FunctionsAppName
import com.github.thxmasj.backend.deploy.SqlDatabase
import com.github.thxmasj.backend.deploy.VirtualNetwork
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
/// stubs keep their state in one database, each in a schema of its own as in compose.yaml, which function apps of their
/// own provision and migrate, with the migrate admin process. The function apps are all integrated with one virtual
/// network, in which the database has a private endpoint, and the server no public endpoint, so that nothing else
/// reaches it, the deploying machine neither. The API delivers the disclosures to
/// the portal over HTTP, or, with the setting `disclosures` `kafka`, publishes them to an Event Hubs namespace, which
/// speaks Kafka. [Apps] says what each is given. The images of the processes are those of a release, the latest or the
/// one in the setting `release`, found on ghcr.io and pinned by digest, unless the stack sets them (see [Settings.of]).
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
/// - `java -jar target/ncpeh-deploy.jar diagram <file> [<stack>]` draws the deployment diagram of the stack, or of the
///   stack selected, as SVG into the file, with the nodes outside Azure, under Pulumi's mocks. Run in the directory of
///   `Pulumi.yaml`, as it reads the stack's configuration with `pulumi config --show-secrets`, which needs the stack's
///   secrets provider. Used by `bin/draw-diagrams.sh`.
/// - `java -jar target/ncpeh-deploy.jar hash-secret` prints the BCrypt hash of the secret on standard input, which the
///   identity provider imports a client with. Used by `bin/configure-azure.sh`.
object Deploy {

  @JvmStatic
  fun main(args: Array<String>) {
    when (args.firstOrNull()) {
      null -> Pulumi.run(::stack)
      "diagram" if args.size in 2..3 -> {
        val diagram = diagram()
        (if (args.size == 3) diagram.stack(args[2]) else diagram).draw(Path.of(args[1]))
      }
      "hash-secret" -> println(BCryptPasswordEncoder().encode(readln()))
      else -> {
        System.err.println("Usage: ncpeh-deploy [diagram <file> [<stack>] | hash-secret]")
        exitProcess(2)
      }
    }
  }

  /// The deployment diagram of the program, with the nodes outside Azure
  internal fun diagram(): DeploymentDiagram = DeploymentDiagram.of(::stack).outside(OUTSIDE)

  private fun stack(ctx: Context) {
    val network = VirtualNetwork("ncpeh-network", ComponentResourceOptions.Empty)
    val settings = Settings.of(ctx, network.virtualNetworkId())

    val idpName = FunctionsAppName("ncpeh-idp", ComponentResourceOptions.Empty)
    val sourcesName = FunctionsAppName("ncpeh-sources", ComponentResourceOptions.Empty)
    val apiName = FunctionsAppName("ncpeh-api", ComponentResourceOptions.Empty)
    val treatmentName = FunctionsAppName("ncpeh-treatment", ComponentResourceOptions.Empty)
    val portalName = FunctionsAppName("ncpeh-portal", ComponentResourceOptions.Empty)
    val http = settings.disclosures == "http"

    val database = SqlDatabase("ncpeh-db", settings.database, ComponentResourceOptions.Empty)
    val eventHubs = if (http) null else EventHubs("ncpeh-events", listOf(Apps.TOPIC), 1, ComponentResourceOptions.Empty)
    val apps = Apps(
      Apps.Urls(idpName.url(), sourcesName.url(), apiName.url(), treatmentName.url(), portalName.url()),
      settings,
      database.databaseId(),
      network.virtualNetworkId(),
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
      // script tells, and with a new database, which the identity provider keeps its clients in
      .triggers(database.databaseId().applyValue { listOf<Any>(settings.ncpJwks, apiJwks, it) })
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
    ctx.export("virtualNetworkId", network.virtualNetworkId())
  }

  /// The nodes of the deployment diagram outside Azure, above it, ordered from left to right as the apps they call: the
  /// treatment app, the API and the portal, which patients sign in to. They reach the function apps by their aliases, as
  /// `ncpeh_api`. The deploying machine never reaches the database: it calls the function apps that provision it and run
  /// the migrate admin processes, which aren't drawn, so as not to crowd the diagram.
  private val OUTSIDE = """
    node "Browser of a health professional abroad" <<device>> as browser
    node "Contact point of another country" <<system>> as ncp
    node "Citizen portal of another country" <<system>> as citizen
    node "Browser of a patient" <<device>> as patient
    node "**Deploying machine**\n----\n<<artifact>> ncpeh-deploy, run by Pulumi\n<<artifact>> register-clients.sh" <<device>> as deployer
    browser -[hidden]right- ncp
    ncp -[hidden]right- citizen
    citizen -[hidden]right- patient
    browser --> ncpeh_treatment : HTTPS
    ncp --> ncpeh_api : HTTPS
    ncp --> ncpeh_idp : HTTPS
    citizen --> ncpeh_portal : HTTPS
    citizen --> ncpeh_idp : HTTPS
    patient --> ncpeh_portal : HTTPS
    deployer --> ncpeh_idp : HTTPS
    """.trimIndent()

  /// Deployed after the resources
  private fun after(vararg resources: Resource): ComponentResourceOptions =
    ComponentResourceOptions.builder().dependsOn(*resources).build()
}
