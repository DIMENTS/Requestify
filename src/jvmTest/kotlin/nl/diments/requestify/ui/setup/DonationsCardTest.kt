package nl.diments.requestify.ui.setup

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import java.nio.file.Path
import java.time.Instant
import java.util.Locale
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import nl.diments.requestify.core.storage.inCallerSaveContext
import nl.diments.requestify.core.donations.DonationCursorStore
import nl.diments.requestify.core.donations.DonationCursors
import nl.diments.requestify.core.donations.DonationHealth
import nl.diments.requestify.core.donations.DonationStatus
import nl.diments.requestify.core.donations.donolink.DonoLinkFeed
import nl.diments.requestify.core.donations.donolink.DonoLinkMe
import nl.diments.requestify.core.donations.donolink.DonoLinkPage
import nl.diments.requestify.core.donations.donolink.DonoLinkResult
import nl.diments.requestify.core.donations.streamelements.StreamElementsApi
import nl.diments.requestify.core.secrets.InMemorySecretStore
import nl.diments.requestify.core.secrets.SecretKeys
import nl.diments.requestify.core.secrets.SecretStore
import nl.diments.requestify.core.settings.DonationSourceKind
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.ui.theme.BrandSeed
import nl.diments.requestify.ui.theme.RequestifyTheme

