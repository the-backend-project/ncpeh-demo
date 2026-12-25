package com.github.thxmasj.ncpeh.treatment

import com.github.thxmasj.backend.core.DataType
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import tools.jackson.databind.JsonNode

/// The pages of the application, as HTML documents with inline CSS and no JavaScript
internal object Pages {

  /// A Patient Summary as the doctor sees it: the patient, and the narrative of each section
  @JvmRecord
  data class Summary(val name: String, val birthDate: String?, val gender: String?, val sections: List<Section>)

  /// A section of a summary, with its narrative as sanitized HTML, or why it is empty
  @JvmRecord
  data class Section(val title: String, val html: String?, val emptyReason: String?)

  private const val style = """
    body { font-family: system-ui, sans-serif; margin: 2rem auto; max-width: 52rem; padding: 0 1rem; color: #1b1f24; }
    header { display: flex; justify-content: space-between; align-items: baseline; border-bottom: 1px solid #ccd; margin-bottom: 1.5rem; }
    h1 { font-size: 1.4rem; } h2 { font-size: 1.15rem; margin-top: 1.5rem; }
    form.inline { display: inline; }
    label { display: block; margin: 0.5rem 0; }
    input[type=text] { font-size: 1rem; padding: 0.3rem; width: 14rem; }
    button, a.button { font-size: 1rem; padding: 0.35rem 0.9rem; }
    table { border-collapse: collapse; margin: 0.5rem 0; } td, th { border: 1px solid #ccd; padding: 0.25rem 0.5rem; text-align: left; }
    .patient { background: #f2f4f8; padding: 0.75rem 1rem; border-radius: 4px; }
    .empty { color: #667; font-style: italic; }
    .message { background: #fff4e5; padding: 0.75rem 1rem; border-radius: 4px; }
  """

  /// The page of a doctor who isn't signed in
  fun start(): String = document(
    "Patient Summary",
    null,
    """
    <h1>Patient Summary from Norway</h1>
    <p>Look up the Patient Summary of a patient from Norway, from the Norwegian National Contact Point for eHealth.</p>
    <p><a class="button" href="/signin">Sign in</a></p>
    """,
  )

  /// The lookup form of a doctor signed in, with an error about the identifier entered, if it was invalid
  fun home(doctor: String, error: String? = null, identifier: String? = null): String = document(
    "Patient Summary",
    doctor,
    """
    <h1>Look up a patient from Norway</h1>
    ${error?.let { "<p class=\"message\">${escape(it)}</p>" } ?: ""}
    <form method="get" action="/summary">
      <label>Norwegian national identity number or D number (11 digits)
        <br><input type="text" name="identifier" inputmode="numeric" pattern="[0-9]{11}" maxlength="11" required value="${escape(identifier ?: "")}" autocomplete="off"></label>
      <label><input type="checkbox" name="emergency"> Emergency treatment</label>
      <button type="submit">Look up</button>
    </form>
    """,
  )

  /// A summary, with the narratives of its sections
  fun summary(doctor: String, summary: Summary): String = document(
    "Patient Summary of ${summary.name}",
    doctor,
    """
    <h1>Patient Summary</h1>
    <div class="patient">
      <b>${escape(summary.name)}</b><br>
      Born ${escape(summary.birthDate ?: "unknown")}, ${escape(summary.gender ?: "gender unknown")}
    </div>
    ${summary.sections.joinToString("\n") { section(it) }}
    <p><a href="/">Look up another patient</a></p>
    """,
  )

  private fun section(section: Section): String =
    "<h2>${escape(section.title)}</h2>\n" + when {
      section.html != null -> section.html
      else -> "<p class=\"empty\">${escape(section.emptyReason ?: "No information")}</p>"
    }

  /// A page telling the doctor something, e.g. why a summary can't be shown
  fun message(doctor: String?, title: String, text: String): String = document(
    title,
    doctor,
    """
    <h1>${escape(title)}</h1>
    <p class="message">${escape(text)}</p>
    <p><a href="/">${if (doctor != null) "Look up a patient" else "Back"}</a></p>
    """,
  )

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

  private fun document(title: String, doctor: String?, body: String, head: String = ""): String = """
    <!DOCTYPE html>
    <html lang="en">
    <head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">$head
    <title>${escape(title)}</title><style>$style</style></head>
    <body>
    <header><span>National Contact Point for eHealth, Sweden</span>${doctor?.let { signedIn(it) } ?: ""}</header>
    $body
    </body>
    </html>
  """.trimIndent()

  private fun signedIn(doctor: String) =
    "<span>${escape(doctor)} <form class=\"inline\" method=\"post\" action=\"/signout\"><button type=\"submit\">Sign out</button></form></span>"

