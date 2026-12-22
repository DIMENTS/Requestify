package nl.diments.requestify.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.flow.StateFlow
import nl.diments.requestify.core.overlay.OVERLAY_PORT
import nl.diments.requestify.core.overlay.OverlayStatus
import nl.diments.requestify.core.settings.OverlayLayout
import nl.diments.requestify.core.settings.OverlaySettings
import nl.diments.requestify.core.settings.OverlayVisibility
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.overlay_add
import nl.diments.requestify.resources.overlay_add_hint
import nl.diments.requestify.resources.overlay_copy_link
import nl.diments.requestify.resources.overlay_enabled
import nl.diments.requestify.resources.overlay_enabled_hint
import nl.diments.requestify.resources.overlay_hide_donors
import nl.diments.requestify.resources.overlay_hide_donors_hint
import nl.diments.requestify.resources.overlay_layout
import nl.diments.requestify.resources.overlay_layout_compact
import nl.diments.requestify.resources.overlay_layout_large
import nl.diments.requestify.resources.overlay_port_taken
import nl.diments.requestify.resources.overlay_preview
import nl.diments.requestify.resources.overlay_retry
import nl.diments.requestify.resources.overlay_show_next
import nl.diments.requestify.resources.overlay_step_link
import nl.diments.requestify.resources.overlay_step_size
import nl.diments.requestify.resources.overlay_step_source
import nl.diments.requestify.resources.overlay_title
import nl.diments.requestify.resources.overlay_visibility
import nl.diments.requestify.resources.overlay_visibility_always
import nl.diments.requestify.resources.overlay_visibility_always_hint
import nl.diments.requestify.resources.overlay_visibility_song
import nl.diments.requestify.resources.overlay_visibility_song_hint
import nl.diments.requestify.resources.save_failed
import nl.diments.requestify.ui.common.AppIcons
import nl.diments.requestify.ui.common.ProblemBanner
import nl.diments.requestify.ui.setup.ButtonIcon
import nl.diments.requestify.ui.setup.CopyableText
import nl.diments.requestify.ui.setup.StepBadge
import nl.diments.requestify.ui.setup.StepBadgeSize
import nl.diments.requestify.ui.theme.Spacing
import nl.diments.requestify.ui.theme.appear
import nl.diments.requestify.ui.theme.disappear
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** The switches of [OverlayCard], for tests. */
const val OVERLAY_ENABLED_TAG = "overlay-enabled"
const val OVERLAY_NEXT_TAG = "overlay-next"
const val OVERLAY_HIDE_DONORS_TAG = "overlay-hide-donors"

/** Settings → Overlay voor OBS: the streamer's choices, the page's fixed link and how its server stands. */
class OverlaySetupViewModel(
    private val store: SettingsStore,
    val status: StateFlow<OverlayStatus>,
    val retry: () -> Unit,
    private val openUrl: (String) -> Unit,
    port: Int = OVERLAY_PORT,
) {
    val settings: StateFlow<Settings> get() = store.settings

    /** What goes in OBS. It never changes, so a source stays right. */
    val link = "http://127.0.0.1:$port/overlay"

    /** False, with nothing changed, while the saved settings could not be read yet. */
    fun change(f: (OverlaySettings) -> OverlaySettings): Boolean = store.tryUpdate { it.copy(overlay = f(it.overlay)) }

    /** The page in the browser, with an example while nothing plays. */
    fun openPreview() = openUrl("$link?preview=1")
}

