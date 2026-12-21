package com.github.thxmasj.ncpeh.portal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/// Runs the portal as on Azure without Kafka, against the test database, where the contact point delivers the
/// disclosures over HTTP, with access tokens of the scope `disclosures`. No broker is needed.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PortalHttpTest {

  private lateinit var portal: TestPortal

  @BeforeAll
  fun setUp() {
    portal = TestPortal(mapOf())
  }

  @AfterAll
  fun tearDown() {
    if (::portal.isInitialized) portal.close()
  }

  @Test
  fun `the disclosures delivered are logged in order, once each`() {
    val patient = "17054026641"
    val first = portal.disclosure(patient, "Astrid Lindqvist", "SE")
    assertThat(portal.deliver(first).statusCode()).isEqualTo(201)
    // Delivered again, as the contact point's outbox does when it got no answer
    assertThat(portal.deliver(first).statusCode()).isEqualTo(201)
    assertThat(portal.deliver(portal.disclosure(patient, "Jens Hansen", "DK")).statusCode()).isEqualTo(201)

    val log = portal.await(patient, 2)
    assertThat(portal.professionals(log)).containsExactly("Astrid Lindqvist", "Jens Hansen")
    assertThat(portal.json(portal.lookup(patient).body()).path("disclosures").size()).isEqualTo(2)
  }

  @Test
  fun `a delivery without a token with the scope is unauthorized`() {
    val disclosure = portal.disclosure("13116900216", "Astrid Lindqvist", "SE")
    assertThat(portal.deliver(disclosure, token = null).statusCode()).isEqualTo(401)
    assertThat(portal.deliver(disclosure, token = portal.token(Portal.SCOPE)).statusCode()).isEqualTo(403)
    // Nothing was logged, so the patient has no log
    assertThat(portal.lookup("13116900216").statusCode()).isEqualTo(400)
  }

  @Test
  fun `a delivery of what isn't a disclosure is invalid`() {
    val response = portal.deliver("""{"request":"${java.util.UUID.randomUUID()}"}""")
    assertThat(response.statusCode()).isEqualTo(400)
  }

  @Test
  fun `the page shows the disclosures of the log, newest first, escaped`() {
    val patient = "29118938552"
    val now = java.time.Instant.parse("2026-12-21T10:15:30Z")
    assertThat(portal.deliver(portal.disclosure(patient, "Astrid Lindqvist", "SE", disclosedAt = now.minusSeconds(3600))).statusCode()).isEqualTo(201)
    assertThat(portal.deliver(portal.disclosure(patient, "<script>alert(1)</script>", "DK", disclosedAt = now, purpose = "ETREAT",
      organisation = "Rigshospitalet & co", partial = true)).statusCode()).isEqualTo(201)
    portal.await(patient, 2)

    val page = portal.page("/log?identifier=$patient")
    assertThat(page.statusCode()).isEqualTo(200)
    assertThat(page.headers().firstValue("Content-Type")).hasValue("text/html;charset=UTF-8")
    assertThat(page.headers().firstValue("Content-Security-Policy")).hasValueSatisfying { assertThat(it).startsWith("default-src 'none'") }
    val body = page.body()
    assertThat(body).contains("Demo view", "2026-12-21 10:15 UTC", "Denmark (DK)", "ncp-dk", "Emergency treatment", "Partial summary",
      "Rigshospitalet &amp; co", "Sweden (SE)", "Treatment", "Problem List")
    assertThat(body).doesNotContain("<script>").contains("&lt;script&gt;alert(1)&lt;/script&gt;")
    // Newest first
    assertThat(body.indexOf("&lt;script&gt;")).isLessThan(body.indexOf("Astrid Lindqvist"))
  }

  @Test
  fun `the page of a patient without disclosures says so`() {
    val page = portal.page("/log?identifier=01017012345")
    assertThat(page.statusCode()).isEqualTo(200)
    assertThat(page.body()).contains("No one has seen the Patient Summary of this patient.").doesNotContain("<table>")
    // Nothing was stored, so the patient has no log still
    assertThat(portal.lookup("01017012345").statusCode()).isEqualTo(400)
  }

  @Test
  fun `the page without an identifier is the form, and with one which isn't is the form with an error`() {
    val form = portal.page("/log")
    assertThat(form.statusCode()).isEqualTo(200)
    assertThat(form.body()).contains("<form method=\"get\" action=\"/log\">").doesNotContain("class=\"message\"")
    val invalid = portal.page("/log?identifier=%22%3E%3Cb%3E")
    assertThat(invalid.statusCode()).isEqualTo(400)
    assertThat(invalid.body()).contains("has 11 digits", "value=\"&quot;&gt;&lt;b&gt;\"").doesNotContain("value=\"\"><b>")
    val start = portal.page("/")
    assertThat(start.statusCode()).isEqualTo(303)
    assertThat(start.headers().firstValue("Location")).hasValue("/log")
  }
}
