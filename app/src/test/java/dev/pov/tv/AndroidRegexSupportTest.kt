package dev.pov.tv

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regex syntax the JVM accepts but older Android (ICU) rejects at compile time: \p{IsLatin} crashed 0.4.32–0.4.40
 * at start on Android 9, and unit tests on the JVM never saw it. Script classes must be spelled as ranges.
 */
class AndroidRegexSupportTest {
    @Test fun sourcesAvoidScriptClassesOldAndroidRejects() {
        val unsupported = Regex("""\\p\{(Is|In)[A-Z][A-Za-z]*\}|\\p\{script=""")
        val found = File("src/main/java").walkTopDown().filter { it.extension == "kt" }
            .flatMap { file -> file.readLines().mapIndexedNotNull { index, line -> if (unsupported.containsMatchIn(line)) "${file.name}:${index + 1}" else null } }
            .toList()
        assertTrue("Regex classes older Android can't compile: $found", found.isEmpty())
    }
}
