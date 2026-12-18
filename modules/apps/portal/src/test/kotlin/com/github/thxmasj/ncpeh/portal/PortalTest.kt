package com.github.thxmasj.ncpeh.portal

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/// Runs the portal against the test database and the test broker, with the disclosures published as the contact point
/// publishes them, and consumed by the portal itself
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalTest {

  private lateinit var portal: TestPortal
  private lateinit var producer: KafkaProducer<String, String>

  @BeforeAll
  fun setUp() {
    val group = UUID.randomUUID().toString()
    portal = TestPortal(mapOf("KAFKA_BOOTSTRAP_SERVERS" to "localhost:19092", "KAFKA_GROUP_ID" to group))
    producer = KafkaProducer(mapOf(
      "bootstrap.servers" to "localhost:19092",
      "key.serializer" to StringSerializer::class.java,
      "value.serializer" to StringSerializer::class.java,
    ))
  }

  @AfterAll
  fun tearDown() {
    if (::producer.isInitialized) producer.close()
    if (::portal.isInitialized) portal.close()
  }

  @Test
  fun `the disclosures of a patient are logged in order, once each`() {
    val patient = "14835840264"
    val first = portal.disclosure(patient, "Astrid Lindqvist", "SE")
    val second = portal.disclosure(patient, "Jens Hansen", "DK")
    val firstId = UUID.randomUUID().toString()
    publish(first, firstId)
    publish(second, UUID.randomUUID().toString())
    // Sent again by the outbox, with the message id it keeps
    publish(first, firstId)

    val log = portal.await(patient, 2)
    assertThat(portal.professionals(log)).containsExactly("Astrid Lindqvist", "Jens Hansen")
    assertThat(log.path("disclosures").path(1).path("country").asString()).isEqualTo("DK")
    Thread.sleep(1000)
    assertThat(portal.json(portal.lookup(patient).body()).path("disclosures").size()).isEqualTo(2)
  }

  @Test
  fun `a patient without disclosures has no log`() {
    // The inbox answers a request for an entity that doesn't exist with 400
    assertThat(portal.lookup("02918511353").statusCode()).isEqualTo(400)
  }

  @Test
  fun `a lookup without a token with the scope is unauthorized`() {
    assertThat(portal.lookup("02918511353", token = null).statusCode()).isEqualTo(401)
    assertThat(portal.lookup("02918511353", token = portal.token("other")).statusCode()).isEqualTo(403)
  }

  private fun publish(value: String, messageId: String) {
    val record = ProducerRecord<String, String>(portal.topic, portal.json(value).path("patient").asString(), value)
    record.headers().add("message-id", messageId.toByteArray(UTF_8))
    producer.send(record).get()
  }
}
