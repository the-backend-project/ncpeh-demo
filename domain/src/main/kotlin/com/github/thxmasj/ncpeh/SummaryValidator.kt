package com.github.thxmasj.ncpeh

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.context.support.DefaultProfileValidationSupport
import ca.uhn.fhir.validation.FhirValidator
import ca.uhn.fhir.validation.ResultSeverityEnum
import ca.uhn.fhir.validation.ValidationOptions
import org.hl7.fhir.common.hapi.validation.support.CommonCodeSystemsTerminologyService
import org.hl7.fhir.common.hapi.validation.support.InMemoryTerminologyServerValidationSupport
import org.hl7.fhir.common.hapi.validation.support.NpmPackageValidationSupport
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

  companion object {

    const val BUNDLE_PROFILE = "http://hl7.eu/fhir/eps/StructureDefinition/bundle-eu-eps"

    /// The packages in fhir/packages on the class path, first the profiles the summaries follow, then those they are
    /// built on
    private val packages = listOf(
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

    /// Loads the packages, which takes seconds, so the validator is created once, when the process starts, rather
    /// than when the first summary is validated
    fun create(): SummaryValidator {
      val context = FhirContext.forR4Cached()
      val npm = NpmPackageValidationSupport(context)
      packages.forEach { npm.loadPackageFromClasspath("classpath:fhir/packages/$it.tgz") }
      // FHIR R4 itself first, as HL7's terminology package, which the profiles depend on, has later versions of some of
      // its code systems, e.g. the statuses of a MedicationStatement, which lack codes of R4 the profiles allow
      val chain = ValidationSupportChain(
        DefaultProfileValidationSupport(context),
        npm,
        SnapshotGeneratingValidationSupport(context),
        CommonCodeSystemsTerminologyService(context),
        InMemoryTerminologyServerValidationSupport(context),
      )
      val validator = context.newValidator().registerValidatorModule(FhirInstanceValidator(chain))
      return SummaryValidator(validator).also { it.warmUp() }
    }
  }

  /// Validates a summary once, so that the snapshots of the profiles are generated before the first request
  private fun warmUp() {
    errors("""{"resourceType": "Bundle", "type": "document"}""")
  }
}
