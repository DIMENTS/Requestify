package nl.diments.requestify.ui

import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The English and Dutch strings, as the source tree has them. */
class StringsTest {
    private fun strings(folder: String): Map<String, String> =
        Regex("""<string name="([^"]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(Path.of("src/commonMain/composeResources/$folder/strings.xml").readText())
            .associate { it.groupValues[1] to it.groupValues[2] }

    /** Every `<plurals>`: its texts by quantity ("one", "other"). */
    private fun plurals(folder: String): Map<String, Map<String, String>> =
        Regex("""<plurals name="([^"]+)">(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(Path.of("src/commonMain/composeResources/$folder/strings.xml").readText())
            .associate { plural ->
                plural.groupValues[1] to
                    Regex("""<item quantity="([^"]+)">(.*?)</item>""").findAll(plural.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }
            }

    private val english = strings("values")
    private val dutch = strings("values-nl")

    private fun placeholders(text: String) = Regex("""%\d+\$[sd]""").findAll(text).map { it.value }.toSortedSet()

    @Test
    fun everyStringIsInBothLanguagesWithTheSamePlaceholders() {
        assertEquals(english.keys, dutch.keys)
        for ((key, text) in english) assertEquals(placeholders(text), placeholders(dutch.getValue(key)), key)
    }

    @Test
    fun everyPluralIsInBothLanguagesWithOneAndOther() {
        val english = plurals("values")
        val dutch = plurals("values-nl")
        assertTrue(english.isNotEmpty())
        assertEquals(english.keys, dutch.keys)
        for ((key, texts) in english) {
            assertEquals(setOf("one", "other"), texts.keys, key)
            assertEquals(setOf("one", "other"), dutch.getValue(key).keys, key)
            val other = placeholders(texts.getValue("other"))
            for (text in texts.values + dutch.getValue(key).values) assertEquals(other, placeholders(text), "$key: $text")
        }
    }

    @Test
    fun dutchSaysKanaalpuntenThroughout() {
        val mixed = dutch.filterValues { "Channel Points" in it || "kanaalpunten" in it }
        assertTrue(mixed.isEmpty(), "Dutch text that says Channel Points, or kanaalpunten without its capital: $mixed")
        assertEquals("Kanaalpunten", dutch["source_channel_points"], "the source chip too")
    }

    /** The request command can be renamed, so the source of a chat request does not name it. */
    @Test
    fun theSourceOfAChatRequestIsNoCommand() {
        for (text in listOf(english, dutch).map { it.getValue("source_chat") }) assertFalse(text.startsWith("!"), text)
    }

    @Test
    fun donationsAreNamedWithTheOtherSources() {
        for (key in listOf("rules_subtitle", "connections_intro")) {
            assertTrue("donation" in english.getValue(key), "$key: ${english[key]}")
            assertTrue("donatie" in dutch.getValue(key), "$key: ${dutch[key]}")
        }
    }
}
