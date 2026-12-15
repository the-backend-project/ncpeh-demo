package com.github.thxmasj.ncpeh

import ca.uhn.fhir.context.FhirContext
import java.time.ZonedDateTime
import java.util.Date
import java.util.UUID
import org.hl7.fhir.r4.model.AllergyIntolerance
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.CodeableConcept
import org.hl7.fhir.r4.model.Coding
import org.hl7.fhir.r4.model.Composition
import org.hl7.fhir.r4.model.Condition
import org.hl7.fhir.r4.model.Flag
import org.hl7.fhir.r4.model.Identifier
import org.hl7.fhir.r4.model.MedicationStatement
import org.hl7.fhir.r4.model.Narrative
import org.hl7.fhir.r4.model.Organization
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.Reference
import org.hl7.fhir.r4.model.Resource

/// Assembles the Patient Summary of a patient, a FHIR document following the Patient Summary of HL7 Europe, from the
/// patient of the population register and the replies of the national services.
///
/// The document is the same each time it is assembled from the same replies: its ids are derived from the id of the
/// request, and its time is that of the transition, so a transition calculated again, e.g. after a concurrent change,
/// assembles the document it assembled before.
///
/// Each section the profiles require is there, with the entries of its source, or with an empty reason and a
/// narrative saying why: `unavailable` if its source didn't answer, `nilknown` if it answered with nothing, and
/// `unavailable` for those no national service of the demo has, past procedures and medical devices. The narratives
/// are in English, from the transcoded codes, with what Norway recorded after it.
internal object Assembler {

  private val context = FhirContext.forR4Cached()

  /// The document as JSON, and its sections for the event log
  @JvmRecord
  data class Assembled(val json: String, val sections: List<DisclosedSection>)

  private const val LOINC = "http://loinc.org"
  private const val EPS = "http://hl7.eu/fhir/eps/StructureDefinition"
  private const val EMPTY_REASON = "http://terminology.hl7.org/CodeSystem/list-empty-reason"

  private class Section(
    val code: String,
    val title: String,
    val entries: List<Resource>,
    val emptyReason: String?,
    val narrative: String,
  )

  /// @param id        the id of the request, which the ids of the document are derived from
  /// @param patient   the Patient of the population register, as JSON
  /// @param replies   the reply of each national service
  fun assemble(id: UUID, timestamp: ZonedDateTime, patient: String, replies: Map<Source, SourceReply>): Assembled {
    val ids = Ids(id)
    val subject = patient(context.newJsonParser().parseResource(Patient::class.java, patient), ids.next())
      .also { it.meta.addProfile("$EPS/patient-eu-eps") }
    val subjectReference = Reference(subject.idElement.idPart.let { "urn:uuid:$it" })
    val ncpeh = Organization().apply {
      setId(ids.next())
      meta.addProfile("$EPS/organization-obl-eu-eps")
      addIdentifier(Identifier().setSystem("urn:oid:2.16.578.1.12.4.1.4.101").setValue("ncpeh-demo"))
      name = "National Contact Point for eHealth, Norway (demo)"
      addAddress().setCountry("NO")
    }
    val record = resources(replies[Source.HealthRecord])
    val medications = resources(replies[Source.MedicationList])

    val sections = listOf(
      allergies(record, ids, subjectReference),
      problems(record, ids, subjectReference),
      medications(medications, ids, subjectReference),
      alerts(record, ids, subjectReference),
      notCollected("47519-4", "History of Procedures", "past procedures"),
      notCollected("46264-8", "Medical Devices", "medical devices and implants"),
    ).filterNotNull()

    val composition = Composition().apply {
      setId(ids.next())
      meta.addProfile("$EPS/composition-eu-eps")
      identifier = Identifier().setSystem("urn:ietf:rfc:3986").setValue("urn:uuid:${ids.uuid(0)}")
      status = Composition.CompositionStatus.FINAL
      type = CodeableConcept(Coding(LOINC, "60591-5", "Patient summary Document"))
      this.subject = subjectReference
      date = Date.from(timestamp.toInstant())
      addAuthor(Reference("urn:uuid:${ncpeh.idElement.idPart}"))
      title = "Patient Summary"
      custodian = Reference("urn:uuid:${ncpeh.idElement.idPart}")
      sections.forEach { s ->
        addSection().apply {
          title = s.title
          code = CodeableConcept(Coding(LOINC, s.code, s.title))
          text = narrative(s.narrative)
          s.entries.forEach { addEntry(Reference("urn:uuid:${it.idElement.idPart}")) }
          if (s.emptyReason != null)
            emptyReason = CodeableConcept(Coding(EMPTY_REASON, s.emptyReason, null))
        }
      }
    }

    val bundle = Bundle().apply {
      setId(id.toString())
      meta.addProfile(SummaryValidator.BUNDLE_PROFILE)
      identifier = Identifier().setSystem("urn:ietf:rfc:3986").setValue("urn:uuid:$id")
      type = Bundle.BundleType.DOCUMENT
      setTimestamp(Date.from(timestamp.toInstant()))
      (listOf(composition, subject, ncpeh) + sections.flatMap { it.entries }).forEach { resource ->
        addEntry().setFullUrl("urn:uuid:${resource.idElement.idPart}").setResource(resource)
      }
    }
    return Assembled(
      context.newJsonParser().encodeResourceToString(bundle),
      sections.map { DisclosedSection(it.code, it.title, it.entries.size, it.emptyReason) },
    )
  }

  /// The ids of the resources of a document, derived from the id of its request in the order they are asked for
  private class Ids(private val request: UUID) {
    private var next = 1

    fun uuid(n: Int): UUID = UUID.nameUUIDFromBytes("$request/$n".toByteArray())

    fun next(): String = uuid(next++).toString()
  }

