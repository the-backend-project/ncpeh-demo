package com.github.thxmasj.ncpeh.portal

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/// The pages of the portal, as HTML documents with inline CSS and no JavaScript: the start page, where a patient signs
/// in, the access log of the patient signed in, and the messages of a sign-in which failed.
internal object Pages {

  private const val style = """
    body { font-family: system-ui, sans-serif; margin: 2rem auto; max-width: 60rem; padding: 0 1rem; color: #1b1f24; }
    header { border-bottom: 1px solid #ccd; margin-bottom: 1.5rem; padding-bottom: 0.5rem; }
    h1 { font-size: 1.4rem; } h2 { font-size: 1.15rem; margin-top: 1.5rem; }
    header { display: flex; justify-content: space-between; align-items: center; gap: 1rem; }
    header form { margin: 0; }
    button, a.button { font-size: 1rem; padding: 0.35rem 0.9rem; }
    a.button { background: #1b4f8a; color: #fff; border-radius: 4px; display: inline-block; text-decoration: none; }
    table { border-collapse: collapse; margin: 0.5rem 0; width: 100%; }
    td, th { border: 1px solid #ccd; padding: 0.25rem 0.5rem; text-align: left; vertical-align: top; }
    ul { margin: 0; padding-left: 1.1rem; }
    .empty { color: #667; font-style: italic; }
    .message { background: #fff4e5; padding: 0.75rem 1rem; border-radius: 4px; }
  """

  private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

  /// The start page, where a patient who isn't signed in signs in
  fun start(): String = document(
    "Access log",
    null,
    """
    <h1>Access log</h1>
    <p>See who has seen your Patient Summary abroad: when, from which country, which health professional, and for what
    purpose. Sign in with your eID to see your access log.</p>
    <p><a class="button" href="/signin">Sign in</a></p>
    """,
  )

  /// The access log of the patient signed in, with the disclosures newest first, or a message saying there are none
  fun log(report: Report, name: String): String = document(
    "Access log",
    name,
    """
    <h1>Access log</h1>
    <p>National identity number ${escape(report.patient)}</p>
    <h2>Who has seen your Patient Summary</h2>
    ${if (report.disclosures.isEmpty()) "<p class=\"empty\">No one has seen your Patient Summary.</p>" else table(newestFirst(report.disclosures))}
    """,
  )

  /// A message, e.g. of a sign-in which failed, with a link to sign in again
  fun message(title: String, text: String): String = document(
    title,
    null,
    """
    <h1>${escape(title)}</h1>
    <p class="message">${escape(text)}</p>
    <p><a href="/log">Back to the start page</a></p>
    """,
  )

  private fun table(disclosures: List<Disclosure>): String = """
    <table>
      <thead><tr><th>When</th><th>Where</th><th>Who</th><th>Purpose</th><th>What</th></tr></thead>
      <tbody>
      ${disclosures.joinToString("\n") { row(it) }}
      </tbody>
    </table>
  """

  private fun row(d: Disclosure): String = """
    <tr>
      <td>${escape(time(d.disclosedAt))}</td>
      <td>${escape(country(d.country))}<br>${escape(d.client)}</td>
      <td>${escape(d.professional.name)}<br>${escape(d.professional.role)}${d.professional.organisation?.let { "<br>${escape(it)}" } ?: ""}</td>
      <td>${escape(purpose(d.purpose))}</td>
      <td><ul>${d.sections.joinToString("") { "<li>${escape(it)}</li>" }}</ul>${if (d.partial) "<p>Partial summary</p>" else ""}</td>
    </tr>
  """

  /// The disclosures by when they were disclosed, newest first, and those of the same time, or whose time can't be
  /// read, newest logged first
  private fun newestFirst(disclosures: List<Disclosure>): List<Disclosure> =
    disclosures.reversed().sortedByDescending { instant(it.disclosedAt) ?: Instant.MIN }

  private fun instant(text: String): Instant? = try {
    Instant.parse(text)
  } catch (_: DateTimeParseException) {
    null
  }

  private fun time(text: String): String = instant(text)?.let(timestamp::format) ?: text

  /// The name of the country of an ISO 3166 code, with the code, or the code alone if it has no name
  private fun country(code: String): String {
    val name = Locale.of("", code).getDisplayCountry(Locale.ENGLISH)
    return if (name.isBlank() || name == code) code else "$name ($code)"
  }

  /// The purpose of use, as the contact point names it in the disclosure
  private fun purpose(code: String): String = when (code) {
    "TREAT" -> "Treatment"
    "ETREAT" -> "Emergency treatment"
    else -> code
  }

  /// The page shown while the system starts up again after a period of inactivity, which reloads itself, without
  /// script, until the system answers
  ///
  /// @param secondsLeft how long the start-up is expected to take still
  fun wakingUp(secondsLeft: Long, reloadSeconds: Int): String = document(
    "Starting up",
    null,
    """
    <h1>Starting up</h1>
    <p>The service has been inactive for a while, and is starting up again. This usually takes about a minute.</p>
    <p class="message">${estimate(secondsLeft)}</p>
    <p>This page reloads by itself.</p>
    """,
    "<meta http-equiv=\"refresh\" content=\"$reloadSeconds\">",
  )

  /// The time left of the start-up, as the page says it
  private fun estimate(secondsLeft: Long): String = when {
    secondsLeft <= 0 -> "Almost there."
    secondsLeft == 1L -> "About 1 second left."
    else -> "About $secondsLeft seconds left."
  }

  /// A page, with the name of the patient signed in and a button to sign out in the header, if a patient is
  private fun document(title: String, signedIn: String?, body: String, head: String = ""): String = """
    <!DOCTYPE html>
    <html lang="en">
    <head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">$head
    <title>${escape(title)}</title><style>$style</style></head>
    <body>
    <header><span>Citizen portal, Norway</span>${signedIn?.let { "<form method=\"post\" action=\"/signout\"><span>${escape(it)}</span> <button type=\"submit\">Sign out</button></form>" } ?: ""}</header>
    $body
    </body>
    </html>
  """.trimIndent()

  private fun escape(text: String): String = buildString(text.length) {
    for (c in text) when (c) {
      '<' -> append("&lt;")
      '>' -> append("&gt;")
      '&' -> append("&amp;")
      '"' -> append("&quot;")
      '\'' -> append("&#39;")
      else -> append(c)
    }
  }
}
