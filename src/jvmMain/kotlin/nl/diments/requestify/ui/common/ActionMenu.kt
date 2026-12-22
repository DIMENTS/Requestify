package nl.diments.requestify.ui.common

import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.DropdownMenuPopupPositionProvider
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuAnchorPosition
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection

/** One entry of an [ActionMenu]. */
class MenuAction(val label: String, val icon: ImageVector, val onClick: () -> Unit)

/**
 * An Expressive menu: one group of connected items (rounded outside, tighter between them), each with its icon.
 * Place it inside the box of the button that opens it: it never covers that button, and stays where it opened when the
 * button moves. Picking an item closes the menu, then runs its action, once: a menu that fades out takes no clicks.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ActionMenu(expanded: Boolean, onDismiss: () -> Unit, actions: List<MenuAction>) {
    val belowOrAbove = MenuDefaults.rememberDropdownMenuPopupPositionProvider(MenuAnchorPosition.Below)
    val beside = MenuDefaults.rememberDropdownMenuPopupPositionProvider(MenuAnchorPosition.Left)
    val position = remember(belowOrAbove, beside) { ActionMenuPosition(belowOrAbove, beside) }
    val picked = remember(expanded) { mutableStateOf(!expanded) } // nothing can be picked from a menu that is not open
    DropdownMenuPopup(expanded = expanded, onDismissRequest = onDismiss, popupPositionProvider = position) {
        DisposableEffect(position) { onDispose(position::forget) }
        DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
            actions.forEachIndexed { index, action ->
                DropdownMenuItem(
                    text = { Text(action.label) },
                    onClick = {
                        if (!picked.value) {
                            picked.value = true
                            onDismiss()
                            action.onClick()
                        }
                    },
                    shape = itemShape(index, actions.size),
                    leadingIcon = { Icon(action.icon, contentDescription = null) },
                )
            }
        }
    }
}

/**
 * Where an [ActionMenu] opens: [belowOrAbove] its button and, without the room for that, [beside] it. Never over the
 * button, where the second click of a double-click would pick an item. An open menu stays where it is when its button
 * moves, so no other item slides under the pointer; only a window with another size places it anew.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private class ActionMenuPosition(
    private val belowOrAbove: DropdownMenuPopupPositionProvider,
    private val beside: DropdownMenuPopupPositionProvider,
) : DropdownMenuPopupPositionProvider {
    private var used by mutableStateOf(belowOrAbove)
    private var opened: Opened? = null

    private class Opened(val windowSize: IntSize, val menu: IntRect)

    override val transformOrigin: TransformOrigin get() = used.transformOrigin

    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        opened?.let { if (it.windowSize == windowSize && it.menu.size == popupContentSize) return it.menu.topLeft }
        fun place(at: DropdownMenuPopupPositionProvider): IntRect {
            used = at
            return IntRect(at.calculatePosition(anchorBounds, windowSize, layoutDirection, popupContentSize), popupContentSize)
        }
        val menu = place(belowOrAbove).takeUnless { it.overlaps(anchorBounds) } ?: place(beside)
        opened = Opened(windowSize, menu)
        return menu.topLeft
    }

    /** The menu is closed: it opens at its button's place of that moment. */
    fun forget() {
        opened = null
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun itemShape(index: Int, count: Int): Shape = when {
    count == 1 -> MenuDefaults.standaloneItemShape
    index == 0 -> MenuDefaults.leadingItemShape
    index == count - 1 -> MenuDefaults.trailingItemShape
    else -> MenuDefaults.middleItemShape
}