  /// The summary of a FHIR Bundle of type `document`, whose first entry is the Composition, or null if it isn't one
  fun summary(bundle: String): Summary? {
    val root = try {
      DataType.objectMapper.readTree(bundle)
    } catch (_: RuntimeException) {
      return null
    }
    val entries = root.path("entry")
    val composition = entries.path(0).path("resource")
    if (text(composition.path("resourceType")) != "Composition")
      return null
    val patient = items(entries).map { it.path("resource") }.firstOrNull { text(it.path("resourceType")) == "Patient" }
    val sections = items(composition.path("section")).map { section ->
      Section(
        title = section.path("title").let(::text) ?: "Untitled section",
        html = section.path("text").path("div").takeIf { it.isString }?.let { sanitize(it.asString()) },
        emptyReason = section.path("emptyReason").let { reason ->
          reason.path("text").let(::text) ?: reason.path("coding").path(0).path("display").let(::text)
        },
      )
    }
    return Summary(
      name = patient?.let { name(it) } ?: "Unknown patient",
      birthDate = patient?.path("birthDate")?.let(::text),
      gender = patient?.path("gender")?.let(::text),
      sections = sections,
    )
  }

  private fun name(patient: JsonNode): String? {
    val name = patient.path("name").path(0)
    name.path("text").let(::text)?.let { return it }
    val parts = items(name.path("given")).map { text(it) ?: "" } + (text(name.path("family")) ?: "")
    return parts.filter { it.isNotBlank() }.joinToString(" ").ifBlank { null }
  }

  /// The elements of an array node, or none if it isn't one, e.g. missing
  private fun items(node: JsonNode): List<JsonNode> = if (node.isArray) node.iterator().asSequence().toList() else emptyList()

  /// The string of a node, or null if it isn't one, e.g. missing
  private fun text(node: JsonNode): String? = if (node.isString) node.asString() else null

  /// The diagnostics of the first issue of a FHIR OperationOutcome, or null if it isn't one or has none
  fun diagnostics(body: String?): String? = try {
    body?.let { DataType.objectMapper.readTree(it) }
      ?.takeIf { text(it.path("resourceType")) == "OperationOutcome" }
      ?.path("issue")?.path(0)?.path("diagnostics")?.let(::text)
  } catch (_: RuntimeException) {
    null
  }

  /// The elements a narrative is rebuilt of. The narrative comes from another country's contact point, and is shown
  /// in the doctor's browser, in the page of a session with the doctor's cookie, so it is not trusted: anything else,
  /// e.g. a `script` or an `img` loading from elsewhere, and every attribute, e.g. `onclick`, `style` or `href`, could
  /// run script or leak the page. The narrative is parsed as XML, as the XHTML of FHIR narratives is, and rebuilt from
  /// its text, escaped, and these elements only, rather than filtered, so that what the browser parses is only what is
  /// written here.
  private val allowed = setOf("div", "p", "table", "thead", "tbody", "tr", "td", "th", "span", "b", "i", "br", "ul", "ol", "li")

  /// Elements whose content is dropped with them, as it isn't text for the doctor
  private val dropped = setOf("script", "style", "iframe", "object", "embed", "template", "noscript")

  /// The narrative, an XHTML `div`, rebuilt of the [allowed] elements, without attributes, and its text. An element
  /// which isn't allowed is left out, but its content kept, unless it is [dropped]. A narrative which isn't
  /// well-formed XML is replaced by a note saying so.
  fun sanitize(xhtml: String): String {
    val document = try {
      val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        // No DTDs, so no entities of external files or expanding without bounds
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        isXIncludeAware = false
        isExpandEntityReferences = false
      }
      factory.newDocumentBuilder().apply { setErrorHandler(null) }.parse(InputSource(StringReader(xhtml)))
    } catch (_: Exception) {
      return "<p class=\"empty\">The narrative of this section can't be shown.</p>"
    }
    return StringBuilder().also { rebuild(document.documentElement, it) }.toString()
  }

  private fun rebuild(node: Node, out: StringBuilder) {
    when (node.nodeType) {
      Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> out.append(escape(node.nodeValue))
      Node.ELEMENT_NODE -> {
        val name = ((node as Element).localName ?: node.tagName).lowercase()
        when {
          name in dropped -> {}
          name == "br" -> out.append("<br>")
          name in allowed -> {
            out.append('<').append(name).append('>')
            children(node, out)
            out.append("</").append(name).append('>')
          }
          else -> children(node, out)
        }
      }
      // Comments, processing instructions and the like are left out
      else -> {}
    }
  }

  private fun children(node: Node, out: StringBuilder) {
    val children = node.childNodes
    for (i in 0 until children.length) rebuild(children.item(i), out)
  }

  fun escape(text: String): String = buildString(text.length) {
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
