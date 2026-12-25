package com.github.thxmasj.ncpeh

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.context.support.DefaultProfileValidationSupport
import ca.uhn.fhir.validation.FhirValidator
import ca.uhn.fhir.validation.ResultSeverityEnum
import ca.uhn.fhir.validation.ValidationOptions
import org.hl7.fhir.common.hapi.validation.support.CommonCodeSystemsTerminologyService
import org.hl7.fhir.common.hapi.validation.support.InMemoryTerminologyServerValidationSupport
import org.hl7.fhir.common.hapi.validation.support.SnapshotGeneratingValidationSupport
import org.hl7.fhir.common.hapi.validation.support.ValidationSupportChain
import org.hl7.fhir.common.hapi.validation.validator.FhirInstanceValidator

/// Validates the summaries against the Bundle profile of the Patient Summary of HL7 Europe, and thereby against the
/// profiles of its entries, before they are disclosed. The FHIR packages of the profiles are on the class path (see
/// the pom), so validating never fetches anything.
///
/// The codes of code systems the validator doesn't have, e.g. SNOMED CT, LOINC and ICD-10, which are licensed or too
/// large to carry, are not checked: their bindings are warnings, not errors. A summary is invalid if it has errors,
/// e.g. an entry missing an element its profile requires.
class SummaryValidator private constructor(private val validator: FhirValidator) {

  /// The errors of the summary, a FHIR Bundle in JSON, each with where it is, or none if it is valid
  fun errors(summary: String): List<String> =
    validator.validateWithResult(summary, ValidationOptions().addProfile(BUNDLE_PROFILE)).messages
      .filter { it.severity == ResultSeverityEnum.ERROR || it.severity == ResultSeverityEnum.FATAL }
      .map { "${it.locationString}: ${it.message}" }

  /// Parses what a summary is validated against, and generates the snapshots of the profiles, by validating a summary
  /// the contact point assembled of a patient of the stubs of the national services, which has an entry of each
  /// profile, so that the first summary asked for doesn't wait for it. It takes a few seconds, and longer on a busy
  /// machine.
  fun warmUp() {
    errors(javaClass.getResource(WARM_UP_SUMMARY)!!.readText())
  }

  companion object {

    const val BUNDLE_PROFILE = "http://hl7.eu/fhir/eps/StructureDefinition/bundle-eu-eps"

    /// The summary the validator is warmed up with, on the class path
    internal const val WARM_UP_SUMMARY = "/fhir/warm-up-summary.json"

    /// The packages in fhir/packages on the class path, first the profiles the summaries follow, then those they are
    /// built on
    internal val packages = listOf(
      "hl7.fhir.eu.eps-1.0.0-ballot",
      "hl7.fhir.uv.ips-2.0.0",
      "hl7.fhir.eu.base-2.0.0",
      "hl7.fhir.eu.extensions.r4-1.3.0",
      "ihe.pharm.mpd.r4-1.0.0-comment-2",
      "hl7.fhir.uv.ipa-1.1.0",
      "hl7.fhir.uv.extensions.r4-5.3.0",
      "hl7.fhir.uv.xver-r5.r4-0.1.0",
      "hl7.terminology.r4-7.1.0",
    )

    /// Creates the validator, which reads the packages' indexes and parses nothing yet: the first summary validated,
    /// unless it is warmed up first, waits while the profiles, value sets and code systems it needs are parsed, and
    /// their snapshots generated
    fun create(): SummaryValidator {
      val context = FhirContext.forR4Cached()
      val profiles = PackageValidationSupport(context, packages.map { javaClass.getResourceAsStream("/fhir/packages/$it.tgz")!! })
      // FHIR R4 itself first, as HL7's terminology package, which the profiles depend on, has later versions of some of
      // its code systems, e.g. the statuses of a MedicationStatement, which lack codes of R4 the profiles allow
      val chain = ValidationSupportChain(
        DefaultProfileValidationSupport(context),
        profiles,
        SnapshotGeneratingValidationSupport(context),
        CommonCodeSystemsTerminologyService(context),
        InMemoryTerminologyServerValidationSupport(context),
      )
      return SummaryValidator(context.newValidator().registerValidatorModule(FhirInstanceValidator(chain)))
    }
  }
}