  /// The resources of a reply, or null if its source is unavailable
  private fun resources(reply: SourceReply?): List<Resource>? {
    val bundle = reply?.bundle ?: return null
    return context.newJsonParser().parseResource(Bundle::class.java, bundle).entry.mapNotNull { it.resource }
  }

  /// The patient as the summary has them: identified by their Norwegian identifier, with their name, gender, date of
  /// birth and country of residence, but not their address or other details of the population register
  private fun patient(registered: Patient, id: String): Patient = Patient().apply {
    setId(id)
    identifier = registered.identifier.filter { it.system == PatientSummaries.IDENTIFIER_SYSTEM }
    name = registered.name
    gender = registered.gender
    birthDate = registered.birthDate
    registered.address.firstOrNull()?.country?.let { addAddress().setCountry(it) }
  }

  private fun allergies(record: List<Resource>?, ids: Ids, subject: Reference): Section {
    val allergies = record?.filterIsInstance<AllergyIntolerance>()?.onEach {
      it.setId(ids.next())
      it.meta.addProfile("$EPS/allergyintolerance-obl-eu-eps")
      it.patient = subject
    }
    return section("48765-2", "Allergies and Intolerances", "allergies", Source.HealthRecord, allergies) { a ->
      listOf(
        text(a.code),
        a.criticality?.display ?: "",
        a.reaction.flatMap { r -> r.manifestation.map { text(it) } }.joinToString(", "),
      )
    }
  }

  private fun problems(record: List<Resource>?, ids: Ids, subject: Reference): Section {
    val problems = record?.filterIsInstance<Condition>()?.onEach { condition ->
      condition.setId(ids.next())
      condition.meta.addProfile("$EPS/condition-obl-eu-eps")
      condition.subject = subject
      val original = condition.code?.coding?.firstOrNull()
      Transcoding.transcode(original?.system, original?.code)?.let {
        condition.code.addCoding(Coding(it.system, it.code, it.display))
      }
    }
    return section("11450-4", "Problem List", "problems", Source.HealthRecord, problems) { c ->
      val original = c.code?.coding?.firstOrNull()
      val transcoded = c.code?.coding?.firstOrNull { it.system == Transcoding.ICD10 }
      listOf(
        transcoded?.let { "${it.display} (ICD-10 ${it.code})" } ?: "${text(c.code)} (not transcoded)",
        original?.let { "${it.display ?: ""} (ICPC-2 ${it.code})" } ?: "",
        if (c.hasOnsetDateTimeType()) c.onsetDateTimeType.valueAsString else "",
      )
    }
  }

  private fun medications(list: List<Resource>?, ids: Ids, subject: Reference): Section {
    val statements = list?.filterIsInstance<MedicationStatement>()?.onEach { statement ->
      statement.setId(ids.next())
      statement.meta.addProfile("$EPS/MedicationStatement-eu-eps")
      statement.subject = subject
      statement.medicationCodeableConcept.coding.filter { it.system == Transcoding.ATC && it.display == null }.forEach {
        it.display = Transcoding.substance(it.code)
      }
    }
    return section("10160-0", "Medication Summary", "medications", Source.MedicationList, statements) { m ->
      val atc = m.medicationCodeableConcept.coding.firstOrNull { it.system == Transcoding.ATC }
      listOf(
        listOfNotNull(atc?.display, atc?.code?.let { "ATC $it" }).joinToString(", "),
        m.medicationCodeableConcept.text ?: "",
        m.dosage.joinToString("; ") { it.text ?: "" },
        m.effectivePeriod?.startElement?.valueAsString?.let { "since $it" } ?: "",
      )
    }
  }

  /// The alerts, if the core health record has any or is unavailable. The section is optional, so a record without
  /// alerts has none.
  private fun alerts(record: List<Resource>?, ids: Ids, subject: Reference): Section? {
    val flags = record?.filterIsInstance<Flag>()?.onEach {
      it.setId(ids.next())
      it.meta.addProfile("$EPS/flag-alert-obl-eu-eps")
      it.subject = subject
    }
    if (flags != null && flags.isEmpty())
      return null
    return section("104605-1", "Alerts", "alerts", Source.HealthRecord, flags) { f ->
      listOf(f.code?.codingFirstRep?.display ?: "", f.code?.text ?: "")
    }
  }

  private fun notCollected(code: String, title: String, what: String) =
    Section(code, title, emptyList(), "unavailable", "<p>No information about $what is available from Norway's national services.</p>")

  /// A section of the resources of a source, with a table of them as its narrative, or empty if the source is
  /// unavailable or had none
  private fun <R : Resource> section(
    code: String,
    title: String,
    what: String,
    source: Source,
    resources: List<R>?,
    row: (R) -> List<String>,
  ): Section = when {
    resources == null ->
      Section(code, title, emptyList(), "unavailable", "<p>No information about $what is available: ${source.description} could not be reached.</p>")
    resources.isEmpty() ->
      Section(code, title, emptyList(), "nilknown", "<p>No $what are recorded in ${source.description}.</p>")
    else ->
      Section(code, title, resources, null, table(resources.map(row)))
  }

  private fun table(rows: List<List<String>>): String =
    rows.joinToString("", "<table><tbody>", "</tbody></table>") { cells ->
      cells.joinToString("", "<tr>", "</tr>") { "<td>${escape(it)}</td>" }
    }

  private fun narrative(xhtml: String) = Narrative().apply {
    status = Narrative.NarrativeStatus.GENERATED
    setDivAsString("<div xmlns=\"http://www.w3.org/1999/xhtml\">$xhtml</div>")
  }

  private fun text(concept: CodeableConcept?): String =
    concept?.coding?.firstOrNull()?.display ?: concept?.text ?: ""

  private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
