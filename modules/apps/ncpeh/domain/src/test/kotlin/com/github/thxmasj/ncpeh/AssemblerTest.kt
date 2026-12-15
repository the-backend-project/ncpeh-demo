package com.github.thxmasj.ncpeh

import com.github.thxmasj.ncpeh.sources.Patients
import com.github.thxmasj.ncpeh.sources.Sources
import com.sun.net.httpserver.HttpServer
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.ZonedDateTime
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/// Assembles summaries of what the stubs of the national services answer, and validates them against the profiles
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AssemblerTest {

  private val validator = SummaryValidator.create()
  private val sources: HttpServer = Sources.start(0)

  @AfterAll
  fun tearDown() = sources.stop(0)

  @ParameterizedTest
  @ValueSource(strings = [Patients.Complete, Patients.NoKnownAllergies, Patients.MedicationsFail])
  fun `a summary of the national services is valid`(patient: String) {
    val summary = assemble(patient, Source.entries.associateWith { reply(it, patient) })
    assertThat(validator.errors(summary.json)).isEmpty()
  }

  @Test
  fun `a summary without the national services is valid`() {
    val summary = assemble(Patients.Complete, Source.entries.associateWith { SourceReply(it, null, "No answer in time") })
    assertThat(validator.errors(summary.json)).isEmpty()
    assertThat(summary.sections.filter { it.emptyReason == "unavailable" }.map { it.code })
      .contains("48765-2", "11450-4", "10160-0", "104605-1")
  }

  @Test
  fun `a problem without a code is invalid`() {
    val summary = assemble(Patients.Invalid, Source.entries.associateWith { reply(it, Patients.Invalid) })
    assertThat(validator.errors(summary.json)).anyMatch { it.contains("Condition.code") }
  }

  @Test
  fun `a summary is the same each time it is assembled`() {
    val replies = Source.entries.associateWith { reply(it, Patients.Complete) }
    val id = UUID.randomUUID()
    val timestamp = ZonedDateTime.now()
    val patient = patient(Patients.Complete)
    assertThat(Assembler.assemble(id, timestamp, patient, replies)).isEqualTo(Assembler.assemble(id, timestamp, patient, replies))
  }

  private fun assemble(patient: String, replies: Map<Source, SourceReply>) =
    Assembler.assemble(UUID.randomUUID(), ZonedDateTime.now(), patient(patient), replies)

  private fun patient(identifier: String): String {
    val bundle = get("register/Patient", identifier)
    val fhir = ca.uhn.fhir.context.FhirContext.forR4Cached()
    val patient = fhir.newJsonParser().parseResource(org.hl7.fhir.r4.model.Bundle::class.java, bundle).entryFirstRep.resource
    return fhir.newJsonParser().encodeResourceToString(patient)
  }

  private fun reply(source: Source, patient: String): SourceReply = when (source) {
    Source.HealthRecord -> SourceReply(source, get("record/critical-information", patient), null)
    Source.MedicationList -> get("medications/MedicationStatement", patient).let {
      if (it.contains("OperationOutcome")) SourceReply(source, null, "Status 503") else SourceReply(source, it, null)
    }
  }

  private fun get(path: String, identifier: String): String {
    val uri = URI.create("http://localhost:${sources.address.port}/$path?identifier=" + URLEncoder.encode("${PatientSummaries.IDENTIFIER_SYSTEM}|$identifier", UTF_8))
    return HttpClient.newHttpClient().use { it.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString()).body() }
  }
}