/**
 * Settings → Overlay voor OBS. Off, it is one switch; on, it opens up to the choices and how to add the page in OBS.
 * When another program has the port the card says so: the link stays what it is, as it is in OBS already.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OverlayCard(vm: OverlaySetupViewModel) {
    val settings by vm.settings.collectAsState()
    val status by vm.status.collectAsState()
    val overlay = settings.overlay
    val motion = MaterialTheme.motionScheme
    var saveFailed by remember { mutableStateOf(false) }
    fun save(change: (OverlaySettings) -> OverlaySettings) {
        saveFailed = !vm.change(change)
    }
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(Spacing.xl)) {
            Text(stringResource(Res.string.overlay_title), style = MaterialTheme.typography.titleLargeEmphasized)
            AnimatedVisibility(visible = saveFailed, enter = motion.appear(), exit = motion.disappear()) {
                ProblemBanner(stringResource(Res.string.save_failed), Modifier.padding(top = Spacing.xl))
            }
            Column(Modifier.padding(top = Spacing.xl)) {
                SwitchSetting(Res.string.overlay_enabled, OVERLAY_ENABLED_TAG, overlay.enabled, hint = Res.string.overlay_enabled_hint) { on ->
                    save { it.copy(enabled = on) }
                }
            }
            AnimatedVisibility(visible = overlay.enabled, enter = motion.appear(), exit = motion.disappear()) {
                Column(Modifier.padding(top = Spacing.xl)) {
                    AnimatedVisibility(visible = status is OverlayStatus.PortTaken, enter = motion.appear(), exit = motion.disappear()) {
                        // The port stays the one that was taken while the notice closes up.
                        val port = remember { (vm.status.value as? OverlayStatus.PortTaken)?.port ?: OVERLAY_PORT }
                        PortTaken(port, vm.retry)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xl)) {
                        Choices(overlay, ::save)
                        HowToAdd(vm, overlay.layout, running = status is OverlayStatus.Running)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PortTaken(port: Int, retry: () -> Unit) {
    Column(Modifier.padding(bottom = Spacing.xl), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        ProblemBanner(stringResource(Res.string.overlay_port_taken, port))
        Button(onClick = retry, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.overlay_retry)) }
    }
}

@Composable
private fun Choices(overlay: OverlaySettings, save: ((OverlaySettings) -> OverlaySettings) -> Unit) {
    Setting(Res.string.overlay_layout) {
        ChoiceGroup(
            options = OverlayLayout.entries,
            selected = overlay.layout,
            label = {
                when (it) {
                    OverlayLayout.Compact -> Res.string.overlay_layout_compact
                    OverlayLayout.Large -> Res.string.overlay_layout_large
                }
            },
            onSelect = { layout -> save { it.copy(layout = layout) } },
        )
    }
    Setting(
        Res.string.overlay_visibility,
        hint = when (overlay.visibility) {
            OverlayVisibility.Always -> Res.string.overlay_visibility_always_hint
            OverlayVisibility.PerSong -> Res.string.overlay_visibility_song_hint
        },
    ) {
        ChoiceGroup(
            options = OverlayVisibility.entries,
            selected = overlay.visibility,
            label = {
                when (it) {
                    OverlayVisibility.Always -> Res.string.overlay_visibility_always
                    OverlayVisibility.PerSong -> Res.string.overlay_visibility_song
                }
            },
            onSelect = { visibility -> save { it.copy(visibility = visibility) } },
        )
    }
    SwitchSetting(Res.string.overlay_show_next, OVERLAY_NEXT_TAG, overlay.showNext) { on -> save { it.copy(showNext = on) } }
    SwitchSetting(
        Res.string.overlay_hide_donors,
        OVERLAY_HIDE_DONORS_TAG,
        overlay.hideDonorNames,
        hint = Res.string.overlay_hide_donors_hint,
    ) { on -> save { it.copy(hideDonorNames = on) } }
}

/** A [Setting] that is on or off. Its [title] is the switch's name too: a screen reader reads the switch by itself. */
@Composable
private fun SwitchSetting(title: StringResource, tag: String, checked: Boolean, hint: StringResource? = null, onChange: (Boolean) -> Unit) {
    val name = stringResource(title)
    Setting(title, hint = hint) {
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            modifier = Modifier.testTag(tag).semantics { contentDescription = name },
        )
    }
}

/** The steps in OBS, with the link and the size of the chosen [layout], and the preview (only when there is a page). */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HowToAdd(vm: OverlaySetupViewModel, layout: OverlayLayout, running: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.l)) {
        Text(stringResource(Res.string.overlay_add), style = MaterialTheme.typography.titleMediumEmphasized)
        Step(1, stringResource(Res.string.overlay_step_source))
        Step(2, stringResource(Res.string.overlay_step_link)) { CopyableText(vm.link, Res.string.overlay_copy_link) }
        Step(3, stringResource(Res.string.overlay_step_size, layout.width, layout.height))
        Text(
            stringResource(Res.string.overlay_add_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FilledTonalButton(onClick = vm::openPreview, enabled = running, shapes = ButtonDefaults.shapes()) {
            ButtonIcon(AppIcons.OpenInNew)
            Text(stringResource(Res.string.overlay_preview))
        }
    }
}

@Composable
private fun Step(number: Int, text: String, content: @Composable () -> Unit = {}) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        StepBadge(number, done = false)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Row(Modifier.heightIn(min = StepBadgeSize), verticalAlignment = Alignment.CenterVertically) {
                Text(text, style = MaterialTheme.typography.bodyLarge)
            }
            content()
        }
    }
}
