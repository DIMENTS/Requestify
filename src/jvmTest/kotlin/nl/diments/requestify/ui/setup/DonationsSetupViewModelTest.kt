package nl.diments.requestify.ui.setup

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.storage.inCallerSaveContext
import nl.diments.requestify.core.donations.DonationCursor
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
import nl.diments.requestify.core.twitch.chat.awaitUntil

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class DonationsSetupViewModelTest {
    private lateinit var dir: Path

    @BeforeTest fun setUp() { dir = createTempDirectory("requestify-donations-setup") }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private val now = Instant.parse("2026-11-18T20:00:00Z").toEpochMilli()
    private val expiry = Instant.parse("2026-12-06T12:00:00Z").toEpochMilli()

    private val secrets = InMemorySecretStore()
    private var restarts = 0
    private val donoLink = object : DonoLinkFeed {
        var answer: DonoLinkResult<DonoLinkMe> = DonoLinkResult.Ok(DonoLinkMe("DIMENTS", expiry))
        var calls = 0

        /** Set: the next call answers what this gives, once it gives it. */
        var held: CompletableDeferred<DonoLinkResult<DonoLinkMe>>? = null
        override suspend fun me(): DonoLinkResult<DonoLinkMe> {
            calls++
            val waiting = held ?: return answer
            held = null
            return waiting.await()
        }
        override suspend fun activity(since: String, cursor: String?): DonoLinkResult<DonoLinkPage> = error("not used")
    }
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val streamElements = StreamElementsApi(
        HttpClient(MockEngine { respond("""{"_id":"ch1","username":"diments","displayName":"DIMENTS"}""", HttpStatusCode.OK, json) }),
        jwt = { secrets.get(SecretKeys.STREAMELEMENTS_JWT) },
    )

    private fun settings() = SettingsStore(JsonFileStore(dir.resolve("settings.json"), Settings.serializer()) { Settings() }, inCallerSaveContext())
    private fun cursors() = DonationCursorStore(JsonFileStore(dir.resolve("donations.json"), DonationCursors.serializer()) { DonationCursors() }, inCallerSaveContext())

    private fun TestScope.vm(
        settings: SettingsStore = settings(),
        cursors: DonationCursorStore = cursors(),
        se: StreamElementsApi = streamElements,
        secrets: SecretStore = this@DonationsSetupViewModelTest.secrets,
        health: StateFlow<DonationHealth> = MutableStateFlow(DonationHealth()),
    ) = DonationsSetupViewModel(
        settings = settings,
        secrets = secrets,
        cursors = cursors,
        donoLink = donoLink,
        streamElements = se,
        health = health,
        scope = backgroundScope,
        clock = { now },
        openBrowser = { true },
        restartSource = { restarts++ },
    )

    @Test
    fun switchingOnStartsAtNow() = runTest {
        val cursors = cursors()
        cursors.save(DonationSourceKind.DonoLink, DonationCursor("2026-11-01T00:00:00Z", setOf("old")))
        val settings = settings()
        val vm = vm(settings, cursors)

        vm.choose(DonationSourceKind.DonoLink)

        assertEquals(DonationSourceKind.DonoLink, settings.settings.value.donations.source)
        assertEquals(DonationCursor(Instant.ofEpochMilli(now).toString()), cursors.get(DonationSourceKind.DonoLink))
        vm.choose(DonationSourceKind.DonoLink) // the same again: no new start
        assertEquals(DonationCursor(Instant.ofEpochMilli(now).toString()), cursors.get(DonationSourceKind.DonoLink))
    }

    @Test
    fun aPastedKeyIsSavedAndTested() = runTest {
        val vm = vm()
        vm.choose(DonationSourceKind.DonoLink)
        vm.pasteKey("  dl_live_abc  ")
        awaitUntil("the test") { vm.state.value.test is DonationTest.Ok }

        assertEquals("dl_live_abc", secrets.get(SecretKeys.DONOLINK_KEY))
        assertEquals(DonationTest.Ok("DIMENTS", expiry), vm.state.value.test)
        assertTrue(vm.state.value.hasKey)

        donoLink.answer = DonoLinkResult.KeyRefused(401)
        vm.pasteKey("dl_live_wrong")
        awaitUntil("the refusal") { vm.state.value.test == DonationTest.Refused }
    }

    @Test
    fun aKeyPastedOverSeveralLinesIsPutBackTogether() = runTest {
        val vm = vm()
        vm.choose(DonationSourceKind.StreamElements)
        vm.pasteKey(" eyJ.first\r\n\tsecond\u200B .sig\n")
        assertEquals("eyJ.firstsecond.sig", secrets.get(SecretKeys.STREAMELEMENTS_JWT))

        vm.pasteKey(" \n\u200B ")
        assertEquals("eyJ.firstsecond.sig", secrets.get(SecretKeys.STREAMELEMENTS_JWT), "nothing but line breaks is no key")
    }

    @Test
    fun theChannelCurrencyIsSavedAfterTheTest() = runTest {
        val withCurrency = StreamElementsApi(
            HttpClient(MockEngine { req ->
                val body = if (req.url.encodedPath.endsWith("/tipping/ch1")) """{"currency":"EUR"}""" else """{"_id":"ch1","username":"diments","displayName":"DIMENTS"}"""
                respond(body, HttpStatusCode.OK, json)
            }),
            jwt = { secrets.get(SecretKeys.STREAMELEMENTS_JWT) },
        )
        val settings = settings()
        val vm = vm(settings, se = withCurrency)
        vm.choose(DonationSourceKind.StreamElements)
        vm.pasteKey("eyJ.jwt.sig")
        awaitUntil("the currency") { settings.settings.value.donations.streamElementsCurrency != null }
        assertEquals("EUR", settings.settings.value.donations.streamElementsCurrency)
        assertEquals(true, vm.state.value.currencyKnown)
    }

    @Test
    fun anUnknownCurrencyIsSaid() = runTest {
        val vm = vm() // the default fake answers no currency
        vm.choose(DonationSourceKind.StreamElements)
        vm.pasteKey("eyJ.jwt.sig")
        awaitUntil("the test") { vm.state.value.test is DonationTest.Ok }
        assertEquals(false, vm.state.value.currencyKnown, "the card says the minimum is compared in each tip's currency")
    }

    @Test
    fun aPastedJwtIsSavedAndTested() = runTest {
        val vm = vm()
        vm.choose(DonationSourceKind.StreamElements)
        vm.pasteKey("eyJ.jwt.sig")
        awaitUntil("the test") { vm.state.value.test is DonationTest.Ok }

        assertEquals("eyJ.jwt.sig", secrets.get(SecretKeys.STREAMELEMENTS_JWT))
        assertEquals(DonationTest.Ok("DIMENTS", null), vm.state.value.test)
    }

    @Test
    fun aTestOfTheSourceLeftNeverCountsForTheNewOne() = runTest {
        secrets.put(SecretKeys.STREAMELEMENTS_JWT, "refused")
        val refusing = StreamElementsApi(HttpClient(MockEngine { respond("", HttpStatusCode.Unauthorized) }), jwt = { "refused" })
        val vm = vm(se = refusing)
        val answer = CompletableDeferred<DonoLinkResult<DonoLinkMe>>()
        donoLink.held = answer
        vm.choose(DonationSourceKind.DonoLink)
        vm.pasteKey("dl_live_abc")
        awaitUntil("DonoLink asked") { donoLink.calls == 1 }

        vm.choose(DonationSourceKind.StreamElements)
        awaitUntil("the refusal") { vm.state.value.test == DonationTest.Refused }
        answer.complete(DonoLinkResult.Ok(DonoLinkMe("DonoOwner", null)))
        testScheduler.runCurrent()

        assertEquals(DonationTest.Refused, vm.state.value.test, "DonoLink's owner says nothing about StreamElements")
        assertFalse(vm.state.value.confirmed())
    }

    @Test
    fun aTestOfTheOldKeyNeverCountsForTheNewOne() = runTest {
        val vm = vm()
        vm.choose(DonationSourceKind.DonoLink)
        val old = CompletableDeferred<DonoLinkResult<DonoLinkMe>>()
        donoLink.held = old
        vm.pasteKey("dl_live_old")
        awaitUntil("the old key asked") { donoLink.calls == 1 }
        donoLink.answer = DonoLinkResult.KeyRefused(401)
        vm.pasteKey("dl_live_new")
        awaitUntil("the refusal") { vm.state.value.test == DonationTest.Refused }
        old.complete(DonoLinkResult.Ok(DonoLinkMe("DIMENTS", null)))
        testScheduler.runCurrent()

        assertEquals(DonationTest.Refused, vm.state.value.test)
    }

    @Test
    fun aKeyThatCannotBeSavedSaysSo() = runTest {
        val locked = object : SecretStore by secrets {
            override fun put(key: String, value: String) = throw java.io.IOException("secrets.json cannot be read yet")
        }
        secrets.put(SecretKeys.DONOLINK_KEY, "dl_live_old")
        // The key from before still works: that says nothing about the new one.
        val vm = vm(secrets = locked, health = MutableStateFlow(DonationHealth(DonationSourceKind.DonoLink, DonationStatus.Connected)))
        val old = CompletableDeferred<DonoLinkResult<DonoLinkMe>>()
        donoLink.held = old
        vm.choose(DonationSourceKind.DonoLink)
        awaitUntil("the old key asked") { donoLink.calls == 1 }
        vm.pasteKey("dl_live_new")
        old.complete(DonoLinkResult.Ok(DonoLinkMe("DIMENTS", null)))
        testScheduler.runCurrent()

        assertEquals(DonationTest.Failed(DonationTestProblem.SaveFailed), vm.state.value.test)
    }

    @Test
    fun aFailedTestIsForgottenOnceTheSourceConnects() = runTest {
        val answers = mapOf(
            DonoLinkResult.RateLimited(30_000) to DonationTestProblem.RateLimited,
            DonoLinkResult.Failed("HTTP 502") to DonationTestProblem.Unreachable,
        )
        for ((answer, problem) in answers) {
            val health = MutableStateFlow(DonationHealth(DonationSourceKind.DonoLink, DonationStatus.Connecting))
            val vm = vm(health = health)
            donoLink.answer = answer
            vm.choose(DonationSourceKind.DonoLink)
            vm.pasteKey("dl_live_abc")
            awaitUntil("the failed test") { vm.state.value.test == DonationTest.Failed(problem) }
            assertFalse(vm.state.value.confirmed())

            health.value = DonationHealth(DonationSourceKind.DonoLink, DonationStatus.Connected)
            awaitUntil("the test forgotten") { vm.state.value.test == DonationTest.Idle }
            assertTrue(vm.state.value.confirmed(), "the source works, so the key does")

            health.value = DonationHealth(DonationSourceKind.DonoLink, DonationStatus.Retrying)
            awaitUntil("the lost connection") { vm.state.value.health.status == DonationStatus.Retrying }
            assertEquals(DonationTest.Idle, vm.state.value.test, "a later outage does not bring it back")
        }
    }

    /** StreamElements' API for a channel that takes tips in USD, answering in virtual time and only while [reachable]. */
    private class DollarChannel(scheduler: TestCoroutineScheduler) {
        var reachable = false

        /** How often the channel was asked for. */
        var asked = 0

        val api = StreamElementsApi(
            HttpClient(
                MockEngine(
                    MockEngineConfig().apply {
                        dispatcher = StandardTestDispatcher(scheduler)
                        addHandler { req ->
                            val currency = req.url.encodedPath.endsWith("/tipping/ch1")
                            if (!currency) asked++
                            if (!reachable) return@addHandler respond("", HttpStatusCode.BadGateway)
                            val body = if (currency) """{"currency":"USD"}""" else """{"_id":"ch1","username":"diments","displayName":"DIMENTS"}"""
                            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        }
                    },
                ),
            ),
            jwt = { "eyJ.jwt.sig" },
        )
    }

    /** The settings of a streamer whose channel before this one took tips in euros. */
    private fun settingsInEuros() = settings().apply {
        tryUpdate { it.copy(donations = it.donations.copy(streamElementsCurrency = "EUR")) }
    }

    /** Only the test reads the currency: left at the one from before, every tip in the channel's own is rejected. */
    @Test
    fun theCurrencyIsStillReadWhenOnlyTheTestFailed() = runTest {
        val channel = DollarChannel(testScheduler)
        val settings = settingsInEuros()
        val health = MutableStateFlow(DonationHealth(DonationSourceKind.StreamElements, DonationStatus.Connecting))
        val vm = vm(settings, se = channel.api, health = health)
        vm.choose(DonationSourceKind.StreamElements)
        vm.pasteKey("eyJ.jwt.sig")
        runCurrent()
        assertEquals(DonationTest.Failed(DonationTestProblem.Unreachable), vm.state.value.test)

        channel.reachable = true
        health.value = DonationHealth(DonationSourceKind.StreamElements, DonationStatus.Connected)
        runCurrent()
        assertEquals("USD", settings.settings.value.donations.streamElementsCurrency)
        assertEquals(DonationTest.Ok("DIMENTS", null), vm.state.value.test)
        assertTrue(vm.state.value.confirmed())
    }

    @Test
    fun aStreamElementsTestThatKeepsFailingIsDoneAgainEverLess() = runTest {
        val channel = DollarChannel(testScheduler)
        val settings = settingsInEuros()
        val vm = vm(settings, se = channel.api, health = MutableStateFlow(DonationHealth(DonationSourceKind.StreamElements, DonationStatus.Connected)))
        vm.choose(DonationSourceKind.StreamElements)
        vm.pasteKey("eyJ.jwt.sig")
        runCurrent()
        assertEquals(DonationTest.Failed(DonationTestProblem.Unreachable), vm.state.value.test, "connected, but its currency is not known yet")
        assertFalse(vm.state.value.confirmed())

        advanceTimeBy(24.hours)
        assertTrue(channel.asked in 10..35, "asked ${channel.asked} times in a day")

        channel.reachable = true
        advanceTimeBy(1.hours + 1.minutes)
        assertEquals("USD", settings.settings.value.donations.streamElementsCurrency)
        assertTrue(vm.state.value.confirmed())
        val asked = channel.asked
        advanceTimeBy(24.hours)
        assertEquals(asked, channel.asked, "an answer is not asked for again")
    }

    @Test
    fun theOtherTokenStaysWhenSwitching() = runTest {
        secrets.put(SecretKeys.STREAMELEMENTS_JWT, "se-token")
        val vm = vm()
        vm.choose(DonationSourceKind.StreamElements)
        vm.choose(DonationSourceKind.DonoLink)
        vm.choose(DonationSourceKind.None)

        assertEquals("se-token", secrets.get(SecretKeys.STREAMELEMENTS_JWT))
    }

    @Test
    fun aMinimumBelowOneCentIsRefused() = runTest {
        val settings = settings()
        val vm = vm(settings)
        vm.choose(DonationSourceKind.DonoLink)

        assertTrue(vm.setMinimum(250))
        assertEquals(250, settings.settings.value.donations.donoLinkMinimumCents)
        assertFalse(vm.setMinimum(0))
        assertEquals(250, settings.settings.value.donations.donoLinkMinimumCents)

        vm.choose(DonationSourceKind.StreamElements)
        assertTrue(vm.setMinimum(500))
        assertEquals(500, settings.settings.value.donations.streamElementsMinimumCents)
        assertEquals(250, settings.settings.value.donations.donoLinkMinimumCents, "each source keeps its own")
    }

    @Test
    fun pastingAKeyRestartsTheSource() = runTest {
        val vm = vm()
        vm.choose(DonationSourceKind.DonoLink)
        val before = restarts
        vm.pasteKey("dl_live_new")
        assertEquals(before + 1, restarts, "a new key takes effect at once, not at the next app start")
    }

    private fun state(test: DonationTest, status: DonationStatus, kind: DonationSourceKind = DonationSourceKind.DonoLink, hasKey: Boolean = true) =
        DonationsCardState(kind, hasKey, test, minimumCents = 0, health = DonationHealth(kind, status), keyDaysLeft = null)

    @Test
    fun aKeyIsConfirmedOnlyOnceItsTestPassed() {
        assertFalse(state(DonationTest.Testing, DonationStatus.Connecting).confirmed(), "saved, still being tested")
        assertTrue(state(DonationTest.Ok("DIMENTS", null), DonationStatus.Connecting).confirmed())
        assertFalse(state(DonationTest.Refused, DonationStatus.Connecting).confirmed())
    }

    @Test
    fun aSavedKeyThatConnectsIsConfirmed() {
        assertTrue(state(DonationTest.Idle, DonationStatus.Connected).confirmed(), "a key from before, working")
        assertFalse(state(DonationTest.Idle, DonationStatus.Connecting).confirmed())
        assertFalse(state(DonationTest.Idle, DonationStatus.KeyRefused).confirmed())
        assertFalse(state(DonationTest.Ok("x", null), DonationStatus.Off, kind = DonationSourceKind.None).confirmed())
        assertFalse(state(DonationTest.Ok("x", null), DonationStatus.Connected, hasKey = false).confirmed())
    }

    @Test
    fun aChannelWithoutACurrencyClearsTheSavedOne() = runTest {
        val noCurrency = StreamElementsApi(
            HttpClient(MockEngine { req ->
                val body = if (req.url.encodedPath.endsWith("/tipping/ch1")) """{}""" else """{"_id":"ch1","username":"diments","displayName":"DIMENTS"}"""
                respond(body, HttpStatusCode.OK, json)
            }),
            jwt = { secrets.get(SecretKeys.STREAMELEMENTS_JWT) },
        )
        val settings = settings()
        settings.tryUpdate { it.copy(donations = it.donations.copy(streamElementsCurrency = "EUR")) }
        val vm = vm(settings, se = noCurrency)
        vm.choose(DonationSourceKind.StreamElements)
        vm.pasteKey("eyJ.jwt.sig")
        awaitUntil("the test") { vm.state.value.test is DonationTest.Ok }
        awaitUntil("the currency cleared") { settings.settings.value.donations.streamElementsCurrency == null }
    }
}
