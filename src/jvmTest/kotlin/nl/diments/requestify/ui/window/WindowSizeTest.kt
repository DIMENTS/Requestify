package nl.diments.requestify.ui.window

import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import java.awt.Dimension
import kotlin.test.Test
import kotlin.test.assertEquals

class WindowSizeTest {
    private val minimum = DpSize(720.dp, 640.dp)

    @Test
    fun `a window whose AWT scale equals the density keeps the dp numbers`() {
        assertEquals(Dimension(720, 640), awtMinimumSize(minimum, density = 1.5f, awtScale = 1.5))
    }

    @Test
    fun `AWT units that are device pixels get the dp scaled up`() {
        assertEquals(Dimension(1080, 960), awtMinimumSize(minimum, density = 1.5f, awtScale = 1.0))
    }

    @Test
    fun `no scaling leaves the dp numbers`() {
        assertEquals(Dimension(720, 640), awtMinimumSize(minimum, density = 1f, awtScale = 1.0))
    }

    private val preferred = DpSize(1180.dp, 760.dp)
    private val centred = WindowPosition(Alignment.Center)

    @Test
    fun `a normal screen opens the window at its own size where Windows puts it`() {
        assertEquals(FirstWindow(preferred, WindowPosition.PlatformDefault), firstWindow(preferred, DpSize(1920.dp, 1032.dp), minimum))
        // Full HD at 125%.
        assertEquals(FirstWindow(preferred, WindowPosition.PlatformDefault), firstWindow(preferred, DpSize(1536.dp, 816.dp), minimum))
    }

    @Test
    fun `a small laptop screen opens the window inside the space above the taskbar`() {
        // Full HD at 150%: 720 tall, 672 above the taskbar. The default position would push it 48 further down.
        assertEquals(FirstWindow(DpSize(1180.dp, 672.dp), centred), firstWindow(preferred, DpSize(1280.dp, 672.dp), minimum))
        assertEquals(FirstWindow(DpSize(1024.dp, 700.dp), centred), firstWindow(preferred, DpSize(1024.dp, 700.dp), minimum))
    }

    @Test
    fun `a window that only just fits is not pushed under the taskbar`() {
        assertEquals(FirstWindow(preferred, centred), firstWindow(preferred, DpSize(1440.dp, 780.dp), minimum))
        assertEquals(FirstWindow(preferred, centred), firstWindow(preferred, DpSize(1200.dp, 1000.dp), minimum))
    }

    @Test
    fun `a screen too low for the smallest window keeps the title bar in sight`() {
        // Full HD at 175%: 617 tall, 569 above the taskbar. Centred, the window's top would be 35 above the screen.
        assertEquals(
            FirstWindow(DpSize(1097.dp, 640.dp), WindowPosition(Alignment.TopCenter)),
            firstWindow(preferred, DpSize(1097.dp, 569.dp), minimum),
        )
    }

    @Test
    fun `the first window is never smaller than the smallest one`() {
        // Too large both ways: from the screen's top left corner, so the title bar can be reached.
        assertEquals(FirstWindow(minimum, WindowPosition(Alignment.TopStart)), firstWindow(preferred, DpSize(640.dp, 400.dp), minimum))
        assertEquals(
            FirstWindow(DpSize(720.dp, 700.dp), WindowPosition(BiasAlignment(horizontalBias = -1f, verticalBias = 0f))),
            firstWindow(preferred, DpSize(640.dp, 700.dp), minimum),
        )
    }
}
