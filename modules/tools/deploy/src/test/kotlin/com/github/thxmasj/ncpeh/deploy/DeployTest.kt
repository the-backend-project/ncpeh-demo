package com.github.thxmasj.ncpeh.deploy

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/// The deployment diagram, drawn under Pulumi's mocks with settings of the test's own rather than a stack's
class DeployTest {

  private val settings = mapOf(
    "signingKeys" to """{"keys":[]}""",
    "bootstrapClientSecret" to "bootstrap-secret",
    "eidClientSecret" to "eid-secret",
    "eidSigningKey" to "eid-key",
    "treatmentClientSecret" to "treatment-secret",
    "treatmentClientSecretHash" to "\$2a\$10\$treatment",
    "citizenPortalClientSecret" to "portal-secret",
    "citizenPortalClientSecretHash" to "\$2a\$10\$portal",
    "ncpClientKey" to "ncp-key",
    "ncpJwks" to """{"keys":[]}""",
    "apiClientKey" to "api-key",
    "apiJwks" to """{"keys":[{"kid":"api"}]}""",
    "deployerIp" to "192.0.2.1",
  )

  /// The paths of the nodes outside Azure reach nodes of the diagram, rather than nodes PlantUML makes of aliases it
  /// doesn't know, as when an app is renamed
  @Test
  fun outsideNodesReachTheDiagram() {
    val plantUml = plantUml(settings)
    val declared = Regex("""\bas (\w+)""").findAll(plantUml).map { it.groupValues[1] }.toSet()
    val reached = Regex("""^(\w+) -+> (\w+)""", RegexOption.MULTILINE).findAll(plantUml)
      .filter { it.groupValues[1] in setOf("browser", "ncp", "citizen", "patient", "deployer") }
      .map { it.groupValues[2] }.toSet()
    assertThat(reached).containsExactlyInAnyOrder("ncpeh_treatment", "ncpeh_api", "ncpeh_idp", "ncpeh_portal")
    assertThat(declared).containsAll(reached)
  }

  /// The apps reach each other over HTTPS, with the disclosures delivered over HTTP, and the API and the portal reach
  /// the Event Hubs namespace over Kafka when they are published to it
  @Test
  fun kafkaPaths() {
    assertThat(plantUml(settings)).doesNotContain("Kafka")
    assertThat(plantUml(settings + ("disclosures" to "kafka") - "apiClientKey" - "apiJwks"))
      .containsPattern("""ncpeh_api -+> ncpeh_events\b.*Kafka""")
      .containsPattern("""ncpeh_portal -+> ncpeh_events\b.*Kafka""")
  }

  /// Every app, and the function apps provisioning the database and running the migrate admin process of each app with
  /// a database, is drawn in the subnet of function apps of the network, through which it sends its outbound traffic,
  /// and reaches the database at its private endpoint in the subnet of private endpoints. The server has no public
  /// endpoint in a network, so nothing reaches it directly, the deploying machine neither
  @Test
  fun virtualNetwork() {
    val plantUml = plantUml(settings)
    val apps = listOf("ncpeh_sources", "ncpeh_idp", "ncpeh_api", "ncpeh_treatment", "ncpeh_portal")
    val withDatabase = apps - "ncpeh_sources"
    val admin = withDatabase.flatMap { listOf("${it}_provision", "${it}_migrate") }
    assertThat(nested(plantUml, "ncpeh_network_functions")).containsExactlyInAnyOrderElementsOf(apps + admin)
    assertThat(nested(plantUml, "ncpeh_network_private_endpoints")).containsExactly("ncpeh_db_endpoint")
    assertThat(nested(plantUml, "ncpeh_network")).doesNotContain("ncpeh_db", "ncpeh_api_vault")
    assertThat(Regex("""^(\w+) -+> ncpeh_db_endpoint : TDS""", RegexOption.MULTILINE).findAll(plantUml)
      .map { it.groupValues[1] }.toList()).containsExactlyInAnyOrderElementsOf(withDatabase + admin)
    assertThat(plantUml).doesNotContainPattern("""-+> ncpeh_db : TDS""")
    assertThat(plantUml).doesNotContain("Azure services")
  }

  /// Each process is the package of the release named after its app, which the diagram draws as its artifact without
  /// looking the release up, and an image the stack sets is taken as it is
  @Test
  fun imagesOfTheRelease() {
    val apps = listOf("ncpeh-sources", "ncpeh-api", "ncpeh-treatment", "ncpeh-portal")
    for (release in listOf(settings, settings + ("release" to "1.2.3") + ("registry" to "the-backend-project")))
      assertThat(artifacts(plantUml(release))).containsAllEntriesOf(apps.associateWith { it })
    assertThat(artifacts(plantUml(settings + ("portalImage" to "ghcr.io/someone/portal:amd64"))))
      .containsEntry("ncpeh-portal", "portal")
      .containsEntry("ncpeh-api", "ncpeh-api")
  }

  /// The artifact of each function app, by the app's name
  private fun artifacts(plantUml: String): Map<String, String> =
    Regex("""\*\*([\w-]+)\*\*\\n----\\n<<artifact>> ([^"\\]+)"""").findAll(plantUml)
      .associate { it.groupValues[1] to it.groupValues[2] }

  /// The aliases of the nodes drawn inside the one of the alias, nested or not
  private fun nested(plantUml: String, alias: String): List<String> {
    val lines = plantUml.lines()
    val start = lines.indexOfFirst { it.trimEnd().endsWith(" as $alias {") }
    assertThat(start).describedAs("the block of %s", alias).isNotNegative()
    var depth = 0
    val inside = lines.drop(start).takeWhile { line ->
      // Only a block opens or closes a line: the labels hold braces too, as in {scale=2}
      depth += (if (line.trimEnd().endsWith("{")) 1 else 0) - (if (line.trim() == "}") 1 else 0)
      depth > 0
    }.drop(1)
    return inside.mapNotNull { Regex("""\bas (\w+)""").find(it)?.groupValues?.get(1) }
  }

  private fun plantUml(settings: Map<String, String>): String =
    Deploy.diagram()
      .configuration("ncpeh", "test", settings.mapKeys { "ncpeh:${it.key}" } + ("azure-native:location" to "swedencentral"))
      .plantUml()
}
