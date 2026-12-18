package com.github.thxmasj.ncpeh.diagrams

import com.github.thxmasj.backend.core.EntityType
import com.github.thxmasj.backend.diagram.EntityRelationshipDiagramFormatter
import com.github.thxmasj.backend.diagram.StateDiagramFormatter
import com.github.thxmasj.backend.http.inbox.AccessTokenVerifier
import com.github.thxmasj.backend.http.inbox.DPoPProofs
import com.github.thxmasj.backend.transport.kafka.outbox.KafkaOutboxProducer
import com.github.thxmasj.ncpeh.PatientSummaries
import com.github.thxmasj.ncpeh.api.Api

import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import net.sourceforge.plantuml.FileFormat
import net.sourceforge.plantuml.FileFormatOption
import net.sourceforge.plantuml.SourceFileReader
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Duration

private const val DIRECTORY = "docs/images/"

/// Draws the diagrams of the README into `docs/images`: the state diagram of a patient summary request, the ER diagram
/// of the entity types of the API, and the deployment to Azure. Run from the repository root. Nothing is connected to:
/// the producer connects only when it sends, and the verifier has a key of its own.
fun main() {
  deploymentDiagram()
  KafkaOutboxProducer(mapOf("bootstrap.servers" to "localhost:9092")).use { producer ->
    val summaries = PatientSummaries(
      PatientSummaries.NationalServices(
        URI.create("http://localhost/register"),
        URI.create("http://localhost/record"),
        URI.create("http://localhost/medications"),
        Duration.ofSeconds(3),
        null,
      ),
      null,
      PatientSummaries.Publication.Kafka(producer, "ncpeh.disclosures"),
    )
    stateDiagram("com.github.thxmasj.ncpeh.PatientSummaryRequest", summaries.entityType)
    val inbox = Api.inbox(
      summaries,
      AccessTokenVerifier(JWKSet(RSAKeyGenerator(2048).keyID("diagrams").generate().toPublicJWK()).toString(), URI.create("http://localhost"), null, Clock.systemUTC()),
      DPoPProofs(URI.create("http://localhost"), Clock.systemUTC()),
    )
    println(EntityRelationshipDiagramFormatter("com.github.thxmasj.ncpeh", inbox.entityTypes()).compact().formatToImage(DIRECTORY))
  }
}

/// The deployment to Azure, drawn from `deployment.puml`, whose icons are found next to it, with the colours of its
/// lines and text changed for a dark theme, as the diagrams of the backend project's library are
private fun deploymentDiagram() {
  val source = File("modules/tools/diagrams/src/main/plantuml/deployment.puml")
  val image = SourceFileReader(false, source, File(DIRECTORY).absoluteFile, FileFormatOption(FileFormat.SVG)).generatedImages.single()
  check(image.lineErrorRaw() < 0) { "${source.path}:${image.lineErrorRaw() + 1}: ${image.description}" }
  val file = image.pngFile
  val svg = file.readText()
  val defs = "<defs/>"
  check(svg.contains(defs)) { "No $defs in ${file.path}" }
  file.writeText(svg.replaceFirst(defs, "<defs><style type=\"text/css\">$DARK</style></defs>"))
  println(file)
}

/// The colours of the deployment diagram in a dark theme: PlantUML gives them in `style` attributes, which only
/// `!important` overrides
private val DARK = """svg{color-scheme:light dark}
@media (prefers-color-scheme:dark){
text{fill:#E6EDF3!important}
path,polygon,line{stroke:#9198A1!important}
polygon{fill:#9198A1!important}
rect{stroke:#9198A1!important}
}
"""

private fun stateDiagram(fileName: String, entityType: EntityType) {
  println(StateDiagramFormatter(entityType).formatToImage(File(DIRECTORY, "$fileName.svg")))
}
