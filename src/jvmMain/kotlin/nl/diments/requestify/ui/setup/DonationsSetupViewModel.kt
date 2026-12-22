package nl.diments.requestify.ui.setup

import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nl.diments.requestify.core.health.clockTicks
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import nl.diments.requestify.core.donations.DonationStatus
import nl.diments.requestify.core.donations.DonationCursorStore
import nl.diments.requestify.core.donations.DonationHealth
import nl.diments.requestify.core.donations.donolink.DonoLinkFeed
import nl.diments.requestify.core.donations.donolink.DonoLinkResult
import nl.diments.requestify.core.donations.streamelements.SeResult
import nl.diments.requestify.core.donations.streamelements.StreamElementsApi
import nl.diments.requestify.core.donations.streamelements.refreshCurrency
import nl.diments.requestify.core.secrets.SecretKeys
import nl.diments.requestify.core.secrets.SecretStore
import nl.diments.requestify.core.settings.ChatCommandNames
import nl.diments.requestify.core.settings.DonationSourceKind
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore

/** The last test of the donation source's key. */
sealed interface DonationTest {
    data object Idle : DonationTest
    data object Testing : DonationTest

    /** The key works: it belongs to [name]; a DonoLink key stops working at [keyExpiresAtEpochMs]. */
    data class Ok(val name: String, val keyExpiresAtEpochMs: Long?) : DonationTest

    data object Refused : DonationTest

    /** The key could not be tested, or not even be saved. */
    data class Failed(val problem: DonationTestProblem) : DonationTest
}

/** Why a key was not tested; the card says it in its own words, never a technical message. */
enum class DonationTestProblem {
    /** The key could not be saved: the one from before, if any, is still the one in use. */
    SaveFailed,

    /** The platform asked to wait. The key is saved, and its source keeps trying. */
    RateLimited,

    /** The platform could not be reached or gave no usable answer. The key is saved, and its source keeps trying. */
    Unreachable,
}

/** What the Donations card shows. [keyDaysLeft]: whole days until the DonoLink key expires, when known. */
data class DonationsCardState(
    val kind: DonationSourceKind,
    val hasKey: Boolean,
    val test: DonationTest,
    val minimumCents: Long,
    val health: DonationHealth,
    val keyDaysLeft: Int?,
    /** False for StreamElements while its channel's currency is unknown: the minimum is then compared in each tip's currency. */
    val currencyKnown: Boolean = true,
    /** The name of the request command (`!sr`), without the `!`: with it a donation can ask for a song by name. */
    val requestCommand: String = ChatCommandNames().request,
)

/**
 * Whether the chosen source is known to work, for the welcome wizard's celebration: its key passed the test just now,
 * or a key saved before is connected. A key that is merely saved (still being tested, or refused) is not.
 */
fun DonationsCardState.confirmed(): Boolean =
    kind != DonationSourceKind.None && hasKey && health.status != DonationStatus.KeyRefused &&
        (test is DonationTest.Ok || (test == DonationTest.Idle && health.status == DonationStatus.Connected))

/**
 * The Donations card: one source at a time (none, DonoLink or StreamElements). Switching a source on starts it at
 * "now" (nothing from while it was off is picked up); the other source's key stays saved. A pasted key is saved
 * (Windows-protected) and tested: DonoLink's owner and expiry, StreamElements' channel.
 */
