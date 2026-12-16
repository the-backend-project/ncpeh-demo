package com.github.thxmasj.ncpeh.portal

import com.github.thxmasj.backend.core.DataType
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/// Runs the portal as on Azure Functions, against the test database, where the Functions host consumes the disclosures
/// with the Kafka trigger of the function `disclosures`, and posts them to the portal in invocations, written here as the
/// host writes them for a trigger with `"dataType": "string"`. No broker is needed.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalFunctionsTest {

  private lateinit var portal: TestPortal
  /// The offsets of the records, unique across the tests
  private val offsets = AtomicLong()

  @BeforeAll
  fun setUp() {
    portal = TestPortal(mapOf("DISCLOSURES_FUNCTION" to "disclosures"))
  }

  @AfterAll
  fun tearDown() {
    if (::portal.isInitialized) portal.close()
  }

  @Test
  fun `the disclosures delivered by the host are logged, once each`() {
    val patient = "09814933366"
    val first = record(portal.disclosure(patient, "Astrid Lindqvist", "SE"), UUID.randomUUID().toString())
    assertThat(invoke(invocation(first)).statusCode()).isEqualTo(200)
    // Delivered again, as the host does when it hasn't committed the offset
    assertThat(invoke(invocation(first)).statusCode()).isEqualTo(200)
    assertThat(invoke(batch(
      record(portal.disclosure(patient, "Jens Hansen", "DK"), UUID.randomUUID().toString()),
      record(portal.disclosure(patient, "Ingrid Berg", "SE"), UUID.randomUUID().toString()),
    )).statusCode()).isEqualTo(200)

    val log = portal.await(patient, 3)
    assertThat(portal.professionals(log)).containsExactly("Astrid Lindqvist", "Jens Hansen", "Ingrid Berg")
  }

  @Test
  fun `an invocation that isn't of a trigger of strings fails, to be delivered again`() {
    val response = invoke("""{"Data":{"record":"not a record"},"Metadata":{}}""")
    assertThat(response.statusCode()).isEqualTo(500)
  }

  @Test
  fun `the lookups are served beside the function`() {
    assertThat(portal.lookup("02918511353", token = null).statusCode()).isEqualTo(401)
  }

  /// A record of the topic, with the header `message-id` the contact point's outbox gives it, as the host writes it
  private fun record(value: String, messageId: String): String = DataType.objectMapper.writeValueAsString(mapOf(
    "Offset" to offsets.incrementAndGet(),
    "Partition" to 0,
    "Topic" to portal.topic,
    "Timestamp" to "2026-12-16T10:15:30.123Z",
    "Value" to value,
    "LeaderEpoch" to 0,
    "IsPartitionEOF" to false,
    "Key" to portal.json(value).path("patient").asString(),
    "Headers" to listOf(mapOf("Key" to "message-id", "Value" to Base64.getEncoder().encodeToString(messageId.toByteArray()))),
  ))

  /// An invocation of one record: the record's JSON as a JSON string
  private fun invocation(record: String): String = DataType.objectMapper.writeValueAsString(mapOf(
    "Data" to mapOf("record" to record),
    "Metadata" to mapOf("sys" to mapOf("MethodName" to "disclosures")),
  ))

  /// An invocation of a batch: a JSON string of the array of the records' JSON strings
  private fun batch(vararg records: String): String = DataType.objectMapper.writeValueAsString(mapOf(
    "Data" to mapOf("records" to DataType.objectMapper.writeValueAsString(records.toList())),
    "Metadata" to mapOf("sys" to mapOf("MethodName" to "disclosures")),
  ))

  private fun invoke(invocation: String): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI.create("http://localhost:${portal.running.server.port()}/disclosures"))
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(invocation))
      .build()
    return HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
  }
}
