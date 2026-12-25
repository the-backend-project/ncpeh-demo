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
  fun `a database which answers at the start is awake once the portal listens`() {
    assertThat(portal.running.wakeup.isAwake).isTrue()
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
  fun `the page shows the disclosures of the log of the patient signed in, newest first, escaped`() {
    val patient = "29118938552"
    val now = java.time.Instant.parse("2026-12-21T10:15:30Z")
    assertThat(portal.deliver(portal.disclosure(patient, "Astrid Lindqvist", "SE", disclosedAt = now.minusSeconds(3600))).statusCode()).isEqualTo(201)
    assertThat(portal.deliver(portal.disclosure(patient, "<script>alert(1)</script>", "DK", disclosedAt = now, purpose = "ETREAT",
      organisation = "Rigshospitalet & co", partial = true)).statusCode()).isEqualTo(201)
    // Another patient's, which the page doesn't show
    assertThat(portal.deliver(portal.disclosure("17118938537", "Erik Johansson", "SE")).statusCode()).isEqualTo(201)
    portal.await(patient, 2)

    val browser = portal.Browser()
    val callback = browser.signIn(patient, "Kari <Nordmann>")
    assertThat(callback.statusCode()).describedAs(callback.body()).isEqualTo(303)
    assertThat(callback.headers().firstValue("Location")).hasValue("/log")
    assertThat(browser.cookies).containsKey(Sessions.SESSION_COOKIE)
    assertThat(browser.cookies.keys).noneMatch { it.startsWith(Sessions.SIGN_IN_COOKIE_PREFIX) }

    val page = browser.get("/log")
    assertThat(page.statusCode()).isEqualTo(200)
    assertThat(page.headers().firstValue("Content-Type")).hasValue("text/html;charset=UTF-8")
    assertThat(page.headers().firstValue("Content-Security-Policy")).hasValueSatisfying { assertThat(it).startsWith("default-src 'none'") }
    val body = page.body()
    assertThat(body).contains("Kari &lt;Nordmann&gt;", "National identity number $patient", "action=\"/signout\"", "2026-12-21 10:15 UTC",
      "Denmark (DK)", "ncp-dk", "Emergency treatment", "Partial summary", "Rigshospitalet &amp; co", "Sweden (SE)", "Treatment", "Problem List")
    assertThat(body).doesNotContain("<script>").contains("&lt;script&gt;alert(1)&lt;/script&gt;")
    assertThat(body).doesNotContain("Erik Johansson").doesNotContain("<form method=\"get\"")
    // Newest first
    assertThat(body.indexOf("&lt;script&gt;")).isLessThan(body.indexOf("Astrid Lindqvist"))
  }

  @Test
  fun `the page of a patient without disclosures says so`() {
    val browser = portal.Browser()
    assertThat(browser.signIn("01017012345", "Lars Berg").statusCode()).isEqualTo(303)
    val page = browser.get("/log")
    assertThat(page.statusCode()).isEqualTo(200)
    assertThat(page.body()).contains("No one has seen your Patient Summary.").doesNotContain("<table>")
    // Nothing was stored, so the patient has no log still
    assertThat(portal.lookup("01017012345").statusCode()).isEqualTo(400)
  }

  @Test
  fun `the page without a session is the start page, where the patient signs in`() {
    val browser = portal.Browser()
    val start = browser.get("/log")
    assertThat(start.statusCode()).isEqualTo(200)
    assertThat(start.body()).contains("href=\"/signin\"").doesNotContain("<table>")
    val root = browser.get("/")
    assertThat(root.statusCode()).isEqualTo(303)
    assertThat(root.headers().firstValue("Location")).hasValue("/log")
    // The lookup by identity number is gone
    assertThat(browser.get("/log?identifier=29118938552").body()).doesNotContain("29118938552")
  }

  @Test
  fun `someone whose subject isn't a national identity number, such as a doctor, is refused`() {
    val browser = portal.Browser()
    val callback = browser.signIn("se-hcp-1001", "Dr. Astrid Lindqvist")
    assertThat(callback.statusCode()).isEqualTo(403)
    assertThat(callback.body()).contains("no Norwegian national identity number")
    assertThat(browser.cookies).doesNotContainKey(Sessions.SESSION_COOKIE)
  }

  @Test
  fun `a patient signed out is shown the start page with the old cookie`() {
    val browser = portal.Browser()
    assertThat(browser.signIn("01017012345", "Lars Berg").statusCode()).isEqualTo(303)
    val token = browser.cookies.getValue(Sessions.SESSION_COOKIE)
    val signedOut = browser.post("/signout")
    assertThat(signedOut.statusCode()).isEqualTo(303)
    assertThat(signedOut.headers().firstValue("Location")).hasValue("/log")
    assertThat(browser.cookies).doesNotContainKey(Sessions.SESSION_COOKIE)
    browser.cookies[Sessions.SESSION_COOKIE] = token
    val page = browser.get("/log")
    assertThat(page.statusCode()).isEqualTo(303)
    assertThat(browser.cookies).doesNotContainKey(Sessions.SESSION_COOKIE)
    assertThat(browser.get("/log").body()).contains("href=\"/signin\"")
  }
}
