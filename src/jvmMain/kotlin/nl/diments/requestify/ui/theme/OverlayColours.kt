package nl.diments.requestify.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.materialkolor.dynamicColorScheme
import com.materialkolor.dynamiccolor.ColorSpec
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.overlay.OverlayChipColors
import nl.diments.requestify.core.overlay.OverlayPalette

/**
 * The overlay's colours from [seed]: the app's own dark scheme, whatever theme the app itself is in, so the text stays
 * readable over any stream. Needs no window and no composition.
 */
fun overlayPalette(seed: Color): OverlayPalette {
    // The colour spec DynamicMaterialExpressiveTheme uses (RequestifyTheme); here the default is the older one.
    val scheme = dynamicColorScheme(seedColor = seed, isDark = true, style = SchemeStyle, specVersion = ColorSpec.SpecVersion.SPEC_2025)
    return OverlayPalette(
        card = scheme.surfaceContainer.css(),
        row = scheme.surfaceContainerHigh.css(),
        text = scheme.onSurface.css(),
        textQuiet = scheme.onSurfaceVariant.css(),
        accent = scheme.primary.css(),
        track = scheme.secondaryContainer.css(),
        art = scheme.surfaceContainerHighest.css(),
        chips = (RequestSource.entries - RequestSource.MANUAL).associateWith { source ->
            OverlayChipColors(
                container = (SourceColors.container(source) ?: scheme.surfaceContainerHighest).css(),
                content = (SourceColors.content(source) ?: scheme.onSurfaceVariant).css(),
            )
        },
    )
}

private fun Color.css(): String = "#%06x".format(toArgb() and 0xFFFFFF)
