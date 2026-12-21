package nl.diments.requestify.ui.common

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember

/**
 * Keeps a list that is at its very top there when another row comes first ([firstKey], the key of the list's first
 * item, changes). A lazy list stays with the row it showed first, so a new row above that one would land out of view.
 * A list that was scrolled down keeps its place, and so does one that is not [enabled].
 */
@Composable
fun KeepTopInView(state: LazyListState, firstKey: Any, enabled: Boolean = true) {
    val previous = remember(state) { FirstKey(firstKey) }
    // After composition and before the next measure, so the position read here is the one before the change.
    SideEffect {
        val changed = previous.key != firstKey
        previous.key = firstKey
        if (changed && enabled && state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0) {
            state.requestScrollToItem(0)
        }
    }
}

/** Not snapshot state: only the side effect reads and writes it. */
private class FirstKey(var key: Any)
