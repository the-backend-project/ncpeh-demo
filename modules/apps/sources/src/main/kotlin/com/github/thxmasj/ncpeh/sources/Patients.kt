package com.github.thxmasj.ncpeh.sources

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

/// The synthetic patients of the stubs, by their Norwegian national identity numbers. The numbers have the form of a
/// fødselsnummer, with valid check digits, and 80 added to the month, as Norway's synthetic test data has, so that they
/// can't be anybody's. The names are made up.
object Patients {

    /// The system of the Norwegian national identity numbers, fødselsnummer and D-nummer
    const val IdentifierSystem = "urn:oid:2.16.578.1.12.4.1.4.1"

    /// A woman born 1958, with an allergy, an alert, three problems, of which back pain has no code in the
    /// transcoding table, and two medications: the whole summary
    const val Complete = "14835840264"

    /// A man born 1985 with no known allergies, asthma and an inhaler
    const val NoKnownAllergies = "02918511353"

    /// A woman who has opted out of sharing her summary across borders, which the register tells
    const val OptedOut = "23867225269"

    /// A man whose medication list is unavailable: the service answers 503
    const val MedicationsFail = "09814933366"

    /// A woman whose health record answers only after `RECORD_DELAY_MILLIS`, later than the contact point waits for it
    const val RecordSlow = "30889114491"

    /// A man whose health record has a problem without a code, so that his summary isn't valid
    const val Invalid = "05856627766"
}

/// What the stubs know of a patient
internal class PatientData(
    val identifier: String,
    val given: String,
    val family: String,
    val gender: String,
    val birthDate: String,
    val street: String,
    val postalCode: String,
    val city: String,
    val optedOut: Boolean = false,
    val allergies: List<Map<String, Any>> = emptyList(),
    val alerts: List<Map<String, Any>> = emptyList(),
    val problems: List<Map<String, Any>> = emptyList(),
    val medications: List<Map<String, Any>> = emptyList(),
    val medicationsFail: Boolean = false,
    val recordSlow: Boolean = false,
)

/// The FHIR R4 resources of the stubs, as maps written as JSON
internal object Fhir {

    private const val Snomed = "http://snomed.info/sct"
    private const val Icpc2 = "urn:oid:2.16.578.1.12.4.1.1.7170"
    private const val Atc = "http://www.whocc.no/atc"
    const val OptOutExtension = "https://github.com/the-backend-project/ncpeh-demo/fhir/StructureDefinition/cross-border-opt-out"

    val patients: Map<String, PatientData> = listOf(
        PatientData(
            Patients.Complete, "Ingrid", "Haugen", "female", "1958-03-14", "Storgata 12", "0155", "Oslo",
            allergies = listOf(allergy("764146007", "Penicillin", "medication", "high", "Anafylaksi")),
            alerts = listOf(alert("441509002", "Cardiac pacemaker in situ", "Pacemaker, MR-undersøkelse kun etter avtale")),
            problems = listOf(
                problem("T90", "Diabetes type 2", "2009-05-02"),
                problem("K86", "Hypertensjon ukomplisert", "2012-11-20"),
                problem("L84", "Ryggsyndrom uten utstråling", "2021-02-08"),
            ),
            medications = listOf(
                medication("A10BA02", "Metformin Sandoz 500 mg tabletter", "2009-05-02", "1 tablett 2 ganger daglig"),
                medication("C08CA01", "Amlodipin Teva 5 mg tabletter", "2012-11-20", "1 tablett daglig"),
            ),
        ),
        PatientData(
            Patients.NoKnownAllergies, "Lars", "Berg", "male", "1985-11-02", "Kongens gate 5", "7011", "Trondheim",
            allergies = listOf(noKnownAllergy()),
            problems = listOf(problem("R96", "Astma", "1995-09-01")),
            medications = listOf(medication("R03AC02", "Ventoline 0,1 mg/dose inhalasjonsaerosol", "1995-09-01", "1-2 doser ved behov")),
        ),
        PatientData(
            Patients.OptedOut, "Kari", "Nilsen", "female", "1972-06-23", "Bryggen 3", "5003", "Bergen",
            optedOut = true,
            allergies = listOf(noKnownAllergy()),
            problems = listOf(problem("K86", "Hypertensjon ukomplisert", "2015-04-10")),
            medications = listOf(medication("C08CA01", "Amlodipin Teva 5 mg tabletter", "2015-04-10", "1 tablett daglig")),
        ),
        PatientData(
            Patients.MedicationsFail, "Per", "Johansen", "male", "1949-01-09", "Torget 1", "9008", "Tromsø",
            medicationsFail = true,
            allergies = listOf(noKnownAllergy()),
            problems = listOf(problem("T90", "Diabetes type 2", "2001-03-15")),
        ),
        PatientData(
            Patients.RecordSlow, "Sofie", "Lie", "female", "1991-08-30", "Elvegata 7", "4006", "Stavanger",
            recordSlow = true,
            allergies = listOf(noKnownAllergy()),
            problems = listOf(problem("R96", "Astma", "2003-06-12")),
            medications = listOf(medication("R03AC02", "Ventoline 0,1 mg/dose inhalasjonsaerosol", "2003-06-12", "1-2 doser ved behov")),
        ),
        PatientData(
            Patients.Invalid, "Ole", "Dahl", "male", "1966-05-05", "Havnegata 2", "8006", "Bodø",
            allergies = listOf(noKnownAllergy()),
            // A problem without a code, which a Condition of the IPS must have
            problems = listOf(problem(null, "Ukjent tilstand", "2020-01-01")),
            medications = listOf(medication("C08CA01", "Amlodipin Teva 5 mg tabletter", "2018-10-01", "1 tablett daglig")),
        ),
    ).associateBy { it.identifier }

