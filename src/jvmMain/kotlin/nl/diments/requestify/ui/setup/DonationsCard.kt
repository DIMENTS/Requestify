package nl.diments.requestify.ui.setup

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.util.Locale
import nl.diments.requestify.core.donations.DonationStatus
import nl.diments.requestify.core.settings.DonationSourceKind
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.donations_donolink_help
import nl.diments.requestify.resources.donations_intro
import nl.diments.requestify.resources.donations_jwt_label
import nl.diments.requestify.resources.donations_key_expires_in
import nl.diments.requestify.resources.donations_key_expires_in_hours
import nl.diments.requestify.resources.donations_key_expires_in_one_day
import nl.diments.requestify.resources.donations_key_label
import nl.diments.requestify.resources.donations_key_refused_donolink
import nl.diments.requestify.resources.donations_key_refused_streamelements
import nl.diments.requestify.resources.donations_key_saved
import nl.diments.requestify.resources.donations_key_valid_until
import nl.diments.requestify.resources.donations_linked
import nl.diments.requestify.resources.donations_minimum
import nl.diments.requestify.resources.donations_minimum_hint_donolink
import nl.diments.requestify.resources.donations_minimum_hint_streamelements
import nl.diments.requestify.resources.donations_minimum_hint_streamelements_unknown
import nl.diments.requestify.resources.donations_minimum_invalid
import nl.diments.requestify.resources.donations_no_catch_up
import nl.diments.requestify.resources.donations_none
import nl.diments.requestify.resources.donations_open_dashboard
import nl.diments.requestify.resources.donations_save_test
import nl.diments.requestify.resources.donations_streamelements_help
import nl.diments.requestify.resources.donations_test_failed
import nl.diments.requestify.resources.donations_test_rate_limited
import nl.diments.requestify.resources.donations_testing
import nl.diments.requestify.resources.donations_title
import nl.diments.requestify.resources.save_failed
import nl.diments.requestify.ui.common.formatShortDate
import nl.diments.requestify.ui.common.PlatformLogo
import nl.diments.requestify.ui.common.PlatformMark
import nl.diments.requestify.ui.theme.Spacing
import nl.diments.requestify.ui.theme.fadeThrough
import nl.diments.requestify.ui.theme.sizeTransform
import org.jetbrains.compose.resources.stringResource

