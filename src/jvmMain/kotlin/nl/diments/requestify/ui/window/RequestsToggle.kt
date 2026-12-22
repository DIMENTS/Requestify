package nl.diments.requestify.ui.window

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import nl.diments.requestify.core.stream.GateStatus
import nl.diments.requestify.core.stream.RequestsMode
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.requests_closed
import nl.diments.requestify.resources.requests_last_round
import nl.diments.requestify.resources.requests_live_closed
import nl.diments.requestify.resources.requests_live_last_round
import nl.diments.requestify.resources.requests_live_open
import nl.diments.requestify.resources.requests_menu
import nl.diments.requestify.resources.requests_menu_closed_hint
import nl.diments.requestify.resources.requests_menu_last_round_hint
import nl.diments.requestify.resources.requests_menu_open_hint
import nl.diments.requestify.resources.requests_offline_closed
import nl.diments.requestify.resources.requests_offline_last_round
import nl.diments.requestify.resources.requests_offline_open
import nl.diments.requestify.resources.requests_open
import nl.diments.requestify.resources.requests_tip_clear_waits
import nl.diments.requestify.resources.requests_tip_clears_at
import nl.diments.requestify.resources.requests_tip_follows_closed
import nl.diments.requestify.resources.requests_tip_follows_open
import nl.diments.requestify.resources.requests_tip_last_round
import nl.diments.requestify.resources.requests_tip_manual
import nl.diments.requestify.resources.requests_tip_plain_closed
import nl.diments.requestify.resources.requests_tip_plain_open
import nl.diments.requestify.ui.common.AppIcons
import org.jetbrains.compose.resources.stringResource

/** The outer corners while the queue plays: a rounded square next to the closed state's pill. */
private val OpenCorner = 10.dp

/** The menu's arrow is narrower than its Material size: the title bar has little room in the smallest window. */
private val ArrowWidth = 30.dp

private val ArrowIconSize = 20.dp

/**
 * Opens and closes requests, in the title bar: an Expressive split button. A click on the button itself opens or
 * closes; the arrow attached to it opens a menu with all three states ([onMode]), the last round among them. Open is
 * filled `primary` with a rounded-square shape, the last round is filled `tertiaryContainer` with the same shape,
 * closed is outlined with a pill shape, and both parts fade and morph between them with the motion scheme's specs.
 * With Twitch the label says whether the stream is live as well as how requests stand; a tooltip explains why they
 * stand so, and when the free requests will be cleared.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RequestsToggle(status: GateStatus, onToggle: () -> Unit, modifier: Modifier = Modifier, onMode: (RequestsMode) -> Unit = {}) {
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val label = stringResource(status.labelResource())
    val tip = tooltipText(status)
    val mode = status.mode
    val pill = ButtonDefaults.ExtraSmallContainerHeight / 2
    // The states fade and morph into each other (the button itself would switch them in one frame).
    val corner by animateDpAsState(if (mode == RequestsMode.Closed) pill else OpenCorner, motion.defaultSpatialSpec())
    val container by animateColorAsState(
        when (mode) {
            RequestsMode.Open -> scheme.primary
            RequestsMode.LastRound -> scheme.tertiaryContainer
            RequestsMode.Closed -> Color.Transparent
        },
        motion.defaultEffectsSpec(),
    )
    val content by animateColorAsState(
        when (mode) {
            RequestsMode.Open -> scheme.onPrimary
            RequestsMode.LastRound -> scheme.onTertiaryContainer
            RequestsMode.Closed -> scheme.onSurfaceVariant
        },
        motion.defaultEffectsSpec(),
    )
    val outline by animateColorAsState(if (mode == RequestsMode.Closed) scheme.outline else Color.Transparent, motion.defaultEffectsSpec())
    val border = BorderStroke(1.dp, outline)
    val inner = SplitButtonDefaults.ExtraSmallInnerCornerSize
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(SplitButtonDefaults.Spacing), verticalAlignment = Alignment.CenterVertically) {
        val outer = CornerSize(corner)
        val shape = RoundedCornerShape(topStart = outer, topEnd = inner, bottomEnd = inner, bottomStart = outer)
        val pressed = CornerSize(OpenCorner)
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text(tip) } },
            state = rememberTooltipState(),
        ) {
            ToggleButton(
                checked = status.open,
                onCheckedChange = { onToggle() },
                modifier = Modifier.height(ButtonDefaults.ExtraSmallContainerHeight),
                shapes = ToggleButtonDefaults.shapes(
                    shape = shape,
                    pressedShape = RoundedCornerShape(topStart = pressed, topEnd = inner, bottomEnd = inner, bottomStart = pressed),
                    checkedShape = shape,
                ),
                colors = ToggleButtonDefaults.toggleButtonColors(
                    containerColor = container,
                    contentColor = content,
                    checkedContainerColor = container,
                    checkedContentColor = content,
                ),
                border = border,
                contentPadding = ButtonDefaults.ExtraSmallContentPadding,
            ) {
                Icon(mode.icon(), contentDescription = null, modifier = Modifier.size(ButtonDefaults.ExtraSmallIconSize))
                Spacer(Modifier.width(ButtonDefaults.ExtraSmallIconSpacing))
                Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
        ModeMenuArrow(mode, onMode, corner, container, content, border)
    }
}

/** The arrow attached to the button, with the menu it opens. The side at the button rounds off while the menu is open. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ModeMenuArrow(
    mode: RequestsMode,
    onMode: (RequestsMode) -> Unit,
    corner: Dp,
    container: Color,
    content: Color,
    border: BorderStroke,
) {
    val motion = MaterialTheme.motionScheme
    var expanded by remember { mutableStateOf(false) }
    val label = stringResource(Res.string.requests_menu)
    // Zero with the menu closed: then the corner is that of every split button this size.
    val round by animateFloatAsState(if (expanded) 1f else 0f, motion.fastSpatialSpec())
    val inner = lerp(ArrowInnerCorner, corner, round.coerceIn(0f, 1f))
    Box {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Button(
                onClick = { expanded = true },
                modifier = Modifier.size(ArrowWidth, ButtonDefaults.ExtraSmallContainerHeight).semantics {
                    contentDescription = label
                    role = Role.DropdownList
                },
                shapes = ButtonDefaults.shapes(
                    shape = RoundedCornerShape(topStart = inner, topEnd = corner, bottomEnd = corner, bottomStart = inner),
                    pressedShape = RoundedCornerShape(topStart = inner, topEnd = OpenCorner, bottomEnd = OpenCorner, bottomStart = inner),
                ),
                colors = ButtonDefaults.buttonColors(containerColor = container, contentColor = content),
                border = border,
                contentPadding = PaddingValues(),
            ) {
                Icon(AppIcons.ArrowDropDown, contentDescription = null, modifier = Modifier.size(ArrowIconSize))
            }
        }
        DropdownMenuPopup(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
                val all = RequestsMode.entries
                val scheme = MaterialTheme.colorScheme
                // Not Material's tertiary for the current one: that colour stands for the last round here.
                val colors = MenuDefaults.selectableItemColors(
                    selectedContainerColor = scheme.secondaryContainer,
                    selectedTextColor = scheme.onSecondaryContainer,
                    selectedLeadingIconColor = scheme.onSecondaryContainer,
                    selectedTrailingIconColor = scheme.onSecondaryContainer,
                )
                all.forEachIndexed { index, each ->
                    DropdownMenuItem(
                        selected = each == mode,
                        onClick = {
                            expanded = false
                            onMode(each)
                        },
                        text = { Text(stringResource(each.menuLabel())) },
                        shapes = MenuDefaults.itemShape(index, all.size),
                        leadingIcon = { Icon(each.icon(), contentDescription = null) },
                        selectedLeadingIcon = { Icon(each.icon(), contentDescription = null) },
                        trailingIcon = { if (each == mode) Icon(AppIcons.Check, contentDescription = null) else Box(Modifier.size(24.dp)) },
                        supportingText = { Text(stringResource(each.menuHint()), style = MaterialTheme.typography.bodySmall) },
                        colors = colors,
                    )
                }
            }
        }
    }
}

/** The same as [SplitButtonDefaults.ExtraSmallInnerCornerSize], as a length that can be animated. */
private val ArrowInnerCorner = 4.dp

