package nl.diments.requestify.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import nl.diments.requestify.ui.theme.BrandSeed
import nl.diments.requestify.ui.theme.RequestifyTheme

@OptIn(ExperimentalTestApi::class)
class ActionMenuTest {
    private val labels = (1..6).map { "Action $it" }

    private var button by mutableStateOf(DpOffset.Zero)
    private var expanded by mutableStateOf(false)

    /** The labels of the items that ran their action, in order. */
    private val picked = mutableListOf<String>()

    /** A 48 dp button at [button] that opens a menu of [labels]. */
    private fun ComposeUiTest.showMenuButton() = setContent {
        RequestifyTheme(BrandSeed, dark = true) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.offset(button.x, button.y)) {
                    IconButton(onClick = { expanded = true }, Modifier.size(48.dp)) { Icon(AppIcons.MoreVert, "Open") }
                    ActionMenu(expanded, onDismiss = { expanded = false }, labels.map { MenuAction(it, AppIcons.Block) { picked += it } })
                }
            }
        }
    }

    private fun ComposeUiTest.open() {
        onNodeWithContentDescription("Open").performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.close() {
        expanded = false
        waitForIdle()
    }

    private fun ComposeUiTest.bounds(label: String): Rect = onNodeWithText(label).fetchSemanticsNode().boundsInWindow

    /** From the top of the first item to the bottom of the last one. */
    private fun ComposeUiTest.menuBounds(): Rect {
        val first = bounds(labels.first())
        val last = bounds(labels.last())
        return Rect(first.left, first.top, last.right, last.bottom)
    }

    @Test
    fun theMenuNeverCoversTheButtonThatOpensIt() = runDesktopComposeUiTest(width = 720, height = 640) {
        showMenuButton()
        val window = Rect(0f, 0f, 720f, 640f)
        for (x in listOf(0, 336, 672)) for (y in 0..592 step 37) {
            button = DpOffset(x.dp, y.dp)
            waitForIdle()
            open()
            val menu = menuBounds()
            val anchor = onNodeWithContentDescription("Open").fetchSemanticsNode().boundsInWindow
            assertTrue(!menu.overlaps(anchor), "the menu at $menu covers the button at $anchor")
            assertEquals(menu, menu.intersect(window), "the whole menu is in the window, for the button at $anchor")
            close()
        }
    }

    @Test
    fun anOpenMenuStaysWhereItOpenedWhenItsButtonMoves() = runDesktopComposeUiTest(width = 720, height = 640) {
        showMenuButton()
        button = DpOffset(400.dp, 40.dp)
        waitForIdle()
        open()
        val opened = menuBounds()

        button = DpOffset(400.dp, 108.dp)
        waitForIdle()
        assertEquals(opened, menuBounds())

        close()
        open()
        assertEquals(opened.translate(0f, 68f), menuBounds(), "opened again, it is at the button's new place")
    }

    /** A double-click's second click comes in the same frame at the soonest, and else while the menu fades out. */
    @Test
    fun aDoubleClickOnAnItemPicksItOnce() = runDesktopComposeUiTest(width = 720, height = 640) {
        showMenuButton()
        for (gapMs in listOf(0L, 16L, 32L, 64L, 130L)) {
            picked.clear()
            open()
            mainClock.autoAdvance = false
            val item = bounds("Action 2").center
            clickInMenu(item)
            mainClock.advanceTimeBy(gapMs)
            clickInMenu(item)
            mainClock.autoAdvance = true
            waitForIdle()
            assertEquals(listOf("Action 2"), picked, "clicked again after $gapMs ms")
        }
    }

    /** Clicks at [position] while a menu is open or fading out; it does nothing once that is gone. */
    private fun ComposeUiTest.clickInMenu(position: Offset) {
        val roots = onAllNodes(isRoot())
        if (roots.fetchSemanticsNodes().size > 1) roots[1].performMouseInput { click(position) }
    }
}
