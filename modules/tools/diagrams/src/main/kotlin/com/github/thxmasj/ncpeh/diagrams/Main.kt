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
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Duration
import net.sourceforge.plantuml.FileFormat
import net.sourceforge.plantuml.FileFormatOption
import net.sourceforge.plantuml.SourceStringReader

private const val DIRECTORY = "docs/images/"

/// Draws the diagrams of the README into `docs/images`: the state diagram of a patient summary request, the ER
/// diagram of the entity types of the API, and the sequence diagram of a summary request across the systems, from its
/// PlantUML source in `docs`. The deploy module draws the deployment to Azure. Run from the repository root. Nothing is connected to: the producer connects only when it sends, and the verifier has a key of its own.
fun main() {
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
  println(sequenceDiagram(File("docs/summary-request.puml"), File(DIRECTORY, "summary-request.svg")))
}

private fun stateDiagram(fileName: String, entityType: EntityType) {
  println(StateDiagramFormatter(entityType).formatToImage(File(DIRECTORY, "$fileName.svg")))
}

/// The colours of the sequence diagrams of the backend's `SequenceDiagramFormatter` in dark mode, whose class
/// `DiagramColours` isn't public: the arrows, the lifelines and the text on the arrows in light colours, as the
/// diagrams take the colour scheme of the page. The title of a box, whose border is drawn as an unfilled rectangle of a
/// thin line, is the only other text on the page itself, and light too.
private val SEQUENCE_STYLE = """
  svg{color-scheme:light dark}
  @media (prefers-color-scheme:dark){
  g.message line,g.message polygon,g.participant-lifeline line{stroke:#a3b06a!important}
  g.message polygon{fill:#a3b06a}
  g.message text[fill="#000"]{fill:#e3e8d0}
  rect[fill="none"][style*="stroke-width:0.5;"]+text{fill:#e3e8d0}
  }
""".trimIndent() + "\n"

/// Draws the sequence diagram of a PlantUML source written by hand, with the colours of the backend's
/// `SequenceDiagramFormatter`, whose skin parameters the source repeats
private fun sequenceDiagram(source: File, file: File): File {
  val svg = ByteArrayOutputStream()
  SourceStringReader(source.readText()).outputImage(svg, FileFormatOption(FileFormat.SVG))
  val styled = svg.toString(Charsets.UTF_8)
    .replaceFirst("<defs/>", "<defs></defs>")
    .replaceFirst("<defs>", "<defs><style type=\"text/css\">$SEQUENCE_STYLE</style>")
  file.writeText(styled)
  return file
}
