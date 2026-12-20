package com.github.thxmasj.ncpeh

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.context.support.ValidationSupportContext
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.SoftAssertions.assertSoftly
import org.hl7.fhir.common.hapi.validation.support.NpmPackageValidationSupport
import org.hl7.fhir.r4.model.CodeSystem
import org.hl7.fhir.r4.model.MetadataResource
import org.hl7.fhir.r4.model.StructureDefinition
import org.hl7.fhir.r4.model.ValueSet
import org.junit.jupiter.api.Test

class PackageValidationSupportTest {

  private val context = FhirContext.forR4Cached()
  private val packages = SummaryValidator.packages.map { "/fhir/packages/$it.tgz" }
  private val support = PackageValidationSupport(context, packages.map { javaClass.getResourceAsStream(it)!! })

  @Test
  fun `finds each resource that HAPI FHIR finds when it loads the packages, by URL and version`() {
    val loaded = NpmPackageValidationSupport(context).apply { packages.forEach { loadPackageFromClasspath("classpath:$it") } }
    val resources = loaded.fetchAllConformanceResources()!!.filterIsInstance<MetadataResource>()
    assertThat(resources).hasSizeGreaterThan(8000)
    assertSoftly { softly ->
      for (resource in resources) {
        val versioned = "${resource.url}|${resource.version}"
        for (key in listOfNotNull(resource.url, versioned.takeIf { resource.hasVersion() })) {
          // The resource HAPI FHIR has under the key, which is the one of the last package that has the URL
          val expected = loaded.fetch(resource, key) as MetadataResource
          val found = support.fetch(resource, key) as? MetadataResource
          softly.assertThat(found?.let { "${it.fhirType()} ${it.url}|${it.version}" }).describedAs(key)
            .isEqualTo("${expected.fhirType()} ${expected.url}|${expected.version}")
        }
      }
    }
  }

  @Test
  fun `finds a resource by the last parts of its URL, as HAPI FHIR does`() {
    val url = "http://hl7.eu/fhir/eps/StructureDefinition/bundle-eu-eps"
    assertThat((support.fetchStructureDefinition("StructureDefinition/bundle-eu-eps") as StructureDefinition).url).isEqualTo(url)
    assertThat((support.fetchStructureDefinition("bundle-eu-eps") as StructureDefinition).url).isEqualTo(url)
  }

  @Test
  fun `supports the code systems and value sets it has`() {
    val validation = ValidationSupportContext(support)
    assertThat(support.isCodeSystemSupported(validation, "http://terminology.hl7.org/CodeSystem/v3-ActCode")).isTrue()
    assertThat(support.isValueSetSupported(validation, "http://hl7.org/fhir/uv/ips/ValueSet/allergies-intolerances-uv-ips")).isTrue()
    assertThat(support.isCodeSystemSupported(validation, "http://snomed.info/sct")).isFalse()
  }

  @Test
  fun `parses a resource once`() {
    val url = "http://hl7.org/fhir/5.0/StructureDefinition/extension-MedicationStatement.adherence"
    assertThat(support.fetchStructureDefinition(url)).isNotNull.isSameAs(support.fetchStructureDefinition(url))
  }

  @Test
  fun `lists none of its structure definitions`() {
    assertThat(support.fetchAllStructureDefinitions<StructureDefinition>()).isNull()
  }

  private fun ca.uhn.fhir.context.support.IValidationSupport.fetch(resource: MetadataResource, key: String) =
    when (resource) {
      is StructureDefinition -> fetchStructureDefinition(key)
      is ValueSet -> fetchValueSet(key)
      is CodeSystem -> fetchCodeSystem(key)
      else -> error("Not a resource the validator asks for: ${resource.fhirType()}")
    }
}
