package com.github.thxmasj.ncpeh

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.context.support.IValidationSupport
import ca.uhn.fhir.context.support.ValidationSupportContext
import ca.uhn.fhir.parser.LenientErrorHandler
import ca.uhn.fhir.util.UrlUtil
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.hl7.fhir.instance.model.api.IBaseResource
import org.hl7.fhir.utilities.json.parser.JsonParser

/// The profiles, value sets and code systems of FHIR packages, each parsed the first time the validator asks for it.
///
/// HAPI FHIR's `NpmPackageValidationSupport` parses every resource of a package when it is loaded, which takes seconds
/// and most of a gigabyte for the packages of the summaries, though validating one reads a hundred or so of their
/// thousands of resources. This one only reads the index of each package when it is created, and keeps the files of
/// the resources unparsed. Like `NpmPackageValidationSupport`, it reads the resources in the folder `package`, but not
/// those in its subfolders, such as the examples and the copies of the profiles in XML.
///
/// It finds a resource by the same keys as `NpmPackageValidationSupport`, and like it, a package given later takes the
/// place of one given earlier for a URL they both have. It lists none of its structure definitions, as listing them
/// would parse them all: HAPI FHIR only lists them to find the base types of FHIR, which come from
/// `DefaultProfileValidationSupport`.
///
/// It reads and closes the packages, gzipped tarballs, when it is created.
internal class PackageValidationSupport(private val context: FhirContext, packages: List<InputStream>) : IValidationSupport {

  /// A resource in a package, the JSON it is parsed from the first time it is asked for
  private class Entry(val json: ByteArray)

  /// The entries by resource type, then by key
  private val index: Map<String, Map<String, Entry>> = TYPES.associateWith { HashMap<String, Entry>() }.also { index ->
    packages.forEach { tgz -> read(tgz) { type, keys, entry -> keys.forEach { index[type]?.put(it, entry) } } }
  }

  private val parsed = ConcurrentHashMap<Entry, IBaseResource>()

  override fun getFhirContext() = context

  override fun getName() = "PackageValidationSupport"

  override fun fetchStructureDefinition(theUrl: String): IBaseResource? = fetch("StructureDefinition", theUrl)

  override fun fetchValueSet(theValueSetUrl: String): IBaseResource? = fetch("ValueSet", theValueSetUrl)

  override fun fetchCodeSystem(theSystem: String): IBaseResource? = fetch("CodeSystem", theSystem)

  override fun isCodeSystemSupported(context: ValidationSupportContext, system: String?): Boolean =
    system != null && system in index.getValue("CodeSystem")

  override fun isCodeSystemSupported(context: ValidationSupportContext, system: String?, version: String?): Boolean =
    isCodeSystemSupported(context, UrlUtil.toCanonicalUrl(system, version))

  override fun isValueSetSupported(context: ValidationSupportContext, valueSetUrl: String?): Boolean =
    valueSetUrl != null && valueSetUrl in index.getValue("ValueSet")

  override fun isValueSetSupported(context: ValidationSupportContext, valueSetUrl: String?, version: String?): Boolean =
    isValueSetSupported(context, UrlUtil.toCanonicalUrl(valueSetUrl, version))

  private fun fetch(type: String, url: String?): IBaseResource? =
    index.getValue(type)[url]?.let { entry -> parsed.computeIfAbsent(entry, ::parse) }

  private fun parse(entry: Entry): IBaseResource =
    context.newJsonParser().setParserErrorHandler(LenientErrorHandler(false)).parseResource(entry.json.inputStream())

  private companion object {

    val TYPES = setOf("StructureDefinition", "ValueSet", "CodeSystem")

    /// Reads and closes a package, and calls [add] with the type, the keys and the entry of each resource of
    /// [TYPES] in its index
    fun read(tgz: InputStream, add: (String, Set<String>, Entry) -> Unit) {
      val files = HashMap<String, ByteArray>()
      TarArchiveInputStream(GZIPInputStream(tgz)).use { tar ->
        while (true) {
          val name = tar.nextEntry?.name?.removePrefix("./") ?: break
          val file = name.removePrefix("package/")
          if (file != name && '/' !in file && file.endsWith(".json")) files[file] = tar.readAllBytes()
        }
      }
      val index = JsonParser.parseObject(checkNotNull(files.remove(".index.json")) { "The package has no index" })
      for (resource in index.getJsonObjects("files")) {
        val type = resource.asString("resourceType")
        if (type !in TYPES) continue
        val json = checkNotNull(files[resource.asString("filename")]) { "${resource.asString("filename")} is missing" }
        add(type, keys(resource.asString("url"), resource.asString("version")), Entry(json))
      }
    }

    /// The keys `PrePopulatedValidationSupport` stores a resource under: its URL, with and without its version, and
    /// the last one and two parts of each, e.g. `Extension` and `StructureDefinition/Extension`
    fun keys(url: String, version: String?): Set<String> {
      val withoutVersion = url.substringBefore('|')
      val urls = setOfNotNull(url, withoutVersion, version?.takeIf { it.isNotBlank() }?.let { "$withoutVersion|$it" })
      return urls.flatMap { full ->
        val last = full.lastIndexOf('/')
        val previous = if (last > 0) full.lastIndexOf('/', last - 1) else -1
        listOfNotNull(full, full.substring(last + 1).takeIf { last != -1 }, full.substring(previous + 1).takeIf { previous != -1 })
      }.toSet()
    }
  }
}