/**
 * Connections → Donations: the one donation platform (none, DonoLink or StreamElements), its key with a live test,
 * and the minimum per request. A DonoLink key shows who it belongs to and until when it works; StreamElements says
 * that tips made while Requestify is off are not picked up.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DonationsCard(vm: DonationsSetupViewModel) {
    val state by vm.state.collectAsState()
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(Spacing.xl), verticalArrangement = Arrangement.spacedBy(Spacing.l)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PlatformLogo(PlatformMark.Donations, Modifier.padding(end = Spacing.m))
                Text(stringResource(Res.string.donations_title), style = MaterialTheme.typography.titleLargeEmphasized)
                Box(Modifier.weight(1f))
                val motion = MaterialTheme.motionScheme
                AnimatedVisibility(
                    visible = state.kind != DonationSourceKind.None,
                    enter = fadeIn(motion.defaultEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.8f),
                    exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.8f),
                ) {
                    ConnectionBadge(
                        when (state.health.status) {
                            DonationStatus.Connected -> LoginStatus.Connected
                            DonationStatus.KeyRefused ->
                                if (state.kind == DonationSourceKind.StreamElements) LoginStatus.TokenRefused else LoginStatus.KeyRefused
                            else -> LoginStatus.NotConnected
                        },
                    )
                }
            }
            DonationsSetupContent(state, vm)
        }
    }
}

/**
 * What the donations setup asks (the platform, its key, the minimum), shared by the card and the welcome wizard.
 * [onChoseNone]: the wizard moves on when "Geen" is chosen, like "Later doen".
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun DonationsSetupContent(state: DonationsCardState, vm: DonationsSetupViewModel, onChoseNone: (() -> Unit)? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.l)) {
        Text(
            stringResource(Res.string.donations_intro, state.requestCommand),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SourceChoice(state.kind) { kind ->
            vm.choose(kind)
            if (kind == DonationSourceKind.None) onChoseNone?.invoke()
        }
        // The setup grows open when a platform is chosen, closes for "Geen", and fades through between the two platforms.
        val motion = MaterialTheme.motionScheme
        AnimatedContent(
            targetState = state.kind,
            transitionSpec = { motion.fadeThrough() using motion.sizeTransform(clip = true) },
            modifier = Modifier.fillMaxWidth(), // only the height changes: the setup grows open downward
        ) { kind ->
            // The leaving platform keeps its own texts while it fades.
            if (kind != DonationSourceKind.None) Setup(state.copy(kind = kind), vm)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SourceChoice(selected: DonationSourceKind, onSelect: (DonationSourceKind) -> Unit) {
    val all = DonationSourceKind.entries
    Row(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        all.forEachIndexed { index, kind ->
            ToggleButton(
                checked = selected == kind,
                onCheckedChange = { onSelect(kind) },
                shapes = when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    all.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                modifier = Modifier.semantics { role = Role.RadioButton },
            ) {
                Text(
                    when (kind) {
                        DonationSourceKind.None -> stringResource(Res.string.donations_none)
                        DonationSourceKind.DonoLink -> "DonoLink"
                        DonationSourceKind.StreamElements -> "StreamElements"
                    },
                )
            }
        }
    }
}

@Composable
private fun Setup(state: DonationsCardState, vm: DonationsSetupViewModel) {
    val streamElements = state.kind == DonationSourceKind.StreamElements
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Text(
            stringResource(if (streamElements) Res.string.donations_streamelements_help else Res.string.donations_donolink_help),
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = vm::openDashboard, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.donations_open_dashboard)) }

        var key by remember(state.kind) { mutableStateOf("") }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = key,
                onValueChange = { key = it },
                singleLine = true,
                label = { Text(stringResource(if (streamElements) Res.string.donations_jwt_label else Res.string.donations_key_label)) },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    vm.pasteKey(key)
                    key = ""
                },
                enabled = key.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(Res.string.donations_save_test)) }
        }

        KeyStatus(state)

        MinimumField(state, vm)

        if (streamElements && !state.health.canCatchUp) {
            Text(stringResource(Res.string.donations_no_catch_up), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun KeyStatus(state: DonationsCardState) {
    val scheme = MaterialTheme.colorScheme
    val streamElements = state.kind == DonationSourceKind.StreamElements
    val refused = state.test == DonationTest.Refused || state.health.status == DonationStatus.KeyRefused
    val (text, problem) = when {
        refused -> stringResource(
            if (streamElements) Res.string.donations_key_refused_streamelements else Res.string.donations_key_refused_donolink,
        ) to true
        state.test == DonationTest.Testing -> stringResource(Res.string.donations_testing) to false
        state.test is DonationTest.Failed -> {
            val platform = if (streamElements) "StreamElements" else "DonoLink"
            when (state.test.problem) {
                DonationTestProblem.SaveFailed -> stringResource(Res.string.save_failed)
                DonationTestProblem.RateLimited -> stringResource(Res.string.donations_test_rate_limited, platform)
                DonationTestProblem.Unreachable -> stringResource(Res.string.donations_test_failed, platform)
            } to true
        }
        state.test is DonationTest.Ok -> {
            val linked = stringResource(Res.string.donations_linked, state.test.name)
            val expiry = keyExpiry(state, state.test.keyExpiresAtEpochMs)
            if (expiry == null) linked to false else "$linked · ${expiry.first}" to expiry.second
        }
        // Not tested in this run, e.g. after a restart: the source itself knows until when the key works.
        state.hasKey -> {
            val saved = stringResource(Res.string.donations_key_saved)
            val expiry = keyExpiry(state, state.health.keyExpiresAtEpochMs)
            if (expiry == null) saved to false else "$saved ${expiry.first}" to expiry.second
        }
        else -> return
    }
    Text(text, style = MaterialTheme.typography.bodyMedium, color = if (problem) scheme.error else scheme.onSurfaceVariant)
}

/** Until when the key works, and whether that is soon enough to be a problem; null when it is not known. */
@Composable
private fun keyExpiry(state: DonationsCardState, expiresAtEpochMs: Long?): Pair<String, Boolean>? {
    val days = state.keyDaysLeft
    return when {
        days != null && days <= 7 -> when (days) {
            0 -> stringResource(Res.string.donations_key_expires_in_hours)
            1 -> stringResource(Res.string.donations_key_expires_in_one_day)
            else -> stringResource(Res.string.donations_key_expires_in, days)
        } to true
        expiresAtEpochMs != null -> stringResource(Res.string.donations_key_valid_until, formatShortDate(expiresAtEpochMs)) to false
        else -> null
    }
}

