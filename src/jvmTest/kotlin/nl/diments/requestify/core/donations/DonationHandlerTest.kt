package nl.diments.requestify.core.donations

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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.intake.IncomingRequest
import nl.diments.requestify.core.intake.IntakeOutcome
import nl.diments.requestify.core.intake.RejectedEntry
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.inCallerSaveContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nl.diments.requestify.core.donations.donolink.DonoLinkFeed
import nl.diments.requestify.core.donations.donolink.DonoLinkMe
import nl.diments.requestify.core.donations.donolink.DonoLinkPage
import nl.diments.requestify.core.donations.donolink.DonoLinkResult
import nl.diments.requestify.core.donations.donolink.DonoLinkSource
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.queue.PersistedPlayback
import nl.diments.requestify.core.queue.PlayedEntry
import nl.diments.requestify.core.spotify.SpotifyResult
import nl.diments.requestify.core.twitch.chat.TwitchTestRig
import nl.diments.requestify.core.twitch.chat.awaitUntil
import nl.diments.requestify.core.twitch.chat.settle

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class DonationHandlerTest {
    private lateinit var dir: Path
    private lateinit var savedLocale: Locale

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("requestify-donations")
        savedLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
    }

    @AfterTest
    fun tearDown() {
        Locale.setDefault(savedLocale)
        dir.deleteRecursively()
    }

    private val idA = "A".repeat(22)
    private fun link(id: String) = "https://open.spotify.com/track/$id"

    private val twitch = MutableStateFlow(true)

    private class Harness(val rig: TwitchTestRig, val handler: DonationHandler) {
        val sends get() = rig.twitch.sends
    }

    private fun TestScope.harness(): Harness {
        val rig = TwitchTestRig(this, dir)
        rig.catalog.tracks[idA] = rig.track(idA, "Alpha")
        val handler = DonationHandler(
            intake = rig.intake,
            settings = rig.settings,
            replies = rig.replies,
            sender = rig.sender,
            twitchConnected = twitch,
            scope = backgroundScope,
            clock = { testScheduler.currentTime },
        )
        rig.sender.start()
        handler.start()
        settle()
        return Harness(rig, handler)
    }

    private fun donation(
        id: String = "dl-1",
        message: String = "voor jou ${link(idA)}",
        cents: Long = 300,
        currency: String = "EUR",
        name: String? = "Jan",
        source: RequestSource = RequestSource.DONOLINK,
    ) = Donation(id, source, name, message, cents, currency, occurredAtEpochMs = 0)

    /** Hands [d] over and waits for the answer (Spotify, Twitch and strings answer on real threads). */
    private fun TestScope.handled(h: Harness, d: Donation): IntakeOutcome? {
        val result = CompletableDeferred<IntakeOutcome?>()
        backgroundScope.launch { result.complete(h.handler.handle(d)) }
        awaitUntil("the donation handled") { result.isCompleted }
        return result.getCompleted()
    }

    @Test
    fun aDonationWithALinkIsQueuedAsPaid() = runTest {
        val h = harness()
        val out = handled(h, donation())

        assertIs<IntakeOutcome.Accepted>(out)
        val queued = h.rig.queued.single()
        assertEquals("dl-1", queued.id)
        assertEquals(RequestSource.DONOLINK, queued.source)
        assertEquals(Payment.Money(300, "EUR"), queued.payment)
        assertEquals("Jan", queued.requester.displayName)
        assertEquals(null, queued.requester.twitchUserId, "a donor is no Twitch identity")
        awaitUntil("the reply") { h.sends.isNotEmpty() }
        assertTrue(h.sends.single().message.startsWith("Donation request from Jan: "), h.sends.single().message)
        assertNull(h.sends.single().replyTo)
    }

    @Test
    fun withoutALinkItIsIgnoredSilently() = runTest {
        val h = harness()
        assertEquals(IntakeOutcome.Ignored, handled(h, donation(message = "bedankt voor de stream!")))
        settle()
        assertTrue(h.rig.queued.isEmpty())
        assertTrue(h.rig.rejectedEntries.isEmpty())
        assertTrue(h.sends.isEmpty())
    }

    @Test
    fun aDonationWithTheRequestCommandIsQueuedByName() = runTest {
        val h = harness()
        h.rig.catalog.searchResult = SpotifyResult.Ok(listOf(h.rig.track(idA, "Alpha")))
        assertIs<IntakeOutcome.Accepted>(handled(h, donation(message = "Leuke stream!\n!sr alpha centauri\nGroetjes, Jan")))

        assertEquals(listOf("search:alpha centauri:5"), h.rig.catalog.calls)
        assertEquals(Payment.Money(300, "EUR"), h.rig.queued.single().payment)
        awaitUntil("the reply") { h.sends.isNotEmpty() }
        assertTrue(h.sends.single().message.startsWith("Donation request from Jan: Added: Alpha"), h.sends.single().message)
    }

    @Test
    fun aDonationGoesByTheNameTheStreamerGaveTheCommand() = runTest {
        val h = harness()
        h.rig.catalog.searchResult = SpotifyResult.Ok(listOf(h.rig.track(idA, "Alpha")))
        h.rig.settings.tryUpdate { it.copy(twitch = it.twitch.copy(chatEnabled = false, commands = it.twitch.commands.copy(request = "plaat"))) }
        assertEquals(IntakeOutcome.Ignored, handled(h, donation(id = "dl-1", message = "!sr alpha")))
        assertIs<IntakeOutcome.Accepted>(handled(h, donation(id = "dl-2", message = "!plaat alpha")))
    }

    @Test
    fun aDonationByNameBelowTheMinimumCanBeAddedAnyway() = runTest {
        val h = harness()
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(donoLinkMinimumCents = 500)) }
        h.rig.catalog.failure = SpotifyResult.Failed("down")
        val out = handled(h, donation(cents = 300, message = "!sr alpha"))
        assertEquals(RejectReason.BelowMinimumAmount(500, "EUR"), assertIs<IntakeOutcome.Rejected>(out).reason)
        assertNull(h.rig.rejectedEntries.single().request, "Spotify gave no answer yet")

        h.rig.catalog.failure = null
        h.rig.catalog.searchResult = SpotifyResult.Ok(listOf(h.rig.track(idA, "Alpha")))
        h.rig.intake.addAnyway("dl-1")
        awaitUntil("added anyway") { h.rig.queued.isNotEmpty() }
        assertEquals(Payment.Money(300, "EUR"), h.rig.queued.single().payment)
    }

    @Test
    fun aVideoInADonationIsOnlyARequestWithTheCommand() = runTest {
        val h = harness()
        val video = "https://youtu.be/dQw4w9WgXcQ"
        assertEquals(IntakeOutcome.Ignored, handled(h, donation(id = "dl-1", message = "kijk dit eens $video")))
        val out = handled(h, donation(id = "dl-2", message = "!sr $video"))
        assertEquals(RejectReason.NotATrack(RejectReason.NotATrack.OTHER_LINK), assertIs<IntakeOutcome.Rejected>(out).reason)
        assertEquals(listOf("dl-2"), h.rig.rejectedEntries.map { it.id })
        assertTrue(h.rig.catalog.calls.isEmpty())
    }

    @Test
    fun handleReturnsOnlyAfterTheRejectionIsOnDisk() = runTest {
        val h = harness()
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(donoLinkMinimumCents = 500)) }
        val blocker = dir.resolve("rejected.json.tmp").also { it.toFile().mkdirs() } // rejected.json cannot be written yet
        val result = CompletableDeferred<IntakeOutcome?>()
        backgroundScope.launch { result.complete(h.handler.handle(donation(cents = 300))) }

        awaitUntil("listed") { h.rig.rejectedEntries.isNotEmpty() }
        Thread.sleep(200)
        settle()
        assertFalse(result.isCompleted, "not handled while its entry is not on disk: the cursor must not move past it")

        blocker.toFile().deleteRecursively()
        awaitUntil("handled once saved") { result.isCompleted }
        val onDisk = JsonFileStore(dir.resolve("rejected.json"), ListSerializer(RejectedEntry.serializer())) { emptyList() }.read()
        assertEquals(listOf("dl-1"), onDisk.map { it.id })
    }

    /** StreamElements has no cursor to hold back, and sends a tip once: the next one must not wait in memory. */
    @Test
    fun aSaveOutageDoesNotHoldBackTheNextTip() = runTest {
        val h = harness()
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(streamElementsMinimumCents = 200, streamElementsCurrency = "USD")) }
        dir.resolve("rejected.json.tmp").toFile().mkdirs() // rejected.json cannot be written
        val done = CompletableDeferred<Unit>()
        backgroundScope.launch {
            h.handler.decide(donation(id = "se-1", currency = "USD", cents = 150, source = RequestSource.STREAMELEMENTS))
            h.handler.decide(donation(id = "se-2", currency = "USD", cents = 250, source = RequestSource.STREAMELEMENTS))
            done.complete(Unit)
        }
        awaitUntil("both decided") { done.isCompleted }
        assertEquals(listOf("se-1"), h.rig.rejectedEntries.map { it.id })
        assertEquals(listOf("se-2"), h.rig.queued.map { it.id })
    }

    private val cursorsFile get() = JsonFileStore(dir.resolve("donations.json"), DonationCursors.serializer()) { DonationCursors() }

    /** DonoLink, polled from the saved cursor on: its activity is always [items]. */
    private fun TestScope.donoLink(h: Harness, vararg items: JsonObject): DonoLinkSource {
        val feed = object : DonoLinkFeed {
            override suspend fun me() = DonoLinkResult.Ok(DonoLinkMe("DIMENTS", null))
            override suspend fun activity(since: String, cursor: String?) = DonoLinkResult.Ok(DonoLinkPage(items.toList(), false, null))
        }
        return DonoLinkSource(
            feed, { h.handler.handle(it) }, DonationCursorStore(cursorsFile, inCallerSaveContext()), backgroundScope,
            clock = { testScheduler.currentTime }, allSaved = { h.rig.intake.awaitAllSaved(RequestSource.DONOLINK) },
        ).also { it.start() }
    }

    /** Neither pending.json nor the cursor in donations.json knows of it then: DonoLink has to be asked for it again. */
    @Test
    fun aDonationThatWaitsForSpotifySurvivesACrashAlsoWhilePendingJsonCannotBeRead() = runTest {
        val items = arrayOf(donoLinkItem("a", recordedAtMs = 1_000), donoLinkItem("b", recordedAtMs = 2_000))
        val pendingFile = dir.resolve("pending.json").toFile()
        pendingFile.mkdirs() // cannot be read
        val h = harness()
        h.rig.catalog.failure = SpotifyResult.Failed("down")
        val before = donoLink(h, *items)
        awaitUntil("both handed over") { h.rig.catalog.calls.size == 2 }
        advanceTimeBy(20_000)
        settle()
        before.stop() // a power cut

        pendingFile.delete()
        val next = harness()
        donoLink(next, *items)
        awaitUntil("queued after all") { next.rig.queued.size == 2 }
        assertEquals(listOf("dl-a", "dl-b"), next.rig.queued.map { it.id })
        awaitUntil("the cursor past them") { cursorsFile.read().donoLink?.seenAtSince == setOf("b") }
    }

    /** DonoLink cannot send the cheer again, and a cursor that stays behind only brings back what is settled. */
    @Test
    fun aRefusedCheerThatIsOnlyInMemoryDoesNotBringBackADonationTheStreamerRemoved() = runTest {
        val item = donoLinkItem("a", recordedAtMs = 1_000)
        val rejectedFile = dir.resolve("rejected.json").toFile()
        rejectedFile.mkdirs() // cannot be read
        val h = harness()
        val cheer = IncomingRequest(
            "b1", link(idA), linkOnly = true, Requester("Piet", "u1", "piet"), RequestSource.BITS, Payment.Bits(50), receivedAtEpochMs = 0,
        )
        assertIs<IntakeOutcome.Rejected>(h.rig.intake.rejectBeforeRules(cheer, RejectReason.BelowMinimum(100)))
        val before = donoLink(h, item)
        awaitUntil("queued") { h.rig.queued.map { it.id } == listOf("dl-a") }
        advanceTimeBy(5_001) // the next poll
        settle()
        h.rig.controller.remove("dl-a") // and the donor is paid back
        settle()
        before.stop()

        rejectedFile.delete()
        val next = harness()
        donoLink(next, item)
        advanceTimeBy(5_001)
        settle()
        assertEquals(emptyList(), next.rig.queued.map { it.id })
        assertEquals(setOf("a"), cursorsFile.read().donoLink?.seenAtSince)
    }

    private fun donoLinkItem(id: String, recordedAtMs: Long) = buildJsonObject {
        put("id", id)
        put("type", "donation")
        put("platform", "donolink")
        put("recorded_at", Instant.ofEpochMilli(recordedAtMs).toString())
        put("actor", buildJsonObject { put("name", "Jan") })
        put("message", link(idA))
        put("value", 300)
        put("unit", "cents")
        put("currency", "EUR")
    }

    @Test
    fun aTipInAnotherCurrencyThanTheChannelsIsOtherCurrency() = runTest {
        val h = harness()
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(streamElementsCurrency = "EUR", streamElementsMinimumCents = 100)) }
        val out = handled(h, donation(id = "se-1", source = RequestSource.STREAMELEMENTS, currency = "USD", cents = 500))
        assertEquals(RejectReason.OtherCurrency("USD"), assertIs<IntakeOutcome.Rejected>(out).reason)
        assertEquals("Alpha", h.rig.rejectedEntries.single().request?.track?.name, "listed with its track: Add anyway works")
    }

    @Test
    fun anUnknownChannelCurrencyComparesInTheTipsCurrency() = runTest {
        val h = harness()
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(streamElementsCurrency = null, streamElementsMinimumCents = 100)) }
        assertIs<IntakeOutcome.Accepted>(handled(h, donation(id = "se-2", source = RequestSource.STREAMELEMENTS, currency = "USD", cents = 500)))
    }

    @Test
    fun belowTheMinimumIsListedWithItsTrack() = runTest {
        val h = harness()
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(donoLinkMinimumCents = 500)) }
        val out = handled(h, donation(cents = 300))

        assertEquals(RejectReason.BelowMinimumAmount(500, "EUR"), assertIs<IntakeOutcome.Rejected>(out).reason)
        val entry = h.rig.rejectedEntries.single()
        assertEquals("Alpha", entry.request?.track?.name, "listed with its track")
        h.rig.intake.addAnyway(entry.id)
        awaitUntil("added anyway") { h.rig.queued.isNotEmpty() }
        assertEquals(Payment.Money(300, "EUR"), h.rig.queued.single().payment)
    }

    @Test
    fun anotherCurrencyIsListed() = runTest {
        val h = harness()
        val out = handled(h, donation(currency = "usd"))

        assertEquals(RejectReason.OtherCurrency("USD"), assertIs<IntakeOutcome.Rejected>(out).reason)
        assertTrue(out.listed)
        assertEquals(Payment.Money(300, "USD"), h.rig.rejectedEntries.single().payment)
    }

    @Test
    fun streamElementsComparesInTheChannelCurrency() = runTest {
        val h = harness()
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(streamElementsMinimumCents = 200, streamElementsCurrency = "USD")) }
        val ok = handled(h, donation(id = "se-1", currency = "USD", cents = 250, source = RequestSource.STREAMELEMENTS))
        val low = handled(h, donation(id = "se-2", currency = "USD", cents = 150, source = RequestSource.STREAMELEMENTS))

        assertIs<IntakeOutcome.Accepted>(ok)
        assertEquals(RejectReason.BelowMinimumAmount(200, "USD"), assertIs<IntakeOutcome.Rejected>(low).reason)
    }

    @Test
    fun aDonationSeenTwiceIsQueuedOnce() = runTest {
        val h = harness()
        assertIs<IntakeOutcome.Accepted>(handled(h, donation()))
        assertNull(handled(h, donation()), "already here: nothing happens")
        settle()
        assertEquals(1, h.rig.queued.size)
        awaitUntil("the reply") { h.sends.isNotEmpty() }
        settle()
        assertEquals(1, h.sends.size)
    }

    @Test
    fun noReplyWithoutTwitch() = runTest {
        twitch.value = false
        val h = harness()
        assertIs<IntakeOutcome.Accepted>(handled(h, donation()))
        settle()
        assertTrue(h.sends.isEmpty())
    }

    @Test
    fun aPendingDonationRepliesWhenItSettles() = runTest {
        val h = harness()
        h.rig.catalog.failure = SpotifyResult.Failed("down")
        assertEquals(IntakeOutcome.Pending, handled(h, donation()))
        settle()
        assertTrue(h.sends.isEmpty(), "nothing to say yet")

        h.rig.catalog.failure = null
        advanceTimeBy(5_001)
        awaitUntil("the reply once it settled") { h.sends.isNotEmpty() }
        assertTrue(h.sends.single().message.startsWith("Donation request from Jan: "), h.sends.single().message)
        assertEquals(1, h.rig.queued.size)
    }

    @Test
    fun anEmptyNameIsAnonymous() = runTest {
        val h = harness()
        handled(h, donation(name = "   "))
        assertEquals("Anonymous", h.rig.queued.single().requester.displayName)
        handled(h, donation(id = "dl-2", name = null))
        assertEquals("Anonymous", h.rig.queued.last().requester.displayName)
    }

    @Test
    fun donorNamesAreCleaned() = runTest {
        val h = harness()
        handled(h, donation(id = "dl-1", name = "@victim"))
        handled(h, donation(id = "dl-2", name = "Jan\n!skip\t\u0007"))
        handled(h, donation(id = "dl-3", name = " @@ "))

        assertEquals(listOf("victim", "Jan !skip", "Anonymous"), h.rig.queued.map { it.requester.displayName })
        awaitUntil("the replies") { h.sends.size == 3 }
        for (reply in h.sends.map { it.message }) {
            assertTrue('@' !in reply, "no one is tagged: $reply")
            assertTrue('\n' !in reply, "one line: $reply")
        }
    }

    private val idB = "B".repeat(22)

    private fun tip(id: String, message: String = link(idB), cents: Long = 300, currency: String = "EUR", name: String? = "Jan") =
        donation(id, message, cents, currency, name, RequestSource.STREAMELEMENTS)

    /** A harness whose tips must be 2.00 EUR or more, with Bravo in Spotify too. */
    private fun TestScope.tipHarness() = harness().also { h ->
        h.rig.catalog.tracks[idB] = h.rig.track(idB, "Bravo")
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(streamElementsCurrency = "EUR", streamElementsMinimumCents = 200)) }
    }

    /** The first tip's lookup hangs; [others] arrive behind it. Returns the source's worker, which has each its turn. */
    private fun TestScope.behindASlowTip(h: Harness, vararg others: Donation): Job {
        h.rig.catalog.trackGates[idA] = CompletableDeferred()
        val first = tip("se-1", link(idA))
        h.handler.arrive(first)
        val worker = backgroundScope.launch { (listOf(first) + others).forEach { h.handler.decide(it) } }
        awaitUntil("looking up") { h.rig.catalog.calls.isNotEmpty() }
        others.forEach(h.handler::arrive)
        return worker
    }

    /** A kill or a power cut: nobody calls keepForLater. */
    @Test
    fun aTipWaitingBehindASlowLookupIsOnDiskFromItsArrival() = runTest {
        val h = tipHarness()
        val seen = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { h.rig.intake.records.collect { seen += it.incoming.id } }
        val album = "https://open.spotify.com/album/$idB"
        val worker = behindASlowTip(
            h, tip("se-2", name = " "), tip("se-3", cents = 150), tip("se-4", currency = "USD"), tip("se-5", album), tip("se-6", "leuk!"),
        )

        val next = TwitchTestRig(this, dir) // what the next start would find
        assertEquals(listOf("se-1", "se-2", "se-5"), next.pending.pending.value.map { it.id })
        assertEquals("Anonymous", next.pending.pending.value[1].requester.displayName)
        assertEquals(
            mapOf("se-3" to RejectReason.BelowMinimumAmount(200, "EUR"), "se-4" to RejectReason.OtherCurrency("USD")),
            next.rejectedEntries.associate { it.id to it.reason },
            "never waiting: the rules alone would let them in",
        )

        // The app goes on: each has one outcome, in the order they came.
        h.rig.catalog.trackGates.getValue(idA).complete(Unit)
        awaitUntil("all had their turn") { worker.isCompleted }
        assertEquals(listOf("se-1", "se-2"), h.rig.queued.map { it.id })
        assertEquals(setOf("se-3", "se-4", "se-5"), h.rig.rejectedEntries.map { it.id }.toSet())
        assertEquals("Bravo", h.rig.rejectedEntries.single { it.id == "se-3" }.request?.track?.name, "for Add anyway")
        awaitUntil("no longer waiting") { h.rig.pending.pending.value.isEmpty() }
        awaitUntil("replies") { h.sends.size == 5 }
        advanceTimeBy(60_000)
        settle()
        assertEquals(listOf("se-1", "se-2", "se-3", "se-4", "se-5", "se-6"), seen, "in the Log")
        assertEquals(5, h.sends.size, "nothing is tried or answered again")
    }

    @Test
    fun whatADonorTippedForCountsAlsoWhenTheMinimumChangesWhileItWaits() = runTest {
        val h = tipHarness()
        val worker = behindASlowTip(h, tip("se-2", cents = 300), tip("se-3", cents = 150))
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(streamElementsMinimumCents = 500)) }

        h.rig.catalog.trackGates.getValue(idA).complete(Unit)
        awaitUntil("all had their turn") { worker.isCompleted }
        assertEquals(listOf("se-1", "se-2"), h.rig.queued.map { it.id })
        assertEquals(RejectReason.BelowMinimumAmount(200, "EUR"), h.rig.rejectedEntries.single().reason)
        awaitUntil("no longer waiting") { h.rig.pending.pending.value.isEmpty() }
    }

    @Test
    fun aTipThatIsHereAlreadyIsNotKeptAgain() = runTest {
        val h = tipHarness()
        val queued = tip("se-1")
        val refused = tip("se-2", cents = 150)
        handled(h, queued)
        handled(h, refused)
        awaitUntil("settled") { h.rig.pending.pending.value.isEmpty() }
        awaitUntil("replies") { h.sends.size == 2 }

        for (again in listOf(queued, refused)) {
            h.handler.arrive(again)
            assertTrue(h.rig.pending.pending.value.isEmpty())
            assertNull(handled(h, again))
        }
        settle()
        assertEquals(listOf("se-1"), h.rig.queued.map { it.id })
        assertEquals(1, h.rig.rejectedEntries.size)
        assertEquals(2, h.sends.size)
    }

    @Test
    fun aTipThatComesTwiceWhileItWaitsHasOneOutcome() = runTest {
        val h = tipHarness()
        val worker = behindASlowTip(h, tip("se-2"), tip("se-2"), tip("se-3", cents = 150), tip("se-3", cents = 150))
        assertEquals(listOf("se-1", "se-2"), h.rig.pending.pending.value.map { it.id })
        h.rig.catalog.trackGates.getValue(idA).complete(Unit)
        awaitUntil("all had their turn") { worker.isCompleted }
        awaitUntil("no longer waiting") { h.rig.pending.pending.value.isEmpty() }
        settle()
        assertEquals(listOf("se-1", "se-2"), h.rig.queued.map { it.id })
        assertEquals(listOf("se-3"), h.rig.rejectedEntries.map { it.id })
        assertEquals(3, h.sends.size)
    }

    /** The app closes: what a tip is was decided, and saved, when it arrived. */
    @Test
    fun tipsThatArrivedAreKeptForLaterOnce() = runTest {
        val h = tipHarness()
        val seen = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { h.rig.intake.records.collect { seen += it.incoming.id } }
        val others = listOf(tip("se-2"), tip("se-3", cents = 150), tip("se-4", "leuk!"), tip("se-5", cents = 150))
        val worker = behindASlowTip(h, *others.toTypedArray())
        h.rig.settings.tryUpdate { it.copy(donations = it.donations.copy(streamElementsMinimumCents = 500)) }
        h.rig.intake.dismiss("se-5")
        worker.cancel()
        settle()

        keptForLater(h, listOf(tip("se-1", link(idA))) + others)
        assertEquals(listOf("se-1", "se-2"), TwitchTestRig(this, dir).pending.pending.value.map { it.id })
        assertEquals(listOf("se-3"), h.rig.rejectedEntries.map { it.id }, "what the streamer dismissed stays gone")
        assertEquals(listOf("se-3", "se-4", "se-5"), seen, "in the Log; the others are once they are looked up")
    }

    @Test
    fun aTipDismissedWhileItsTrackIsLookedUpStaysGoneWhenTheAppCloses() = runTest {
        val h = tipHarness()
        h.rig.catalog.trackGates[idB] = CompletableDeferred()
        val low = tip("se-1", cents = 150)
        h.handler.arrive(low)
        val worker = backgroundScope.launch { h.handler.decide(low) }
        awaitUntil("looking up") { h.rig.catalog.calls.isNotEmpty() }
        h.rig.intake.dismiss("se-1")
        worker.cancel()
        settle()

        keptForLater(h, listOf(low))
        assertEquals(emptyList(), h.rig.rejectedEntries.map { it.id })
    }

    /** The app closes with [donations] the source did not finish. */
    private fun TestScope.keptForLater(h: Harness, donations: List<Donation>) {
        val kept = CompletableDeferred<Unit>()
        backgroundScope.launch {
            h.handler.keepForLater(donations)
            kept.complete(Unit)
        }
        awaitUntil("kept") { kept.isCompleted }
    }

    /** Only the queue's file knows that it played, and that is read after the tip came in again. */
    @Test
    fun aTipThatPlayedBeforeIsNotQueuedAgainWhenQueueJsonIsReadLate() = runTest {
        val again = tip("se-1")
        val queueFile = dir.resolve("queue.json").toFile()
        queueFile.mkdirs() // cannot be read
        val h = tipHarness()
        h.handler.arrive(again)
        assertEquals(listOf("se-1"), h.rig.pending.pending.value.map { it.id }, "nobody can tell yet")
        val outcome = backgroundScope.async { h.handler.decide(again) }
        settle()
        assertTrue(outcome.isActive, "it waits for the queue")

        val played = Request(
            "se-1", h.rig.track(idB, "Bravo"), Requester("Jan"), RequestSource.STREAMELEMENTS, Payment.Money(300, "EUR"), createdAtEpochMs = 0,
        )
        queueFile.delete()
        JsonFileStore(queueFile.toPath(), PersistedPlayback.serializer()) { PersistedPlayback() }
            .write(PersistedPlayback(history = listOf(PlayedEntry(played, playedAtEpochMs = 0))))
        advanceTimeBy(60_000)
        awaitUntil("decided") { outcome.isCompleted }
        settle()
        assertNull(outcome.getCompleted())
        assertTrue(h.rig.queued.isEmpty())
        assertTrue(h.rig.pending.pending.value.isEmpty())
        assertTrue(h.sends.isEmpty(), "the donor heard of it when it was queued")
    }

    /** The app closes before the source got to them: Spotify may not answer in time any more. */
    @Test
    fun donationsKeptForLaterDoNotWaitForSpotify() = runTest {
        val h = harness()
        assertIs<IntakeOutcome.Accepted>(handled(h, donation(id = "dl-0")))
        val lookups = h.rig.catalog.calls.size
        val seen = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { h.rig.intake.records.collect { seen += it.incoming.id } }

        val kept = CompletableDeferred<Unit>()
        backgroundScope.launch {
            h.handler.keepForLater(
                listOf(
                    donation(id = "dl-0"), // here already: it was being answered
                    donation(id = "dl-1"),
                    donation(id = "dl-2", currency = "USD"),
                    donation(id = "dl-3", cents = 50),
                    donation(id = "dl-4", message = "bedankt voor de stream!"),
                    donation(id = "dl-5"),
                ),
            )
            kept.complete(Unit)
        }
        awaitUntil("kept") { kept.isCompleted }
        assertEquals(lookups, h.rig.catalog.calls.size, "no lookup")
        val pending = JsonFileStore(dir.resolve("pending.json"), ListSerializer(IncomingRequest.serializer())) { emptyList() }.read()
        assertEquals(listOf("dl-1", "dl-5"), pending.map { it.id }, "for the next start")
        assertEquals(
            mapOf("dl-2" to RejectReason.OtherCurrency("USD"), "dl-3" to RejectReason.BelowMinimumAmount(100, "EUR")),
            h.rig.rejectedEntries.associate { it.id to it.reason },
        )
        assertEquals(listOf("dl-2", "dl-3", "dl-4"), seen, "in the Log; the others are once they are looked up")
    }
}
