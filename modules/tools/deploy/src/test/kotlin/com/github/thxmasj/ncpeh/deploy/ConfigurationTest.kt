package com.github.thxmasj.ncpeh.deploy

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/// The committed configuration of the stack demo against the keys Pulumi.yaml declares, which Pulumi validates before
/// running the program, while the tests under Pulumi's mocks don't
class ConfigurationTest {

  /// Every key declared without a default, which Pulumi requires, is set in the stack demo, which deploy.yml deploys,
  /// so that its pulumi up doesn't fail before deploying anything
  @Test
  fun demoSetsTheRequiredKeys() {
    val required = config("Pulumi.yaml").filterValues { lines -> lines.none { it.trim().startsWith("default:") } }
      .keys.map { "ncpeh:$it" }
    assertThat(required).contains("ncpeh:signingKeys").doesNotContain("ncpeh:databaseAutoPauseDelay")
    assertThat(config("Pulumi.demo.yaml").keys).containsAll(required)
  }

  /// The keys under config of the YAML file, each with the lines indented below it. Both files indent each key under
  /// config by two spaces, and what belongs to a key by more.
  private fun config(file: String): Map<String, List<String>> {
    val lines = Files.readAllLines(Path.of(file)).dropWhile { it != "config:" }.drop(1)
      .takeWhile { it.isBlank() || it.startsWith(" ") }
    val keys = mutableMapOf<String, MutableList<String>>()
    var key: String? = null
    for (line in lines) {
      val match = Regex("""^ {2}([\w:-]+):""").find(line)
      if (match != null) key = match.groupValues[1].also { keys[it] = mutableListOf() }
      else if (key != null && line.startsWith("    ")) keys.getValue(key).add(line)
    }
    return keys
  }
}
