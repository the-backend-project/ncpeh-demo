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
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Duration

private const val DIRECTORY = "docs/images/"

/// Draws the diagrams of the README into `docs/images`: the state diagram of a patient summary request, and the ER
/// diagram of the entity types of the API. The deploy module draws the deployment to Azure. Run from the repository
/// root. Nothing is connected to: the producer connects only when it sends, and the verifier has a key of its own.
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
}

private fun stateDiagram(fileName: String, entityType: EntityType) {
  println(StateDiagramFormatter(entityType).formatToImage(File(DIRECTORY, "$fileName.svg")))
}
