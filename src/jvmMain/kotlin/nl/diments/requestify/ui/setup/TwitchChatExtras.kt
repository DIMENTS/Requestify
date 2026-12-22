package nl.diments.requestify.ui.setup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.twitch_ping_hint
import nl.diments.requestify.resources.twitch_ping_title
import nl.diments.requestify.ui.rules.RowDivider
import org.jetbrains.compose.resources.stringResource

/** What chat can do besides requests, one row with a switch each; all off until the streamer wants it. */
@Composable
internal fun TwitchChatExtras(vm: TwitchSetupViewModel) {
    val settings by vm.settings.collectAsState()
    val twitch = settings.twitch
    SourceRow(
        title = stringResource(Res.string.twitch_ping_title),
        hint = stringResource(Res.string.twitch_ping_hint),
        checked = twitch.songStartPing,
        onCheckedChange = vm::onSongStartPing,
    ) {}
    RowDivider()
}
