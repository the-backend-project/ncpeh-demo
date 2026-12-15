package com.github.thxmasj.ncpeh

/// The codes of Norway's national code systems which the country of treatment can't be expected to know, with the
/// codes of international code systems they are transcoded to. It stands in for the Master Value Set Catalogue of
/// MyHealth@EU, whose value sets the contact points translate and transcode with, and has a few codes only.
///
/// A code is kept as it is and the international code added to it, so the summary says what Norway recorded as well as
/// what it means abroad. A code not in the table is kept alone, and the narrative says it wasn't transcoded.
internal object Transcoding {

  /// ICPC-2, the International Classification of Primary Care, which Norway's general practitioners record problems
  /// in, by its OID in Norway's Volven catalogue
  const val ICPC2 = "urn:oid:2.16.578.1.12.4.1.1.7170"
  const val ICD10 = "http://hl7.org/fhir/sid/icd-10"
  const val ATC = "http://www.whocc.no/atc"

  @JvmRecord
  data class Code(val system: String, val code: String, val display: String)

  /// ICPC-2 to ICD-10, after the mapping the Norwegian Directorate of eHealth publishes
  private val icpc2 = mapOf(
    "T90" to Code(ICD10, "E11", "Type 2 diabetes mellitus"),
    "K86" to Code(ICD10, "I10", "Essential (primary) hypertension"),
    "R96" to Code(ICD10, "J45", "Asthma"),
  )

  /// The English names of the ATC codes, which are international, while the product names of the medication list are
  /// Norwegian
  private val atc = mapOf(
    "A10BA02" to "metformin",
    "C08CA01" to "amlodipine",
    "R03AC02" to "salbutamol",
  )

  /// The international code of a code of a Norwegian code system, or null if there is none in the table
  fun transcode(system: String?, code: String?): Code? = if (system == ICPC2) icpc2[code] else null

  /// The English name of an ATC code, or null if it isn't in the table
  fun substance(code: String?): String? = atc[code]
}
