package com.github.thxmasj.ncpeh

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.isDirectory
import kotlin.io.path.relativeTo
import org.graalvm.nativeimage.hosted.Feature
import org.graalvm.nativeimage.hosted.RuntimeReflection

/// Registers the FHIR model of HAPI FHIR for reflection when a native image is built, as HAPI FHIR ships no
/// reachability metadata. HAPI FHIR scans the model classes of FHIR R4, which the summaries are in, and of R5, which
/// the validator works in: it creates them with their constructors, reads and writes their elements through their
/// fields, finds the codes of their enumerations with `toCode()`, and copies elements with `copy()`. The whole model is registered, rather than what
/// the tests reach, so that a summary with a resource or code the tests don't have validates too. The rest of what HAPI
/// FHIR needs is in `META-INF/native-image/ca.uhn.hapi.fhir`.
///
/// native-image runs it, as `native-image.properties` of the domain names it.
internal class FhirModelFeature : Feature {

  override fun getDescription() = "Registers the FHIR R4 and R5 model of HAPI FHIR for reflection"

  override fun beforeAnalysis(access: Feature.BeforeAnalysisAccess) {
    access.applicationClassPath.flatMap(::classNames)
      .filter { name -> PACKAGES.any { name.startsWith(it) && '.' !in name.substring(it.length) } }
      .mapNotNull { access.findClassByName(it) }
      .forEach(::register)
  }

  private fun register(type: Class<*>) {
    // A class that refers to one missing from the class path can't be registered, and isn't needed
    try {
      RuntimeReflection.register(type)
      RuntimeReflection.register(*type.declaredConstructors)
      RuntimeReflection.register(*type.declaredFields)
      type.declaredMethods.filter { it.name in METHODS && it.parameterCount == 0 }.forEach { RuntimeReflection.register(it) }
    } catch (_: LinkageError) {
    }
  }

  /// The names of the classes in a jar or directory of the class path
  private fun classNames(entry: Path): List<String> {
    val paths = when {
      entry.isDirectory() -> Files.walk(entry).use { files -> files.map { it.relativeTo(entry).toString() }.toList() }
      Files.isRegularFile(entry) -> ZipFile(entry.toFile()).use { zip -> zip.stream().map { it.name }.toList() }
      else -> emptyList()
    }
    return paths.filter { it.endsWith(".class") }.map { it.removeSuffix(".class").replace('/', '.') }
  }

  private companion object {
    /// The packages of the model, whose nested classes, e.g. the components of a resource and its enumerations, are
    /// registered too, but not their subpackages
    val PACKAGES = listOf("org.hl7.fhir.r4.model.", "org.hl7.fhir.r5.model.")

    /// The methods without parameters HAPI FHIR calls reflectively: the code of an enumeration, and the copy of an
    /// element, e.g. of the `meta` of a resource
    val METHODS = setOf("toCode", "copy")
  }
}
