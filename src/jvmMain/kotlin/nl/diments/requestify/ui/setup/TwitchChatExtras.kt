package nl.diments.requestify.ui.setup

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import nl.diments.requestify.core.settings.TwitchSettings
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.rules_decrease
import nl.diments.requestify.resources.rules_increase
import nl.diments.requestify.resources.twitch_ping_hint
import nl.diments.requestify.resources.twitch_ping_title
import nl.diments.requestify.resources.twitch_vote_hint
import nl.diments.requestify.resources.twitch_vote_name_taken
import nl.diments.requestify.resources.twitch_vote_needed
import nl.diments.requestify.resources.twitch_vote_title
import nl.diments.requestify.ui.rules.RowDivider
import nl.diments.requestify.ui.rules.RowMinHeight
import nl.diments.requestify.ui.rules.RuleText
import nl.diments.requestify.ui.rules.Stepper
import nl.diments.requestify.ui.theme.Spacing
import nl.diments.requestify.ui.theme.appear
import nl.diments.requestify.ui.theme.disappear
import org.jetbrains.compose.resources.stringResource

/** What chat can do besides requests, one row with a switch each; all off until the streamer wants it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TwitchChatExtras(vm: TwitchSetupViewModel) {
    val settings by vm.settings.collectAsState()
    val commandErrors by vm.commandErrors.collectAsState()
    val twitch = settings.twitch
    val motion = MaterialTheme.motionScheme
    SourceRow(
        title = stringResource(Res.string.twitch_ping_title),
        hint = stringResource(Res.string.twitch_ping_hint),
        checked = twitch.songStartPing,
        onCheckedChange = vm::onSongStartPing,
    ) {}
    RowDivider()

    // Votes are chat commands: without those there is nothing to switch on.
    val voting = twitch.voteSkipEnabled && twitch.chatEnabled
    val nameTaken = commandErrors[CommandField.VoteSkip] == CommandError.GivesWay
    SourceRow(
        title = stringResource(Res.string.twitch_vote_title, twitch.commands.voteSkip),
        hint = if (nameTaken) {
            stringResource(Res.string.twitch_vote_name_taken, twitch.commands.voteSkip)
        } else {
            stringResource(Res.string.twitch_vote_hint)
        },
        checked = voting,
        enabled = twitch.chatEnabled,
        onCheckedChange = vm::onVoteSkipEnabled,
    ) {}
    AnimatedVisibility(visible = voting, enter = motion.appear(), exit = motion.disappear()) {
        VotesNeededRow(twitch.voteSkipVotes, vm::onVoteSkipVotes)
    }
    RowDivider()
}

@Composable
private fun VotesNeededRow(votes: Int, onVotes: (Int) -> Unit) {
    val title = stringResource(Res.string.twitch_vote_needed)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = RowMinHeight).padding(horizontal = Spacing.xl, vertical = Spacing.s),
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RuleText(title, null, Modifier.weight(1f))
        Stepper(
            value = votes.toString(),
            canDecrease = votes > TwitchSettings.MIN_SKIP_VOTES,
            canIncrease = votes < TwitchSettings.MAX_SKIP_VOTES,
            onDecrease = { onVotes(votes - 1) },
            onIncrease = { onVotes(votes + 1) },
            decreaseLabel = stringResource(Res.string.rules_decrease, title),
            increaseLabel = stringResource(Res.string.rules_increase, title),
        )
    }
}
