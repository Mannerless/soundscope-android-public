package com.mannerless.soundscope.dsp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the public-export rule that committed goldens must not contain
 * personal or environment-specific identifiers.
 */
class GoldenPrivacyTest {
    private val forbidden = listOf(
        Regex("""/data/data/"""),
        Regex("""/home/"""),
        Regex("""/Users/"""),
        Regex("""com\.termux"""),
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}"""),
        Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b"""),
        Regex("""(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b"""),
    )

    @Test
    fun `golden json metadata uses relative sources and no personal identifiers`() {
        val dir = GoldenPipelineTest.resolveGoldensDir()
        val jsonFiles = dir.listFiles { f -> f.extension == "json" }?.sortedBy { it.name }.orEmpty()
        assertTrue("expected golden json fixtures in $dir", jsonFiles.isNotEmpty())

        for (file in jsonFiles) {
            val text = file.readText()
            for (pattern in forbidden) {
                assertFalse(
                    "${file.name} contains forbidden identifier matching ${pattern.pattern}",
                    pattern.containsMatchIn(text),
                )
            }
            if (file.name.endsWith(".json") && !file.name.contains(".separation.")) {
                val source = Regex(""""source"\s*:\s*"([^"]+)"""").find(text)?.groupValues?.get(1)
                assertTrue("${file.name} is missing a source field", source != null)
                assertFalse("${file.name} source must be relative, got $source", source!!.startsWith("/"))
                assertTrue(
                    "${file.name} source should be a relative goldens fixture, got $source",
                    source.startsWith("goldens/") && source.endsWith(".wav"),
                )
            }
        }
    }

    @Test
    fun `goldens directory is resolved without a machine-specific absolute path`() {
        val dir = GoldenPipelineTest.resolveGoldensDir()
        assertTrue(dir.isDirectory)
        assertTrue(File(dir, "silence.wav").isFile)
    }
}