@OptIn(ExperimentalTestApi::class, ExperimentalPathApi::class)
class DonationsCardTest {
    private lateinit var dir: Path
    private val originalLocale = Locale.getDefault()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("requestify-donations-card")
        Locale.setDefault(Locale.ENGLISH)
    }

    @AfterTest
    fun tearDown() {
        Locale.setDefault(originalLocale)
        scope.cancel()
        dir.deleteRecursively()
    }

    private val now = Instant.parse("2026-11-18T20:00:00Z").toEpochMilli()
    private val day = 24 * 3_600_000L

    private fun vm(
        expiry: Long?,
        health: DonationHealth = DonationHealth(),
        secrets: SecretStore = InMemorySecretStore(),
        me: DonoLinkResult<DonoLinkMe> = DonoLinkResult.Ok(DonoLinkMe("DIMENTS", expiry)),
    ) = DonationsSetupViewModel(
        settings = SettingsStore(JsonFileStore(dir.resolve("settings.json"), Settings.serializer()) { Settings() }, inCallerSaveContext()),
        secrets = secrets,
        cursors = DonationCursorStore(JsonFileStore(dir.resolve("donations.json"), DonationCursors.serializer()) { DonationCursors() }, inCallerSaveContext()),
        donoLink = object : DonoLinkFeed {
            override suspend fun me(): DonoLinkResult<DonoLinkMe> = me
            override suspend fun activity(since: String, cursor: String?): DonoLinkResult<DonoLinkPage> = error("not used")
        },
        streamElements = StreamElementsApi(HttpClient(MockEngine { respond("", HttpStatusCode.Unauthorized) }), jwt = { "t" }),
        health = MutableStateFlow(health),
        scope = scope,
        clock = { now },
        openBrowser = { true },
    )

    @Test
    fun saysHowToAskForASong() = runComposeUiTest {
        setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm(expiry = null)) } }
        onNodeWithText("or !sr and the name of a song, becomes a paid request", substring = true).assertIsDisplayed()
    }

    @Test
    fun showsOwnerAndExpiry() = runComposeUiTest {
        val vm = vm(expiry = now + 30 * day)
        vm.choose(DonationSourceKind.DonoLink)
        vm.pasteKey("dl_live_abc")
        setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm) } }

        onNodeWithText("Linked to DIMENTS", substring = true).assertIsDisplayed()
        onNodeWithText("Key valid until", substring = true).assertIsDisplayed()
    }

    @Test
    fun expiringSoonSaysHowLong() = runComposeUiTest {
        val vm = vm(expiry = now + 6 * day + 1)
        vm.choose(DonationSourceKind.DonoLink)
        vm.pasteKey("dl_live_abc")
        setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm) } }

        onNodeWithText("Key expires in 6 days", substring = true).assertIsDisplayed()
    }

    /** The card after a restart: a key saved before, no test yet, and the source connected with [expiry]. */
    private fun afterRestart(expiry: Long?) = vm(
        expiry = expiry,
        health = DonationHealth(DonationSourceKind.DonoLink, DonationStatus.Connected, keyExpiresAtEpochMs = expiry),
        secrets = InMemorySecretStore().apply { put(SecretKeys.DONOLINK_KEY, "dl_live_abc") },
        me = DonoLinkResult.Failed("not asked"),
    ).apply { choose(DonationSourceKind.DonoLink) }

    @Test
    fun aSavedKeySaysWhenItExpires() {
        val texts = mapOf(
            now + 3 * day + 1 to "A key is saved. Key expires in 3 days: make a new one in time.",
            now + day + 1 to "A key is saved. Key expires in 1 day: make a new one in time.",
            now + day / 24 to "A key is saved. Key expires within 24 hours: make a new one now.",
            now + 30 * day to "A key is saved. Key valid until",
            null to "A key is saved.",
        )
        for ((expiry, text) in texts) runComposeUiTest {
            setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(afterRestart(expiry)) } }
            onNodeWithText(text, substring = true).assertIsDisplayed()
            if (expiry == null) onAllNodesWithText("Key ", substring = true).assertCountEquals(0)
        }
    }

    @Test
    fun theLastDaysOfAPastedKeyAreNoPlural() {
        val texts = mapOf(
            now + day + 1 to "Linked to DIMENTS · Key expires in 1 day: make a new one in time.",
            now + day / 24 to "Linked to DIMENTS · Key expires within 24 hours: make a new one now.",
        )
        for ((expiry, text) in texts) runComposeUiTest {
            val vm = vm(expiry)
            vm.choose(DonationSourceKind.DonoLink)
            vm.pasteKey("dl_live_abc")
            setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm) } }
            onNodeWithText(text).assertIsDisplayed()
        }
    }

    @Test
    fun aFailedTestSaysWhatHappensNextInItsOwnWords() {
        val texts = mapOf(
            DonoLinkResult.RateLimited(30_000) to "DonoLink is busy right now. Your key is saved; Requestify keeps trying.",
            DonoLinkResult.Failed("HTTP 502") to "Couldn’t reach DonoLink. Your key is saved; Requestify keeps trying.",
        )
        for ((answer, text) in texts) runComposeUiTest {
            val vm = vm(expiry = null, me = answer)
            vm.choose(DonationSourceKind.DonoLink)
            vm.pasteKey("dl_live_abc")
            setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm) } }
            onNodeWithText(text).assertIsDisplayed()
        }
    }

    @Test
    fun aKeyThatCannotBeSavedIsNotAConnectionProblem() = runComposeUiTest {
        val locked = object : SecretStore by InMemorySecretStore() {
            override fun put(key: String, value: String) = throw java.io.IOException("secrets.json cannot be read yet")
        }
        val vm = vm(expiry = null, secrets = locked)
        vm.choose(DonationSourceKind.DonoLink)
        vm.pasteKey("dl_live_abc")
        setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm) } }

        onNodeWithText("Can’t change this yet: its file can’t be read. Try again in a moment.").assertIsDisplayed()
        onAllNodesWithText("Couldn’t reach", substring = true).assertCountEquals(0)
    }

    @Test
    fun aRefusedKeySaysANewOneIsNeeded() = runComposeUiTest {
        val vm = vm(expiry = null, health = DonationHealth(DonationSourceKind.DonoLink, DonationStatus.KeyRefused))
        vm.choose(DonationSourceKind.DonoLink)
        setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm) } }

        onNodeWithText("DonoLink refused this key", substring = true).assertIsDisplayed()
    }

    @Test
    fun aRefusedKeySaysRefused() = runComposeUiTest {
        val vm = vm(expiry = null, health = DonationHealth(DonationSourceKind.DonoLink, DonationStatus.KeyRefused))
        vm.choose(DonationSourceKind.DonoLink)
        setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm) } }
        onNodeWithText("Key refused").assertIsDisplayed()
        onAllNodesWithText("Login expired").assertCountEquals(0)
    }

    @Test
    fun streamElementsWithoutCatchUpSaysSo() = runComposeUiTest {
        val vm = vm(expiry = null)
        setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm) } }
        onNodeWithText("StreamElements").performClick()
        waitForIdle()

        onNodeWithText("Tips made while Requestify is off are not picked up.").assertIsDisplayed()
    }

    @Test
    fun aMinimumIsReadAsItIsWritten() {
        val dutch = Locale.forLanguageTag("nl-NL")
        val cases = listOf(
            // A lone separator before three digits is the thousands separator of the language, if it is that at all.
            Triple("1.000", dutch, 100_000L), Triple("1,000", Locale.ENGLISH, 100_000L),
            Triple("1.000,00", dutch, 100_000L), Triple("1,000.00", Locale.ENGLISH, 100_000L),
            Triple("1.000.000", dutch, 100_000_000L), Triple("1.000,5", dutch, 100_050L),
            Triple("1 000", Locale.FRANCE, 100_000L), Triple("1\u202F000,50", Locale.FRANCE, 100_050L),
            Triple("0.500", dutch, 50L), Triple("1000.000", dutch, 100_000L),
            // Both decimal separators work in every language.
            Triple("1,50", dutch, 150L), Triple("1.50", dutch, 150L), Triple("1,50", Locale.ENGLISH, 150L), Triple("1.50", Locale.ENGLISH, 150L),
            Triple("2", dutch, 200L), Triple(" 2 ", dutch, 200L), Triple("2,", dutch, 200L), Triple(".5", Locale.ENGLISH, 50L),
        )
        for ((text, locale, cents) in cases) assertEquals(cents, parseCents(text, locale), "\"$text\" in $locale")
        val none = listOf("", " ", ".", "NaN", "∞", "5abc", "1e3", "-5", "1,50,00", "1.2.3", "9".repeat(30))
        for (text in none) for (locale in listOf(dutch, Locale.ENGLISH)) assertNull(parseCents(text, locale), "\"$text\" in $locale")
    }

    @Test
    fun theMinimumIsShownWithoutAThousandsSeparator() = runComposeUiTest {
        val vm = vm(expiry = null)
        vm.choose(DonationSourceKind.DonoLink)
        vm.setMinimum(123_400)
        setContent { RequestifyTheme(BrandSeed, dark = true) { DonationsCard(vm) } }
        onNodeWithText("1234.00").assertIsDisplayed()
    }
}
