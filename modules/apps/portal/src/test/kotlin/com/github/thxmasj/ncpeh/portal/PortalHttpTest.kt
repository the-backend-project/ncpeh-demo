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
}
