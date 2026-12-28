package com.screenlake.i18n

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Guards translations. Every language folder (values-es, values-zh-rTW, ...) must contain every
 * translatable string from the default values/ folder, nothing extra, and the same format
 * placeholders (so a translation can never crash String.format at runtime).
 *
 * Researchers: after adding a language, run
 *   ./gradlew :app:testDebugUnitTest --tests "com.screenlake.i18n.StringsParityTest"
 */
class StringsParityTest {

    @get:Rule
    val temp = TemporaryFolder()

    // ---- the real check -------------------------------------------------------------------

    @Test
    fun everyShippedLanguageMatchesTheDefaultStrings() {
        val resDir = File("src/main/res") // Gradle runs unit tests from the app/ module directory
        assertTrue("Run from the app module: ${resDir.absolutePath}", File(resDir, "values/strings.xml").exists())
        val problems = StringsParity.localeDirs(resDir).flatMap { dir ->
            StringsParity.check(File(resDir, "values"), dir).map { "${dir.name}: $it" }
        }
        assertTrue("Translation problems:\n" + problems.joinToString("\n"), problems.isEmpty())
    }

    // ---- self-tests for the checker (fixtures) --------------------------------------------

    private fun res(dir: String, xml: String): File {
        val folder = temp.newFolder(*dir.split("/").toTypedArray())
        File(folder, "strings.xml").writeText("<resources>\n$xml\n</resources>")
        return folder
    }

    @Test
    fun identicalKeysAndPlaceholdersPass() {
        val base = res("a/values", """<string name="hi">Hi %1${'$'}s</string>""")
        val loc = res("a/values-es", """<string name="hi">Hola %1${'$'}s</string>""")
        assertEquals(emptyList<String>(), StringsParity.check(base, loc))
    }

    @Test
    fun missingStringIsReported() {
        val base = res("b/values", """<string name="a">A</string><string name="b">B</string>""")
        val loc = res("b/values-es", """<string name="a">A</string>""")
        assertEquals(listOf("missing: b"), StringsParity.check(base, loc))
    }

    @Test
    fun extraStringIsReported() {
        val base = res("c/values", """<string name="a">A</string>""")
        val loc = res("c/values-es", """<string name="a">A</string><string name="z">Z</string>""")
        assertEquals(listOf("not in default strings: z"), StringsParity.check(base, loc))
    }

    @Test
    fun placeholderMismatchIsReported() {
        val base = res("d/values", """<string name="n">%1${'$'}d files</string>""")
        val loc = res("d/values-es", """<string name="n">archivos</string>""")
        assertEquals(listOf("placeholder mismatch: n"), StringsParity.check(base, loc))
    }

    @Test
    fun reorderedPlaceholdersAreAllowed() {
        val base = res("e/values", """<string name="t">%1${'$'}s then %2${'$'}s</string>""")
        val loc = res("e/values-ja", """<string name="t">%2${'$'}s の後に %1${'$'}s</string>""")
        assertEquals(emptyList<String>(), StringsParity.check(base, loc))
    }

    @Test
    fun nonTranslatableStringsAreNotRequired() {
        val base = res("f/values", """<string name="key" translatable="false">k</string><string name="a">A</string>""")
        val loc = res("f/values-es", """<string name="a">A</string>""")
        assertEquals(emptyList<String>(), StringsParity.check(base, loc))
    }

    @Test
    fun aLanguageWithOnePluralFormMatchesAnEnglishPlural() {
        val base =
            res(
                "g/values",
                """<plurals name="n"><item quantity="one">%d file</item><item quantity="other">%d files</item></plurals>"""
            )
        val loc = res("g/values-zh-rTW", """<plurals name="n"><item quantity="other">%d 個檔案</item></plurals>""")
        assertEquals(emptyList<String>(), StringsParity.check(base, loc))
    }

    @Test
    fun stringsAreCombinedAcrossAllXmlFilesInAFolder() {
        val base = temp.newFolder("h", "values")
        File(base, "strings.xml").writeText("<resources><string name=\"a\">A</string></resources>")
        File(base, "brand.xml").writeText("<resources><string name=\"b\">B</string></resources>")
        val loc = temp.newFolder("h", "values-es")
        File(
            loc,
            "all.xml"
        ).writeText("<resources><string name=\"a\">A</string><string name=\"b\">B</string></resources>")
        assertEquals(emptyList<String>(), StringsParity.check(base, loc))
    }

    @Test
    fun onlyLanguageFoldersAreChecked() {
        val resDir = temp.newFolder("i")
        listOf(
            "values",
            "values-night",
            "values-land",
            "values-w600dp",
            "values-v23",
            "values-es",
            "values-zh-rTW"
        ).forEach {
            val d = File(resDir, it)
            d.mkdirs()
            File(d, "strings.xml").writeText("<resources/>")
        }
        assertEquals(listOf("values-es", "values-zh-rTW"), StringsParity.localeDirs(resDir).map { it.name }.sorted())
    }
}

internal object StringsParity {
    private val placeholder = Regex("%(\\d+\\$)?[-#+ 0,(]*\\d*(\\.\\d+)?[sdfxXc%n]")
    private val languageFolder = Regex("values-[a-z]{2,3}(-r[A-Z]{2})?")

    fun localeDirs(resDir: File): List<File> =
        resDir.listFiles { f -> f.isDirectory && languageFolder.matches(f.name) }?.toList().orEmpty()

    /** Returns human-readable problems; empty means the locale folder is complete and consistent. */
    fun check(defaultDir: File, localeDir: File): List<String> {
        val base = load(defaultDir)
        val translated = load(localeDir, includeNonTranslatable = true)
        val problems = mutableListOf<String>()
        val missing = (base.keys - translated.keys).sorted()
        if (missing.isNotEmpty()) problems += "missing: ${missing.joinToString(", ")}"
        val extra = (translated.keys - base.keys).sorted()
        if (extra.isNotEmpty()) problems += "not in default strings: ${extra.joinToString(", ")}"
        val mismatched = base.keys.intersect(translated.keys).sorted()
            .filter { tokens(base.getValue(it)) != tokens(translated.getValue(it)) }
        if (mismatched.isNotEmpty()) problems += "placeholder mismatch: ${mismatched.joinToString(", ")}"
        return problems
    }

    // Distinct + sorted so reordered placeholders match, and a one-form plural matches a two-form one.
    private fun tokens(s: String) = placeholder.findAll(s).map { it.value }.distinct().sorted().toList()

    /** All translatable entries of every .xml file in [dir], keyed by kind and name. */
    private fun load(dir: File, includeNonTranslatable: Boolean = false): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val files = dir.listFiles { f -> f.extension == "xml" }?.sortedBy { it.name }.orEmpty()
        for (file in files) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            for ((tag, prefix) in listOf("string" to "", "plurals" to "plurals:", "string-array" to "array:")) {
                val nodes = doc.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val node = nodes.item(i)
                    val translatable = node.attributes.getNamedItem("translatable")?.nodeValue != "false"
                    if (!translatable && !includeNonTranslatable) continue
                    val name = node.attributes.getNamedItem("name").nodeValue
                    result[prefix + name] = node.textContent
                }
            }
        }
        return result
    }
}
