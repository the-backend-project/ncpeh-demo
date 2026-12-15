package com.github.thxmasj.ncpeh

/// Whether a request may be answered at all, before the patient is looked up: which countries of treatment, and for
/// which purposes. Whether the patient allows it is told by the population register (see [PatientSummaries]).
internal object Policy {

  /// The member states of the EU and the other states of the EEA, Norway's partners in MyHealth@EU, as ISO 3166-1
  /// alpha-2 codes. Norway itself is not a country of treatment of its own contact point.
  private val countries = setOf(
    "AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HU", "IE", "IT", "LV", "LT", "LU", "MT",
    "NL", "PL", "PT", "RO", "SK", "SI", "ES", "SE", "IS", "LI",
  )

  /// Treatment and emergency treatment, of HL7 v3 PurposeOfUse, the purposes MyHealth@EU shares Patient Summaries for
  val purposes = setOf("TREAT", "ETREAT")

  /// Why the request may not be answered, or null if it may
  fun refusal(request: SummaryRequest): String? = when {
    request.country !in countries -> "${request.country} is not a country of treatment of MyHealth@EU"
    request.purpose !in purposes -> "The purpose of use ${request.purpose} is not treatment"
    else -> null
  }
}
