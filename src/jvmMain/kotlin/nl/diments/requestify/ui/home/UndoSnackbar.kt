package nl.diments.requestify.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.home_removed
import nl.diments.requestify.resources.home_undo
import nl.diments.requestify.resources.home_undo_close
import nl.diments.requestify.ui.common.AppIcons
import nl.diments.requestify.ui.common.LocalAnnouncer
import org.jetbrains.compose.resources.stringResource

/** Something the streamer took off a list, called [title]. [restore] puts it back; [HomeViewModel] calls it once at most. */
class Undo(val title: String, internal val restore: () -> Unit)

internal const val UNDO_SNACKBAR_TAG = "undo-snackbar"

/** Material's widest snackbar. */
private val MaxWidth = 600.dp

/** How long a new snackbar takes no clicks: the longest a double-click takes on Windows. */
private const val NO_CLICKS_MS = 500L

/**
 * Says what was removed, with a button to put it back, for as long as there is an [undo]. A next one takes its place.
 * While it is pointed at or has the focus, it is held ([onHeld]). After a removal with the keyboard the focus goes to Undo,
 * as the row that had it is gone; not while the streamer is [typing].
 *
 * It can come in right where the streamer clicked. So a pointer that rests there does not hold it, and it takes no clicks at
 * first ([NO_CLICKS_MS]): the second one of a double-click is not for it.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun UndoSnackbar(
    undo: Undo?,
    onUndo: (Undo) -> Unit,
    onClose: (Undo) -> Unit,
    onHeld: (Boolean) -> Unit,
    typing: Boolean,
    modifier: Modifier = Modifier,
) {
    var last by remember { mutableStateOf(undo) } // stays readable while it leaves
    if (undo != null) last = undo
    var pointedAt by remember(last) { mutableStateOf(false) }
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = undo != null,
        modifier = modifier.pointerInput(last) { awaitPointedAt { pointedAt = it } }, // outside of what slides
        enter = slideInVertically(motion.defaultSpatialSpec()) { it / 2 } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.fastSpatialSpec()) { it / 2 } + fadeOut(motion.fastEffectsSpec()),
    ) {
        val shown = last ?: return@AnimatedVisibility
        var focused by remember { mutableStateOf(false) }
        val held = undo != null && (pointedAt || focused)
        val currentOnHeld by rememberUpdatedState(onHeld)
        LaunchedEffect(held) { currentOnHeld(held) }
        DisposableEffect(Unit) { onDispose { currentOnHeld(false) } }

        var takesClicks by remember(shown) { mutableStateOf(false) }
        LaunchedEffect(shown) {
            delay(NO_CLICKS_MS)
            takesClicks = true
        }

        val text = stringResource(Res.string.home_removed, shown.title)
        val announce = LocalAnnouncer.current
        val undoButton = remember { FocusRequester() }
        val inputMode = LocalInputModeManager.current
        LaunchedEffect(shown) {
            announce(text)
            if (inputMode.inputMode == InputMode.Keyboard && !typing) undoButton.requestFocus()
        }
        Snackbar(
            modifier = Modifier
                .widthIn(max = MaxWidth)
                .testTag(UNDO_SNACKBAR_TAG)
                .onFocusChanged { focused = it.hasFocus }
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    dismiss {
                        onClose(shown)
                        true
                    }
                },
            shape = RoundedCornerShape(OuterCorner),
            action = {
                TextButton(
                    onClick = { if (takesClicks) onUndo(shown) },
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionContentColor),
                    modifier = Modifier.focusRequester(undoButton),
                ) {
                    Text(stringResource(Res.string.home_undo))
                }
            },
            dismissAction = {
                IconButton(
                    onClick = { if (takesClicks) onClose(shown) },
                    shapes = IconButtonDefaults.shapes(),
                    colors = IconButtonDefaults.iconButtonColors(contentColor = SnackbarDefaults.dismissActionContentColor),
                ) {
                    Icon(AppIcons.Close, contentDescription = stringResource(Res.string.home_undo_close))
                }
            },
        ) {
            Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Tells [onChange] whether the pointer is here, once it moved: one that was here all along is not pointing at anything. */
private suspend fun PointerInputScope.awaitPointedAt(onChange: (Boolean) -> Unit) = awaitPointerEventScope {
    var first: Offset? = null
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val position = event.changes.first().position
        when {
            event.type == PointerEventType.Exit -> onChange(false)
            first == null -> first = position
            position != first -> onChange(true)
        }
    }
}
