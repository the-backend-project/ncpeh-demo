package com.github.thxmasj.ncpeh

import java.util.UUID

/// The health professional in the country of treatment who asks for the summary, as the contact point of that
/// country vouches for them
///
/// @param id           their identifier in the country of treatment
/// @param organisation the health care provider they work for, if given
@JvmRecord
data class Professional(val id: String, val name: String, val role: String, val organisation: String?)

/// A request for the Patient Summary of a patient by their Norwegian identifier
///
/// @param identifier   the patient's national identity number or D number
/// @param country      the country of treatment, an ISO 3166-1 alpha-2 code, of the access token of its contact point
/// @param client       the client id of the contact point of the country of treatment
/// @param purpose      the purpose of use, `TREAT` or `ETREAT` (emergency treatment) of HL7 v3 PurposeOfUse
@JvmRecord
data class SummaryRequest(
  val identifier: String,
  val country: String,
  val client: String,
  val professional: Professional,
  val purpose: String,
)

/// Why a request was refused, and, if it was refused before the patient was looked up, the request itself, which
/// the event log has nowhere else then
@JvmRecord
data class Refusal(val reason: String, val request: SummaryRequest?)

/// The national services the summary is collected from once the patient is identified
enum class Source(val description: String, val lookup: String) {
  HealthRecord("the core health record", "Health record lookup"),
  MedicationList("the medication list", "Medication list lookup"),
}

/// The reply of a national service: the FHIR Bundle it answered with, or why it is unavailable
@JvmRecord
data class SourceReply(val source: Source, val bundle: String?, val failure: String?)

/// A section of a summary disclosed: its LOINC code and title, how many entries it had, and why it had none, if it
/// had none, e.g. `unavailable`
@JvmRecord
data class DisclosedSection(val code: String, val title: String, val entries: Int, val emptyReason: String?)

/// What was disclosed: the reply of the last source, which settled the summary, and the summary's id and sections.
/// The summary itself is in the response of the request.
@JvmRecord
data class Disclosure(
  val reply: SourceReply,
  val document: UUID,
  val sections: List<DisclosedSection>,
  val unavailable: List<Source>,
)

/// A summary which is not valid against the profiles, with the reply of the last source and the errors
@JvmRecord
data class Invalidity(val reply: SourceReply, val errors: List<String>)

/// A request answered without a summary, as an OperationOutcome
///
/// @param status the HTTP status code
/// @param code   the code of the issue, of the FHIR value set IssueType, e.g. `forbidden`
@JvmRecord
data class NotAnswered(val status: Int, val code: String, val text: String)

/// The event published when a summary is disclosed, e.g. for a citizen portal to show the patient who has seen it.
/// It has no health information.
///
/// @param request     the id of the request, which the event log of the contact point has the disclosure under
/// @param patient     the patient's Norwegian identifier
/// @param disclosedAt when, in ISO 8601
/// @param sections    the titles of the sections disclosed, with information or without
/// @param partial     whether a national service was unavailable, so that the summary lacks what it has
@JvmRecord
data class DisclosureNotice(
  val request: UUID,
  val patient: String,
  val disclosedAt: String,
  val country: String,
  val client: String,
  val professional: Professional,
  val purpose: String,
  val sections: List<String>,
  val partial: Boolean,
)
