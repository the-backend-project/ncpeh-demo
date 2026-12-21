package com.github.thxmasj.ncpeh

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class SummaryValidatorTest {

  private val validator = SummaryValidator.create()
  private val example = javaClass.getResource("/eps-example.json")!!.readText()

  @Test
  fun `the example of HL7 Europe is valid`() {
    assertThat(validator.errors(example)).isEmpty()
  }

  @Test
  fun `the summary the validator is warmed up with is valid`() {
    assertThat(validator.errors(javaClass.getResource(SummaryValidator.WARM_UP_SUMMARY)!!.readText())).isEmpty()
  }

  @Test
  fun `a document without its patient is invalid`() {
    assertThat(validator.errors(example.replace("\"resourceType\":\"Patient\"", "\"resourceType\":\"Basic\""))).isNotEmpty()
  }
}
