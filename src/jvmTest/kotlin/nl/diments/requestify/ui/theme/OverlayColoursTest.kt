package nl.diments.requestify.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.materialkolor.hct.Hct
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.overlay.OverlayPalette

@OptIn(ExperimentalTestApi::class)
class OverlayColoursTest {
    private fun hex(color: Color) = "#%06x".format(color.toArgb() and 0xFFFFFF)

    private fun parse(css: String): Color {
        assertTrue(Regex("#[0-9a-f]{6}").matches(css), css)
        return Color(0xFF000000.toInt() or css.drop(1).toInt(16))
    }

    /** The page has no Compose, so its colours are made apart from the theme: they must stay the app's own. */
    @Test
    fun theOverlayHasTheColoursOfTheApp() {
        for (seed in listOf(BrandSeed, Color(0xFFE91E8C), Color(0xFFFFD54F))) runDesktopComposeUiTest {
            var scheme: ColorScheme? = null
            setContent { RequestifyTheme(seed, dark = true) { scheme = MaterialTheme.colorScheme } }
            waitForIdle()
            val app = scheme!!
            val overlay = overlayPalette(seed)
            assertEquals(
                listOf(app.surfaceContainer, app.surfaceContainerHigh, app.onSurface, app.onSurfaceVariant, app.primary, app.secondaryContainer, app.surfaceContainerHighest).map(::hex),
                with(overlay) { listOf(card, row, text, textQuiet, accent, track, art) },
            )
        }
    }

    /** Whatever the album, everything on the card is easy to read (WCAG's 4.5:1), also after a stream's compression. */
    @Test
    fun theTextIsReadableForEveryAlbum() {
        for (hue in 0 until 360 step 15) for (tone in listOf(10.0, 50.0, 95.0)) {
            val palette = overlayPalette(Color(Hct.from(hue.toDouble(), 80.0, tone).toInt()))
            for ((name, text, behind) in palette.pairs()) {
                val contrast = contrast(parse(text), parse(behind))
                assertTrue(contrast >= 4.5, "$name at hue $hue, tone $tone: $contrast")
            }
        }
    }

    private fun OverlayPalette.pairs() = listOf(
        Triple("title", text, card), Triple("artist", textQuiet, card), Triple("label", accent, card),
        Triple("row title", text, row), Triple("row artist", textQuiet, row),
    ) + chips.map { (source, chip) -> Triple("chip $source", chip.content, chip.container) }

    private fun contrast(a: Color, b: Color): Double {
        fun light(c: Color): Double {
            fun part(v: Float) = if (v <= 0.04045f) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
            return 0.2126 * part(c.red) + 0.7152 * part(c.green) + 0.0722 * part(c.blue)
        }
        val (high, low) = listOf(light(a), light(b)).sortedDescending()
        return (high + 0.05) / (low + 0.05)
    }

    @Test
    fun everySourceAViewerCanUseHasAChip() =
        assertEquals(RequestSource.entries.toSet() - RequestSource.MANUAL, overlayPalette(BrandSeed).chips.keys)
}