    fun patient(p: PatientData): Map<String, Any> = buildMap {
        put("resourceType", "Patient")
        put("id", id(p.identifier, "Patient"))
        if (p.optedOut)
            put("extension", listOf(mapOf("url" to OptOutExtension, "valueBoolean" to true)))
        put("identifier", listOf(mapOf("system" to Patients.IdentifierSystem, "value" to p.identifier)))
        put("name", listOf(mapOf("family" to p.family, "given" to listOf(p.given))))
        put("gender", p.gender)
        put("birthDate", p.birthDate)
        put("address", listOf(mapOf("line" to listOf(p.street), "postalCode" to p.postalCode, "city" to p.city, "country" to "NO")))
    }

    /// The critical information of the core health record: allergies, alerts and problems, each referring to the
    /// patient by the national identity number, as the record has no ids of the register's resources
    fun criticalInformation(p: PatientData): List<Map<String, Any>> =
        p.allergies.mapIndexed { i, a -> a + mapOf("id" to id(p.identifier, "AllergyIntolerance", i), "patient" to subject(p)) } +
            p.alerts.mapIndexed { i, a -> a + mapOf("id" to id(p.identifier, "Flag", i), "subject" to subject(p)) } +
            p.problems.mapIndexed { i, c -> c + mapOf("id" to id(p.identifier, "Condition", i), "subject" to subject(p)) }

    fun medicationStatements(p: PatientData): List<Map<String, Any>> =
        p.medications.mapIndexed { i, m -> m + mapOf("id" to id(p.identifier, "MedicationStatement", i), "subject" to subject(p)) }

    fun searchset(resources: List<Map<String, Any>>): Map<String, Any> = mapOf(
        "resourceType" to "Bundle",
        "id" to UUID.randomUUID().toString(),
        "type" to "searchset",
        "total" to resources.size,
        "entry" to resources.map { mapOf("fullUrl" to "urn:uuid:${it["id"]}", "resource" to it, "search" to mapOf("mode" to "match")) },
    )

    fun operationOutcome(code: String, diagnostics: String): Map<String, Any> = mapOf(
        "resourceType" to "OperationOutcome",
        "issue" to listOf(mapOf("severity" to "error", "code" to code, "diagnostics" to diagnostics)),
    )

    /// The same id for a resource every time, so that the summaries of a patient refer to the same resources
    private fun id(identifier: String, type: String, index: Int = 0): String =
        UUID.nameUUIDFromBytes("$identifier/$type/$index".toByteArray(UTF_8)).toString()

    private fun subject(p: PatientData) = mapOf("identifier" to mapOf("system" to Patients.IdentifierSystem, "value" to p.identifier))

    private fun coding(system: String, code: String, display: String) = mapOf("system" to system, "code" to code, "display" to display)

    private fun status(system: String, code: String) = mapOf("coding" to listOf(mapOf("system" to system, "code" to code)))

    private fun allergy(code: String, display: String, category: String, criticality: String, reaction: String) = mapOf(
        "resourceType" to "AllergyIntolerance",
        "clinicalStatus" to status("http://terminology.hl7.org/CodeSystem/allergyintolerance-clinical", "active"),
        "verificationStatus" to status("http://terminology.hl7.org/CodeSystem/allergyintolerance-verification", "confirmed"),
        "type" to "allergy",
        "category" to listOf(category),
        "criticality" to criticality,
        "code" to mapOf("coding" to listOf(coding(Snomed, code, display)), "text" to display),
        "reaction" to listOf(mapOf("manifestation" to listOf(mapOf("text" to reaction)))),
    )

    /// No known allergies, as the IPS records them: an allergy coded with the situation
    private fun noKnownAllergy() = mapOf(
        "resourceType" to "AllergyIntolerance",
        "clinicalStatus" to status("http://terminology.hl7.org/CodeSystem/allergyintolerance-clinical", "active"),
        "verificationStatus" to status("http://terminology.hl7.org/CodeSystem/allergyintolerance-verification", "confirmed"),
        "code" to mapOf("coding" to listOf(coding(Snomed, "716186003", "No known allergy")), "text" to "Ingen kjente allergier"),
    )

    private fun alert(code: String, display: String, text: String) = mapOf(
        "resourceType" to "Flag",
        "status" to "active",
        "category" to listOf(status("http://terminology.hl7.org/CodeSystem/flag-category", "clinical")),
        "code" to mapOf("coding" to listOf(coding(Snomed, code, display)), "text" to text),
    )

    private fun problem(code: String?, display: String, onset: String): Map<String, Any> = buildMap {
        put("resourceType", "Condition")
        put("clinicalStatus", status("http://terminology.hl7.org/CodeSystem/condition-clinical", "active"))
        put("verificationStatus", status("http://terminology.hl7.org/CodeSystem/condition-ver-status", "confirmed"))
        put("category", listOf(status("http://terminology.hl7.org/CodeSystem/condition-category", "problem-list-item")))
        if (code != null)
            put("code", mapOf("coding" to listOf(coding(Icpc2, code, display)), "text" to display))
        put("onsetDateTime", onset)
    }

    private fun medication(atc: String, product: String, start: String, dosage: String) = mapOf(
        "resourceType" to "MedicationStatement",
        "status" to "active",
        "medicationCodeableConcept" to mapOf("coding" to listOf(mapOf("system" to Atc, "code" to atc)), "text" to product),
        "effectivePeriod" to mapOf("start" to start),
        "dosage" to listOf(mapOf("text" to dosage)),
    )
}