class DonationsSetupViewModel(
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    private val cursors: DonationCursorStore,
    private val donoLink: DonoLinkFeed,
    private val streamElements: StreamElementsApi,
    private val health: StateFlow<DonationHealth>,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val openBrowser: (String) -> Boolean,
    /** Starts the running source again, with a key that was just saved. */
    private val restartSource: () -> Unit = {},
    /** The key's days left count down by themselves: the card is looked at again as time passes. */
    ticks: Flow<Long> = clockTicks(clock, ZoneId.systemDefault()),
) {
    private val test = MutableStateFlow<DonationTest>(DonationTest.Idle)

    /** The test that runs now; one of another source or an older key is ended, so its answer never shows. */
    private var testJob: Job? = null

    /** Bumped when a key is saved, so [DonationsCardState.hasKey] is read again. */
    private val keysChanged = MutableStateFlow(0)

    val state: StateFlow<DonationsCardState> = combine(settings.settings, test, health, keysChanged, ticks) { s, t, h, _, _ -> stateOf(s, t, h) }
        .stateIn(scope, SharingStarted.Eagerly, stateOf(settings.settings.value, test.value, health.value))

    private fun stateOf(s: Settings, t: DonationTest, h: DonationHealth): DonationsCardState {
        val kind = s.donations.source
        val expires = (t as? DonationTest.Ok)?.keyExpiresAtEpochMs ?: h.keyExpiresAtEpochMs.takeIf { h.kind == kind }
        return DonationsCardState(
            kind = kind,
            hasKey = keyName(kind)?.let { secrets.get(it) } != null,
            test = t,
            minimumCents = if (kind == DonationSourceKind.StreamElements) s.donations.streamElementsMinimumCents else s.donations.donoLinkMinimumCents,
            // Before its source runs: StreamElements is live-only (no confirmed way to fetch tips made meanwhile).
            health = if (h.kind == kind) h else DonationHealth(kind, canCatchUp = kind != DonationSourceKind.StreamElements),
            keyDaysLeft = expires?.let { ((it - clock()) / DAY_MS).toInt().coerceAtLeast(0) },
            currencyKnown = kind != DonationSourceKind.StreamElements || s.donations.streamElementsCurrency != null,
            requestCommand = s.twitch.commands.request,
        )
    }

    fun choose(kind: DonationSourceKind) {
        if (kind == settings.settings.value.donations.source) return
        // Switched on: from now on. Saved before the source starts, so it never catches up the time it was off.
        if (kind != DonationSourceKind.None) cursors.resetToNow(kind, Instant.ofEpochMilli(clock()).toString())
        if (!settings.tryUpdate { it.copy(donations = it.donations.copy(source = kind)) }) return
        testJob?.cancel()
        test.value = DonationTest.Idle
        if (keyName(kind)?.let { secrets.get(it) } != null) runTest(kind)
    }

    /**
     * Saves [text] as the chosen source's key and tests it. A key has no spaces, line breaks or invisible characters:
     * what was copied with them (a token wrapped over two lines) is put back together.
     */
    fun pasteKey(text: String) {
        val kind = settings.settings.value.donations.source
        val name = keyName(kind) ?: return
        val key = text.filterNot { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT }
            .takeIf { it.isNotEmpty() } ?: return
        testJob?.cancel()
        try {
            secrets.put(name, key)
        } catch (_: Exception) {
            test.value = DonationTest.Failed(DonationTestProblem.SaveFailed)
            return
        }
        keysChanged.value++
        restartSource()
        runTest(kind)
    }

    /** False (nothing changes) for less than one cent. */
    fun setMinimum(cents: Long): Boolean {
        if (cents < 1) return false
        return settings.tryUpdate {
            val d = it.donations
            it.copy(
                donations = if (d.source == DonationSourceKind.StreamElements) d.copy(streamElementsMinimumCents = cents) else d.copy(donoLinkMinimumCents = cents),
            )
        }
    }

    fun openDashboard() {
        when (settings.settings.value.donations.source) {
            DonationSourceKind.DonoLink -> openBrowser(DONOLINK_DASHBOARD)
            DonationSourceKind.StreamElements -> openBrowser(STREAMELEMENTS_DASHBOARD)
            DonationSourceKind.None -> Unit
        }
    }

    /**
     * Tests [kind]'s key. The source tries by itself too: once it is connected the key works, so a test that failed is
     * forgotten. Not for StreamElements: connected does not mean that its API told the channel's currency, so that one is
     * done again until it has an answer, ever later.
     */
    private fun runTest(kind: DonationSourceKind) {
        test.value = DonationTest.Testing
        testJob = scope.launch {
            var retryMs = TEST_RETRY_FIRST_MS
            test.value = askPlatform(kind)
            while (test.value is DonationTest.Failed) {
                health.first { it.kind == kind && it.status == DonationStatus.Connected }
                test.value = if (kind == DonationSourceKind.StreamElements) askPlatform(kind) else DonationTest.Idle
                if (test.value is DonationTest.Failed) delay(retryMs)
                retryMs = (retryMs * 2).coerceAtMost(TEST_RETRY_MAX_MS)
            }
        }
    }

    /** What [kind] says about its saved key; for StreamElements the channel's currency is saved too. */
    private suspend fun askPlatform(kind: DonationSourceKind): DonationTest = when (kind) {
        DonationSourceKind.DonoLink -> when (val me = donoLink.me()) {
            is DonoLinkResult.Ok -> DonationTest.Ok(me.value.ownerName, me.value.keyExpiresAtEpochMs)
            is DonoLinkResult.KeyRefused -> DonationTest.Refused
            is DonoLinkResult.RateLimited -> DonationTest.Failed(DonationTestProblem.RateLimited)
            is DonoLinkResult.Failed -> DonationTest.Failed(DonationTestProblem.Unreachable)
        }
        DonationSourceKind.StreamElements -> when (val channel = streamElements.channel()) {
            is SeResult.Ok -> {
                streamElements.refreshCurrency(channel.value.id, settings)
                DonationTest.Ok(channel.value.name, null)
            }
            SeResult.Refused -> DonationTest.Refused
            is SeResult.Failed -> DonationTest.Failed(DonationTestProblem.Unreachable)
        }
        DonationSourceKind.None -> DonationTest.Idle
    }

    private fun keyName(kind: DonationSourceKind): String? = when (kind) {
        DonationSourceKind.DonoLink -> SecretKeys.DONOLINK_KEY
        DonationSourceKind.StreamElements -> SecretKeys.STREAMELEMENTS_JWT
        DonationSourceKind.None -> null
    }

    private companion object {
        const val DAY_MS = 24 * 3_600_000L
        const val TEST_RETRY_FIRST_MS = 30_000L
        const val TEST_RETRY_MAX_MS = 3_600_000L
        const val DONOLINK_DASHBOARD = "https://donolink.nl/dashboard"
        const val STREAMELEMENTS_DASHBOARD = "https://streamelements.com/dashboard/account/channels"
    }
}