private fun RequestsMode.icon() = when (this) {
    RequestsMode.Open -> AppIcons.CheckCircle
    RequestsMode.LastRound -> AppIcons.HourglassBottom
    RequestsMode.Closed -> AppIcons.DoNotDisturb
}

private fun RequestsMode.menuLabel() = when (this) {
    RequestsMode.Open -> Res.string.requests_open
    RequestsMode.LastRound -> Res.string.requests_last_round
    RequestsMode.Closed -> Res.string.requests_closed
}

private fun RequestsMode.menuHint() = when (this) {
    RequestsMode.Open -> Res.string.requests_menu_open_hint
    RequestsMode.LastRound -> Res.string.requests_menu_last_round_hint
    RequestsMode.Closed -> Res.string.requests_menu_closed_hint
}

private fun GateStatus.labelResource() = when {
    twitch && live -> when (mode) {
        RequestsMode.Open -> Res.string.requests_live_open
        RequestsMode.LastRound -> Res.string.requests_live_last_round
        RequestsMode.Closed -> Res.string.requests_live_closed
    }
    twitch -> when (mode) {
        RequestsMode.Open -> Res.string.requests_offline_open
        RequestsMode.LastRound -> Res.string.requests_offline_last_round
        RequestsMode.Closed -> Res.string.requests_offline_closed
    }
    else -> mode.menuLabel()
}

private val ClearTime: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** Why the switch stands as it does, plus when the free requests will be cleared while that is pending. */
@Composable
internal fun tooltipText(status: GateStatus, zone: ZoneId = ZoneId.systemDefault()): String {
    val why = stringResource(
        when {
            status.mode == RequestsMode.LastRound -> Res.string.requests_tip_last_round
            status.twitch && status.manual -> Res.string.requests_tip_manual
            status.twitch && status.open -> Res.string.requests_tip_follows_open
            status.twitch -> Res.string.requests_tip_follows_closed
            status.open -> Res.string.requests_tip_plain_open
            else -> Res.string.requests_tip_plain_closed
        },
    )
    val clears = status.clearAtEpochMs
    val clearing = when {
        clears != null -> stringResource(
            Res.string.requests_tip_clears_at,
            remember(clears, zone) { ClearTime.format(Instant.ofEpochMilli(clears).atZone(zone)) },
        )
        status.clearPostponed -> stringResource(Res.string.requests_tip_clear_waits)
        else -> null
    }
    return if (clearing == null) why else "$why\n$clearing"
}
