package com.github.thxmasj.ncpeh.deploy

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/// The deployment diagram, drawn under Pulumi's mocks with settings of the test's own rather than a stack's
class DeployTest {

  private val settings = mapOf(
    "signingKeys" to """{"keys":[]}""",
    "bootstrapClientSecret" to "bootstrap-secret",
    "eidClientSecret" to "eid-secret",
    "treatmentClientSecret" to "treatment-secret",
    "treatmentClientSecretHash" to "\$2a\$10\$treatment",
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
      .filter { it.groupValues[1] in setOf("browser", "ncp", "citizen", "deployer") }
      .map { it.groupValues[2] }.toSet()
    assertThat(reached).containsExactlyInAnyOrder("ncpeh_treatment", "ncpeh_api", "ncpeh_idp", "ncpeh_portal", "ncpeh_db")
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

  /// Every app, and the function app of the migrate admin process of each app with a database, sends its outbound
  /// traffic through the subnet of function apps of the network, and reaches the database at its private endpoint
  /// there, which the firewall of the server doesn't let other Azure services past
  @Test
  fun virtualNetwork() {
    val plantUml = plantUml(settings)
    val apps = listOf("ncpeh_sources", "ncpeh_idp", "ncpeh_api", "ncpeh_treatment", "ncpeh_portal")
    val withDatabase = apps - "ncpeh_sources"
    val functions = (apps + withDatabase.map { "${it}_migrate" })
    assertThat(Regex("""^(\w+) \.+> ncpeh_network_functions\b""", RegexOption.MULTILINE).findAll(plantUml)
      .map { it.groupValues[1] }.toList()).containsExactlyInAnyOrderElementsOf(functions)
    assertThat(plantUml).contains("<<private endpoint>> as ncpeh_db_endpoint")
    assertThat(Regex("""^(\w+) -+> ncpeh_db_endpoint : TDS""", RegexOption.MULTILINE).findAll(plantUml)
      .map { it.groupValues[1] }.toList()).containsExactlyInAnyOrderElementsOf(withDatabase + withDatabase.map { "${it}_migrate" })
    assertThat(Regex("""^(\w+) -+> ncpeh_db : TDS""", RegexOption.MULTILINE).findAll(plantUml)
      .map { it.groupValues[1] }.toList()).containsExactly("deployer")
    assertThat(plantUml).doesNotContain("Azure services")
  }

  private fun plantUml(settings: Map<String, String>): String =
    Deploy.diagram()
      .configuration("ncpeh", "test", settings.mapKeys { "ncpeh:${it.key}" } + ("azure-native:location" to "swedencentral"))
      .plantUml()
}
