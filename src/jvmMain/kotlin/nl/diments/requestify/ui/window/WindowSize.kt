package nl.diments.requestify.ui.window

import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import java.awt.Dimension
import kotlin.math.ceil

/**
 * [size] as AWT user-space units, which is what `Window.minimumSize` takes: dp become device pixels with Compose's
 * [density], and device pixels become AWT units with the window's [awtScale]
 * (`graphicsConfiguration.defaultTransform.scaleX`). Rounded up, so the minimum is never a pixel short.
 */
fun awtMinimumSize(size: DpSize, density: Float, awtScale: Double): Dimension {
    fun awt(dp: Float): Int = ceil(dp.toDouble() * density / awtScale - ROUNDING_SLACK).toInt()
    return Dimension(awt(size.width.value), awt(size.height.value))
}

/** Float noise in the scale factors (1.1f is not 1.1) must not round an exact result up. */
private const val ROUNDING_SLACK = 1e-6

/** How the window opens at start: its size, and where. */
data class FirstWindow(val size: DpSize, val position: WindowPosition)

/**
 * The window as it opens: [preferred] where Windows puts it, when that fits the screen without its taskbar ([workArea]).
 * On a smaller screen (a Full HD laptop at 150% has 1280 x 672 dp) no larger than fits, but never under [minimum], and
 * centred: the default place is [CASCADE] from the corner, which would push the bottom under the taskbar again. Where even
 * [minimum] does not fit (Full HD at 175% has 1097 x 569 dp) it starts at the screen's top or left edge instead: centred,
 * the title bar would be above the screen, with the buttons and the place to drag the window by. A window's dp are AWT
 * units, as [java.awt.GraphicsEnvironment.getMaximumWindowBounds] gives them.
 */
fun firstWindow(preferred: DpSize, workArea: DpSize, minimum: DpSize): FirstWindow {
    if (preferred.width + CASCADE <= workArea.width && preferred.height + CASCADE <= workArea.height) {
        return FirstWindow(preferred, WindowPosition.PlatformDefault)
    }
    val size = DpSize(
        minOf(preferred.width, workArea.width).coerceAtLeast(minimum.width),
        minOf(preferred.height, workArea.height).coerceAtLeast(minimum.height),
    )
    val alignment = BiasAlignment(centredIfItFits(size.width, workArea.width), centredIfItFits(size.height, workArea.height))
    return FirstWindow(size, WindowPosition(alignment))
}

/** The [BiasAlignment] bias for one axis: the middle of [space], or its start when [size] is larger. */
private fun centredIfItFits(size: Dp, space: Dp): Float = if (size > space) -1f else 0f

/** How far from the screen's top left corner Compose opens a window without a position. */
private val CASCADE = 48.dp