@Composable
private fun MinimumField(state: DonationsCardState, vm: DonationsSetupViewModel) {
    val locale = Locale.getDefault()
    var text by remember(state.kind) { mutableStateOf(formatAmount(state.minimumCents, locale)) }
    var invalid by remember(state.kind) { mutableStateOf(false) }
    val streamElements = state.kind == DonationSourceKind.StreamElements
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            val cents = parseCents(it, locale)
            invalid = cents == null || !vm.setMinimum(cents)
        },
        singleLine = true,
        isError = invalid,
        label = { Text(stringResource(Res.string.donations_minimum)) },
        supportingText = {
            Text(
                stringResource(
                    when {
                        invalid -> Res.string.donations_minimum_invalid
                        streamElements && state.currencyKnown -> Res.string.donations_minimum_hint_streamelements
                        streamElements -> Res.string.donations_minimum_hint_streamelements_unknown
                        else -> Res.string.donations_minimum_hint_donolink
                    },
                ),
            )
        },
        modifier = Modifier.width(240.dp),
    )
}

private fun formatAmount(cents: Long, locale: Locale): String = NumberFormat.getNumberInstance(locale).apply {
    minimumFractionDigits = 2
    maximumFractionDigits = 2
    isGroupingUsed = false
}.format(BigDecimal.valueOf(cents, 2))

/** Whole groups of three digits, as in "1.000" or "1,000,000.50", with either separator for the thousands. */
private val GroupedAmount = Regex("""([1-9]\d{0,2}(?:([.,])\d{3})(?:\2\d{3})*)(?:(?!\2)[.,](\d*))?""")
private val PlainAmount = Regex("""(\d*)(?:[.,](\d*))?""")

/**
 * "1,50", "1.50", "2" or "1.000,50" as cents, in every language; null when it is no amount. Only a lone separator
 * before three digits ("1.000") depends on [locale]: it is the thousands separator where that is what the language
 * uses it for, else the decimal one.
 */
internal fun parseCents(text: String, locale: Locale): Long? {
    // Some languages separate the thousands with a space or an apostrophe, which cannot mean anything else.
    val typed = text.filterNot { it.isWhitespace() || it == '\'' || it == '’' }
    if (typed.none { it.isDigit() }) return null
    val thousands = DecimalFormatSymbols.getInstance(locale).groupingSeparator
    val grouped = GroupedAmount.matchEntire(typed)?.takeIf { typed.count { c -> c == '.' || c == ',' } > 1 || thousands in typed }
    val (whole, decimals) = if (grouped != null) {
        grouped.groupValues[1].filter { it.isDigit() } to grouped.groupValues[3]
    } else {
        val plain = PlainAmount.matchEntire(typed) ?: return null
        plain.groupValues[1] to plain.groupValues[2]
    }
    val cents = BigDecimal("0$whole.${decimals}0").movePointRight(2).setScale(0, RoundingMode.HALF_UP)
    return if (cents > BigDecimal.valueOf(Long.MAX_VALUE)) null else cents.toLong()
}
