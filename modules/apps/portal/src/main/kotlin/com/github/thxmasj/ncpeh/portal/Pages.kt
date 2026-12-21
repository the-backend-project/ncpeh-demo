package com.github.thxmasj.ncpeh.portal

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/// The page of the access log, as an HTML document with inline CSS and no JavaScript, where a patient is looked up by
/// their identity number. It is a demo view, which says so: the citizen portal it stands in for would sign the patient
/// in, and show them their own log only.
internal object Pages {

  private const val style = """
    body { font-family: system-ui, sans-serif; margin: 2rem auto; max-width: 60rem; padding: 0 1rem; color: #1b1f24; }
    header { border-bottom: 1px solid #ccd; margin-bottom: 1.5rem; padding-bottom: 0.5rem; }
    h1 { font-size: 1.4rem; } h2 { font-size: 1.15rem; margin-top: 1.5rem; }
    label { display: block; margin: 0.5rem 0; }
    input[type=text] { font-size: 1rem; padding: 0.3rem; width: 14rem; }
    button { font-size: 1rem; padding: 0.35rem 0.9rem; }
    table { border-collapse: collapse; margin: 0.5rem 0; width: 100%; }
    td, th { border: 1px solid #ccd; padding: 0.25rem 0.5rem; text-align: left; vertical-align: top; }
    ul { margin: 0; padding-left: 1.1rem; }
    .demo { background: #fdecea; padding: 0.75rem 1rem; border-radius: 4px; }
    .empty { color: #667; font-style: italic; }
    .message { background: #fff4e5; padding: 0.75rem 1rem; border-radius: 4px; }
  """

  private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

  /// The form only, with an error about the identifier entered, if it was invalid
  fun form(error: String? = null, identifier: String? = null): String = document(
    "Access log",
    """
    ${lookupForm(identifier)}
    ${error?.let { "<p class=\"message\">${escape(it)}</p>" } ?: ""}
    """,
  )

  /// The form, and the disclosures of the log below it, newest first, or a message saying there are none
  fun log(report: Report): String = document(
    "Access log of ${report.patient}",
    """
    ${lookupForm(report.patient)}
    <h2>Who has seen the Patient Summary of ${escape(report.patient)}</h2>
    ${if (report.disclosures.isEmpty()) "<p class=\"empty\">No one has seen the Patient Summary of this patient.</p>" else table(newestFirst(report.disclosures))}
    """,
  )

  private fun lookupForm(identifier: String?): String = """
    <h1>Access log</h1>
    <p class="demo"><b>Demo view.</b> Anyone can look up the access log of any patient here, by their identity number. A
    real citizen portal signs the patient in, and shows them only their own log.</p>
    <form method="get" action="/log">
      <label>Norwegian national identity number or D number (11 digits)
        <br><input type="text" name="identifier" inputmode="numeric" pattern="[0-9]{11}" maxlength="11" required value="${escape(identifier ?: "")}" autocomplete="off"></label>
      <button type="submit">Show the log</button>
    </form>
  """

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

  private fun document(title: String, body: String): String = """
    <!DOCTYPE html>
    <html lang="en">
    <head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
    <title>${escape(title)}</title><style>$style</style></head>
    <body>
    <header>Citizen portal, Norway</header>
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
