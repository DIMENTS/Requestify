package nl.diments.requestify.core.intake

import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import nl.diments.requestify.core.storage.inCallerSaveContext
import nl.diments.requestify.core.blacklist.Blacklist
import nl.diments.requestify.core.blacklist.BlacklistStore
import nl.diments.requestify.core.blacklist.BlockedArtist
import nl.diments.requestify.core.blacklist.BlockedTrack
import nl.diments.requestify.core.blacklist.BlockedViewer
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.playback.FakeSpotifyPlayer
import nl.diments.requestify.core.playback.PlaybackController
import nl.diments.requestify.core.playback.RemoveReason
import nl.diments.requestify.core.playback.RemovedRequest
import nl.diments.requestify.core.playback.RequestEvent
import nl.diments.requestify.core.queue.PersistedPlayback
import nl.diments.requestify.core.queue.PlayedEntry
import nl.diments.requestify.core.queue.QueueStore
import nl.diments.requestify.core.queue.RequestQueue
import nl.diments.requestify.core.rules.Rules
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.spotify.ShortLinkAnswer
import nl.diments.requestify.core.spotify.SpotifyResult
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.SaveContext

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class RequestIntakeTest {
    private lateinit var dir: Path

    @BeforeTest fun setUp() { dir = createTempDirectory("requestify-intake") }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private val catalog = FakeSpotifyCatalog()
    private val shortLinks = FakeShortLinks()
    private val settings by lazy {
        SettingsStore(JsonFileStore(dir.resolve("settings.json"), Settings.serializer()) { Settings() }, inCallerSaveContext())
    }
    private val open = MutableStateFlow(true)
    private var newIds = 0

    private val idA = "A".repeat(22)
    private val idB = "B".repeat(22)
    private fun link(id: String) = "https://open.spotify.com/track/$id"

    private fun track(id: String, artist: String = "Artist", artistId: String = "art-$id", playable: Boolean = true) =
        Track(id, "spotify:track:$id", "Song $id", listOf(artist), 200_000, false, null, listOf(artistId), playable)

    private fun incoming(
        id: String,
        input: String = link(idA),
        viewer: String = "u-$id",
        source: RequestSource = RequestSource.CHAT,
        payment: Payment? = null,
        linkOnly: Boolean = false,
        sourceRef: String? = null,
        at: Long = 1L,
    ) = IncomingRequest(id, input, linkOnly, Requester("V $viewer", viewer, viewer), source, payment, sourceRef, at)

    /** A cheer with a Spotify link. */
    private fun cheer(id: String, input: String = link(idA), at: Long = 1L) =
        incoming(id, input, linkOnly = true, payment = Payment.Bits(500), source = RequestSource.BITS, at = at)

    private class Parts(
        val player: FakeSpotifyPlayer,
        val controller: PlaybackController,
        val blacklist: BlacklistStore,
        val rejected: RejectedStore,
        val pending: PendingResolveStore,
        val intake: RequestIntake,
        val job: Job,
    )

    /** An intake on the files in [dir]; calling it again builds a second one on the same files. */
    private fun TestScope.parts(): Parts {
        val job = Job(backgroundScope.coroutineContext[Job])
        val player = FakeSpotifyPlayer { testScheduler.currentTime }
        val blacklist = BlacklistStore(JsonFileStore(dir.resolve("blacklist.json"), Blacklist.serializer()) { Blacklist() }, saves())
        val controller = PlaybackController(
            player = player,
            store = QueueStore(JsonFileStore(dir.resolve("queue.json"), PersistedPlayback.serializer()) { PersistedPlayback() }),
            requestsOpen = open,
            paidPriority = { true },
            scope = backgroundScope,
            clock = { testScheduler.currentTime },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            isBlocked = { blacklist.blacklist.value.blockOf(it) != null },
        )
        val rejected = RejectedStore(JsonFileStore(dir.resolve("rejected.json"), ListSerializer(RejectedEntry.serializer())) { emptyList() }, saves())
        val pending = pendingStore()
        val intake = RequestIntake(
            controller, catalog, settings, blacklist, rejected, pending, open,
            CoroutineScope(backgroundScope.coroutineContext + job),
            clock = { testScheduler.currentTime }, shortLinks = shortLinks, retryDelaysMs = listOf(5_000, 15_000),
            newId = { "new-${++newIds}" },
        )
        return Parts(player, controller, blacklist, rejected, pending, intake, job)
    }

    /** The stores save in the background on the test scheduler, as in the app. */
    private fun TestScope.saves() = SaveContext(backgroundScope, { testScheduler.currentTime }, StandardTestDispatcher(testScheduler))

    private fun TestScope.pendingStore() =
        PendingResolveStore(JsonFileStore(dir.resolve("pending.json"), ListSerializer(IncomingRequest.serializer())) { emptyList() }, saves())

    @Test
    fun linkResolvesAndIsQueuedWithPosition() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.tracks[idB] = track(idB)
        val p = parts()
        val first = p.intake.submit(incoming("r1", viewer = "u1"))
        val second = p.intake.submit(incoming("r2", input = link(idB), viewer = "u2"))

        assertIs<IntakeOutcome.Accepted>(first)
        assertEquals(1, first.position)
        assertEquals("r1", first.request.id)
        assertEquals(RequestSource.CHAT, first.request.source)
        assertEquals(2, assertIs<IntakeOutcome.Accepted>(second).position)
    }

    @Test
    fun searchTakesFirstPlayableResult() = runTest {
        catalog.searchResult = SpotifyResult.Ok(listOf(track("x1", playable = false), track("x2"), track("x3")))
        val p = parts()
        val out = p.intake.submit(incoming("r1", input = "some song"))

        assertEquals("x2", assertIs<IntakeOutcome.Accepted>(out).request.track.id)
        assertEquals(listOf("search:some song:5"), catalog.calls)
    }

    @Test
    fun albumLinkIsNotATrackAndListed() = runTest {
        val p = parts()
        val out = p.intake.submit(incoming("r1", input = "https://open.spotify.com/album/$idA"))

        assertEquals(IntakeOutcome.Rejected(RejectReason.NotATrack("album"), null, listed = true), out)
        assertEquals(listOf("r1"), p.rejected.entries.value.map { it.id })
        assertEquals(RejectReason.NotATrack("album"), p.rejected.entries.value.single().reason)
        assertTrue(catalog.calls.isEmpty())
    }

    @Test
    fun aLinkToAnotherServiceIsRejectedWithoutASearch() = runTest {
        val p = parts()
        val out = p.intake.submit(incoming("r1", input = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"))

        val reason = RejectReason.NotATrack(RejectReason.NotATrack.OTHER_LINK)
        assertEquals(IntakeOutcome.Rejected(reason, null, listed = true), out)
        assertEquals(reason, p.rejected.entries.value.single().reason)
        assertTrue(catalog.calls.isEmpty())
    }

    @Test
    fun bitsWithoutLinkIsIgnored() = runTest {
        val p = parts()
        val bits = incoming("r1", input = "cheer100 nice song", linkOnly = true, payment = Payment.Bits(100), source = RequestSource.BITS)

        assertEquals(IntakeOutcome.Ignored, p.intake.submit(bits))
        assertTrue(p.rejected.entries.value.isEmpty())
        assertTrue(p.pending.pending.value.isEmpty())
        assertTrue(catalog.calls.isEmpty())
    }

    @Test
    fun shortLinkIsFollowedToItsTrack() = runTest {
        catalog.tracks[idA] = track(idA)
        shortLinks.leadsTo("https://spotify.link/abc123", "https://spotify.app.link/abc123?_p=x")
        shortLinks.leadsTo("https://spotify.app.link/abc123?_p=x", "${link(idA)}?si=zz")
        val p = parts()
        val out = p.intake.submit(incoming("r1", input = "this one spotify.link/abc123 pls"))

        assertEquals(idA, assertIs<IntakeOutcome.Accepted>(out).request.track.id)
        assertEquals(listOf("track:$idA"), catalog.calls) // the link text is never searched
    }

    @Test
    fun shortLinkThatLeadsNowhereIsRejectedAndListed() = runTest {
        val p = parts()
        val free = p.intake.submit(incoming("r1", input = "https://spotify.link/nothing"))
        val paid = p.intake.submit(
            incoming("r2", input = "Cheer100 https://spotify.link/nothing", linkOnly = true, payment = Payment.Bits(100), source = RequestSource.BITS),
        )

        assertEquals(IntakeOutcome.Rejected(RejectReason.ShortLinkUnresolved, null, listed = true), free)
        assertEquals(IntakeOutcome.Rejected(RejectReason.ShortLinkUnresolved, null, listed = true), paid)
        assertEquals(listOf("r1", "r2"), p.rejected.entries.value.map { it.id }.sorted())
        assertTrue(catalog.calls.isEmpty())
    }

    @Test
    fun paidShortLinkWaitsWhileItCannotBeFollowed() = runTest {
        catalog.tracks[idA] = track(idA)
        shortLinks.answers["https://spotify.link/abc123"] = ShortLinkAnswer.Unreachable
        val p = parts()
        val paid = incoming("p1", input = "spotify.link/abc123", linkOnly = true, payment = Payment.Bits(100), source = RequestSource.BITS)

        assertEquals(IntakeOutcome.Pending, p.intake.submit(paid))
        shortLinks.leadsTo("https://spotify.link/abc123", link(idA))
        advanceTimeBy(5_001)
        runCurrent()

        assertEquals(listOf("p1"), p.controller.queue.value.items.map { it.id })
        assertTrue(p.pending.pending.value.isEmpty())
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    @Test
    fun unknownTrackAndUnplayableTrackAreRejected() = runTest {
        catalog.tracks[idB] = track(idB, playable = false)
        val p = parts()

        assertEquals(RejectReason.NoMatch, assertIs<IntakeOutcome.Rejected>(p.intake.submit(incoming("r1", input = link(idA)))).reason)
        assertEquals(RejectReason.Unplayable, assertIs<IntakeOutcome.Rejected>(p.intake.submit(incoming("r2", input = link(idB)))).reason)
        assertEquals(RejectReason.NoMatch, assertIs<IntakeOutcome.Rejected>(p.intake.submit(incoming("r3", input = "nothing"))).reason)
    }

    @Test
    fun freeRequestWhileSpotifyDownIsRejectedSpotifyUnavailable() = runTest {
        catalog.failure = SpotifyResult.Failed("boom")
        val p = parts()
        val out = p.intake.submit(incoming("r1"))

        assertEquals(IntakeOutcome.Rejected(RejectReason.SpotifyUnavailable, null, listed = true), out)
        assertEquals(RejectReason.SpotifyUnavailable, p.rejected.entries.value.single().reason)
        assertTrue(p.pending.pending.value.isEmpty())
    }

    @Test
    fun paidRequestWaitsForSpotifyAcrossRestart() = runTest {
        catalog.failure = SpotifyResult.Failed("boom")
        val paid = incoming("p1", payment = Payment.Bits(500), source = RequestSource.BITS)
        val first = parts()
        assertEquals(IntakeOutcome.Pending, first.intake.submit(paid))
        runCurrent()
        assertEquals(listOf(paid), pendingStore().pending.value) // on disk
        first.job.cancel() // the app is closed

        catalog.failure = null
        catalog.tracks[idA] = track(idA)
        val second = parts()
        val settled = mutableListOf<Pair<IncomingRequest, IntakeOutcome>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { second.intake.pendingResolved.collect { settled += it } }
        second.intake.start()
        advanceTimeBy(5_001)
        runCurrent()

        assertEquals(1, settled.size)
        assertEquals(paid, settled.single().first)
        assertIs<IntakeOutcome.Accepted>(settled.single().second)
        assertEquals(listOf("p1"), second.controller.queue.value.items.map { it.id })
        assertTrue(pendingStore().pending.value.isEmpty())
    }

    @Test
    fun pendingRequestStaysPendingWhileSpotifyStaysDown() = runTest {
        catalog.failure = SpotifyResult.Failed("boom")
        val p = parts()
        p.intake.submit(incoming("p1", payment = Payment.Bits(500), source = RequestSource.BITS))
        advanceTimeBy(5_001); runCurrent()
        advanceTimeBy(15_001); runCurrent()
        advanceTimeBy(15_001); runCurrent() // the last delay repeats

        assertEquals(listOf("p1"), p.pending.pending.value.map { it.id })
        assertEquals(4, catalog.calls.size) // the submit and three retries
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    @Test
    fun blockedViewerFreeRequestIsNotListedButPaidIs() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        p.blacklist.addViewer("u1", "viewer1", null, 0)

        val free = p.intake.submit(incoming("r1", viewer = "u1"))
        assertEquals(IntakeOutcome.Rejected(RejectReason.ViewerBlocked, null, listed = false), free)
        assertTrue(p.rejected.entries.value.isEmpty())
        assertTrue(catalog.calls.isEmpty(), "Spotify is not asked for a blocked viewer")

        val paid = p.intake.submit(incoming("r2", viewer = "u1", payment = Payment.Bits(300), source = RequestSource.BITS))
        assertEquals(RejectReason.ViewerBlocked, assertIs<IntakeOutcome.Rejected>(paid).reason)
        assertTrue(paid.listed)
        assertEquals(listOf("r2"), p.rejected.entries.value.map { it.id })
        assertTrue(p.controller.queue.value.items.isEmpty())
    }

    @Test
    fun cooldownIsAtomicWithSubmit() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.tracks[idB] = track(idB)
        settings.tryUpdate { it.copy(rules = Rules(cooldownMinutes = 5)) }
        val p = parts()

        val first = p.intake.submit(incoming("r1", viewer = "u1"))
        val second = p.intake.submit(incoming("r2", input = link(idB), viewer = "u1"))

        assertIs<IntakeOutcome.Accepted>(first)
        assertIs<RejectReason.Cooldown>(assertIs<IntakeOutcome.Rejected>(second).reason)
        assertEquals(listOf("r1"), p.controller.queue.value.items.map { it.id })
    }

    @Test
    fun aRejectedRequestDoesNotStartTheCooldown() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.tracks[idB] = track(idB).copy(explicit = true)
        settings.tryUpdate { it.copy(rules = Rules(cooldownMinutes = 5, blockExplicit = true)) }
        val p = parts()

        assertIs<IntakeOutcome.Rejected>(p.intake.submit(incoming("r1", input = link(idB), viewer = "u1")))
        assertIs<IntakeOutcome.Accepted>(p.intake.submit(incoming("r2", viewer = "u1")))
    }

    @Test
    fun addAnywaySkipsRulesAndRemovesEntry() = runTest {
        catalog.tracks[idA] = track(idA)
        settings.tryUpdate { it.copy(rules = Rules(maxQueueLength = 0)) }
        val p = parts()
        val out = p.intake.submit(incoming("r1"))
        assertEquals(RejectReason.QueueFull(0), assertIs<IntakeOutcome.Rejected>(out).reason)

        p.intake.addAnyway("r1")
        runCurrent()

        val queued = p.controller.queue.value.items.single()
        assertEquals("r1", queued.id)
        assertTrue(queued.rulesWaived)
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    @Test
    fun dismissRemovesEntry() = runTest {
        val p = parts()
        p.intake.submit(incoming("r1", input = "https://open.spotify.com/album/$idA"))
        p.intake.dismiss("r1")
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    @Test
    fun blockArtistSweepsQueuedViewerRequestsButNotOwnOrWaived() = runTest {
        val p = parts()
        fun queued(id: String, source: RequestSource = RequestSource.CHAT, waived: Boolean = false, artistId: String = "bad") =
            Request(id, track("t-$id", "Bad", artistId), Requester("V", "v-$id", "u-$id"), source, null, 1L, rulesWaived = waived)
        p.controller.enqueue(queued("manual", RequestSource.MANUAL))
        p.controller.enqueue(queued("waived", waived = true))
        p.controller.enqueue(queued("chat"))
        p.controller.enqueue(queued("other", artistId = "good"))
        runCurrent()
        val events = mutableListOf<RequestEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { p.controller.events.collect { events += it } }

        assertTrue(p.intake.blockArtist("bad", "Bad", null))
        runCurrent()

        assertEquals(listOf("manual", "waived", "other"), p.controller.queue.value.items.map { it.id })
        val entry = p.rejected.entries.value.single()
        assertEquals("chat", entry.id)
        assertEquals(RejectReason.ArtistBlocked, entry.reason)
        assertEquals("chat", entry.request?.id)
        val removed = events.filterIsInstance<RequestEvent.Removed>().single()
        assertEquals("chat", removed.request.id)
        assertEquals(RemoveReason.Blacklisted, removed.why)
    }

    @Test
    fun blockViewerSweepDoesNotListTheirFreeRequestsButListsPaid() = runTest {
        val p = parts()
        fun queued(id: String, payment: Payment?) =
            Request(id, track("t-$id"), Requester("V", "v", "u1"), RequestSource.CHAT, payment, 1L)
        p.controller.enqueue(queued("free", null))
        p.controller.enqueue(queued("paid", Payment.Bits(100)))
        runCurrent()

        assertTrue(p.intake.blockViewer("u1", "v", "mod"))
        runCurrent()

        assertTrue(p.controller.queue.value.items.isEmpty())
        assertEquals(listOf("paid"), p.rejected.entries.value.map { it.id })
        assertEquals(RejectReason.ViewerBlocked, p.rejected.entries.value.single().reason)
    }

    /** Makes writes of [name] fail (a directory sits where its temp file goes) until [healWrites]. */
    private fun breakWrites(name: String) { dir.resolve("$name.tmp").toFile().mkdirs() }
    private fun healWrites(name: String) { dir.resolve("$name.tmp").toFile().deleteRecursively() }

    @Test
    fun blockedViewerFreeRejectionsOfAnyReasonAreNotListed() = runTest {
        catalog.tracks[idB] = track(idB, playable = false)
        val p = parts()
        p.blacklist.addViewer("u1", "viewer1", null, 0)

        val album = p.intake.submit(incoming("r1", input = "https://open.spotify.com/album/$idA", viewer = "u1"))
        val noMatch = p.intake.submit(incoming("r2", input = "asdf", viewer = "u1"))
        val unplayable = p.intake.submit(incoming("r3", input = link(idB), viewer = "u1"))

        listOf(album, noMatch, unplayable).forEach { assertEquals(false, assertIs<IntakeOutcome.Rejected>(it).listed) }
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    @Test
    fun blockedViewerFreeRequestWhileSpotifyDownIsNotListed() = runTest {
        catalog.failure = SpotifyResult.Failed("boom")
        val p = parts()
        p.blacklist.addViewer("u1", "viewer1", null, 0)

        val out = p.intake.submit(incoming("r1", viewer = "u1"))

        assertEquals(IntakeOutcome.Rejected(RejectReason.ViewerBlocked, null, listed = false), out)
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    @Test
    fun aFreeRequestThatIsRefusedWhateverItsSongIsCostsNoSpotifyCall() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        suspend fun refused(id: String, viewer: String = "u1", source: RequestSource = RequestSource.CHAT): RejectReason {
            catalog.calls.clear()
            val out = assertIs<IntakeOutcome.Rejected>(p.intake.submit(incoming(id, viewer = viewer, source = source)))
            assertTrue(catalog.calls.isEmpty(), "$id: ${catalog.calls}")
            assertTrue(out.listed)
            val entry = p.rejected.entries.value.first()
            assertEquals(listOf(id, null, link(idA), out.reason), listOf(entry.id, entry.request, entry.input, entry.reason))
            return out.reason
        }

        open.value = false
        assertEquals(RejectReason.Closed, refused("closed"))
        assertEquals(RejectReason.Closed, refused("closed-redemption", source = RequestSource.CHANNEL_POINTS))
        open.value = true
        settings.tryUpdate { it.copy(rules = Rules(maxQueueLength = 0)) }
        assertEquals(RejectReason.QueueFull(0), refused("full"))
        settings.tryUpdate { it.copy(rules = Rules(maxPerViewer = 1, cooldownMinutes = 5)) }
        assertIs<IntakeOutcome.Accepted>(p.intake.submit(incoming("in", viewer = "u1")))
        assertEquals(RejectReason.ViewerLimit(1), refused("limit"))
        settings.tryUpdate { it.copy(rules = Rules(cooldownMinutes = 5)) }
        assertEquals(RejectReason.Cooldown(300_000), refused("cooldown"))
    }

    /** The four lookups within a minute that gave nothing, one every ten seconds. */
    private suspend fun TestScope.fourLookupsForNothing(p: Parts) {
        repeat(4) { i ->
            assertEquals(RejectReason.NoMatch, assertIs<IntakeOutcome.Rejected>(p.intake.submit(incoming("n$i", input = "asdf $i", viewer = "u1"))).reason)
            advanceTimeBy(10_000)
        }
        assertEquals(4, catalog.calls.size)
        catalog.calls.clear()
    }

    @Test
    fun aViewerWhoKeepsAskingForNothingIsToldOnceAndThenIgnoredForAMinute() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        val records = recordsOf(p)
        fourLookupsForNothing(p)

        val told = p.intake.submit(incoming("told", viewer = "u1"))
        assertEquals(IntakeOutcome.Rejected(RejectReason.Cooldown(60_000, heldBack = true), null, listed = true), told)
        advanceTimeBy(20_000)
        val ignored = p.intake.submit(incoming("ignored", viewer = "u1"))
        assertEquals(IntakeOutcome.Rejected(RejectReason.Cooldown(40_000, heldBack = true), null, listed = false), ignored)
        assertEquals(IntakeOutcome.Rejected(RejectReason.Cooldown(40_000, heldBack = true), null, listed = false), p.intake.submit(incoming("album", input = "https://open.spotify.com/album/$idA", viewer = "u1")))
        assertTrue(catalog.calls.isEmpty(), "${catalog.calls}")
        assertEquals(listOf("told", "n3", "n2", "n1", "n0"), p.rejected.entries.value.map { it.id })
        assertEquals(listOf("told", "ignored", "album"), records.map { it.incoming.id }.takeLast(3), "the Log has them all")
        assertIs<IntakeOutcome.Accepted>(p.intake.submit(incoming("other", viewer = "u2")), "only that viewer")

        advanceTimeBy(40_001)
        assertEquals(RejectReason.Duplicate, assertIs<IntakeOutcome.Rejected>(p.intake.submit(incoming("again", viewer = "u1"))).reason)
    }

    @Test
    fun anAcceptedRequestOrAMinuteEndsTheCount() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        repeat(3) { p.intake.submit(incoming("n$it", input = "asdf", viewer = "u1")) }
        assertIs<IntakeOutcome.Accepted>(p.intake.submit(incoming("in", viewer = "u1")))
        repeat(4) { p.intake.submit(incoming("m$it", input = "asdf", viewer = "u1")) }
        advanceTimeBy(60_001)

        assertEquals(RejectReason.NoMatch, assertIs<IntakeOutcome.Rejected>(p.intake.submit(incoming("later", input = "asdf", viewer = "u1"))).reason)
    }

    /** Points are spent: such a viewer always hears what became of it. Paid requests are never limited at all. */
    @Test
    fun redemptionsAndPaidRequestsAreNeverHeldBack() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        fourLookupsForNothing(p)
        p.intake.submit(incoming("told", viewer = "u1"))

        repeat(6) { i ->
            val redeemed = p.intake.submit(incoming("cp$i", input = "asdf", viewer = "u1", source = RequestSource.CHANNEL_POINTS))
            assertEquals(IntakeOutcome.Rejected(RejectReason.NoMatch, null, listed = true), redeemed)
        }
        assertIs<IntakeOutcome.Accepted>(p.intake.submit(incoming("paid", viewer = "u1", payment = Payment.Bits(100), source = RequestSource.BITS)))
    }

    /** The early look saves a call; what counts is the one while the request is added. */
    @Test
    fun whatChangesDuringTheLookupStillCounts() = runTest {
        catalog.tracks[idA] = track(idA)
        val gate = CompletableDeferred<Unit>()
        catalog.trackGates[idA] = gate
        val p = parts()
        var out: IntakeOutcome? = null
        backgroundScope.launch { out = p.intake.submit(incoming("r1")) }
        runCurrent()
        assertEquals(listOf("track:$idA"), catalog.calls)

        open.value = false
        gate.complete(Unit)
        runCurrent()
        assertEquals(IntakeOutcome.Rejected(RejectReason.Closed, track(idA), listed = true), out)
        assertTrue(p.controller.queue.value.items.isEmpty())
    }

    @Test
    fun aPaidRequestIsNotCheckedBeforeItsLookup() = runTest {
        catalog.tracks[idA] = track(idA)
        open.value = false
        settings.tryUpdate { it.copy(rules = Rules(maxQueueLength = 0, maxPerViewer = 0)) }
        val p = parts()

        assertIs<IntakeOutcome.Accepted>(p.intake.submit(cheer("c1")))
        p.blacklist.addViewer("u-c2", "c2", null, 0)
        val blocked = assertIs<IntakeOutcome.Rejected>(p.intake.submit(cheer("c2")))
        assertEquals(RejectReason.ViewerBlocked to track(idA), blocked.reason to blocked.track)
    }

    /** A catch-up can hand over a redemption that is queued already: closed or not, it stays where it is. */
    @Test
    fun aRequestThatIsHereAlreadyIsNotRefusedWhenItComesAgain() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        p.intake.submit(incoming("r1", source = RequestSource.CHANNEL_POINTS))
        open.value = false

        assertIs<IntakeOutcome.Accepted>(p.intake.submit(incoming("r1", source = RequestSource.CHANNEL_POINTS)))
        assertEquals(listOf("r1"), p.controller.queue.value.items.map { it.id })
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    /** Refused while requests were closed, so its song was never looked up. */
    private suspend fun TestScope.partsWithARequestWithoutItsSong(input: String = link(idA)): Parts {
        val p = parts()
        open.value = false
        p.intake.submit(incoming("r1", input = input))
        runCurrent()
        assertTrue(catalog.calls.isEmpty())
        assertTrue(p.rejected.entries.value.single().canAddAnyway)
        return p
    }

    @Test
    fun addAnywayLooksUpTheSongOfARequestThatWasRefusedWithoutIt() = runTest {
        catalog.tracks[idA] = track(idA)
        val gate = CompletableDeferred<Unit>()
        catalog.trackGates[idA] = gate
        val p = partsWithARequestWithoutItsSong()
        val records = recordsOf(p)

        p.intake.addAnyway("r1")
        p.intake.addAnyway("r1") // a second click while it is looked up
        runCurrent()
        assertEquals(mapOf("r1" to AddAnywayLookup.LookingUp), p.intake.addAnywayLookups.value)
        assertEquals(listOf("r1"), p.rejected.entries.value.map { it.id })

        gate.complete(Unit)
        runCurrent()
        val queued = p.controller.queue.value.items.single()
        assertEquals(listOf("r1", track(idA), "u-r1", RequestSource.CHAT, true), listOf(queued.id, queued.track, queued.requester.login, queued.source, queued.rulesWaived))
        assertTrue(p.rejected.entries.value.isEmpty())
        assertTrue(p.intake.addAnywayLookups.value.isEmpty())
        assertEquals(listOf("track:$idA"), catalog.calls)
        assertIs<IntakeOutcome.Accepted>(records.single().outcome)
    }

    @Test
    fun addAnywayLooksUpWhatTheViewerTyped() = runTest {
        catalog.searchResult = SpotifyResult.Ok(listOf(track(idB)))
        val p = partsWithARequestWithoutItsSong(input = "some song")

        p.intake.addAnyway("r1")
        runCurrent()
        assertEquals(listOf("search:some song:5"), catalog.calls)
        assertEquals(listOf(idB), p.controller.queue.value.items.map { it.track.id })
    }

    @Test
    fun addAnywayKeepsTheEntryWhileSpotifyDoesNotAnswer() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = partsWithARequestWithoutItsSong()
        catalog.failure = SpotifyResult.Failed("boom")

        p.intake.addAnyway("r1")
        runCurrent()
        assertEquals(mapOf("r1" to AddAnywayLookup.Failed(RejectReason.SpotifyUnavailable)), p.intake.addAnywayLookups.value)
        assertEquals(RejectReason.Closed, p.rejected.entries.value.single().reason, "why it was refused stays")
        assertTrue(p.controller.queue.value.items.isEmpty())

        catalog.failure = null
        p.intake.addAnyway("r1")
        runCurrent()
        assertEquals(listOf("r1"), p.controller.queue.value.items.map { it.id })
        assertTrue(p.intake.addAnywayLookups.value.isEmpty())
    }

    @Test
    fun addAnywaySaysSoWhenThereIsNoSuchSong() = runTest {
        val p = partsWithARequestWithoutItsSong(input = "asdf")

        p.intake.addAnyway("r1")
        runCurrent()
        assertEquals(mapOf("r1" to AddAnywayLookup.Failed(RejectReason.NoMatch)), p.intake.addAnywayLookups.value)
        assertEquals(listOf("r1"), p.rejected.entries.value.map { it.id })

        p.intake.dismiss("r1")
        assertTrue(p.intake.addAnywayLookups.value.isEmpty())
    }

    @Test
    fun aRequestDismissedWhileItIsLookedUpIsNotAdded() = runTest {
        catalog.tracks[idA] = track(idA)
        val gate = CompletableDeferred<Unit>()
        catalog.trackGates[idA] = gate
        val p = partsWithARequestWithoutItsSong()
        p.intake.addAnyway("r1")
        runCurrent()

        p.intake.dismiss("r1")
        gate.complete(Unit)
        runCurrent()
        assertTrue(p.controller.queue.value.items.isEmpty())
        assertTrue(p.rejected.entries.value.isEmpty())
        assertTrue(p.intake.addAnywayLookups.value.isEmpty())
    }

    @Test
    fun addAnywayIsOnlyOfferedWithoutASongWhenThereCanBeOne() {
        fun entry(input: String, reason: RejectReason, payment: Payment? = null) =
            RejectedEntry("r", null, input, Requester("V"), RequestSource.CHAT, payment, reason, 0, refunded = false)
        for (reason in listOf(RejectReason.Closed, RejectReason.QueueFull(25), RejectReason.Cooldown(1), RejectReason.SpotifyUnavailable)) {
            assertTrue(entry(link(idA), reason).canAddAnyway, "$reason")
            assertTrue(entry("a song", reason).canAddAnyway, "$reason")
        }
        for (reason in listOf(RejectReason.NotATrack("album"), RejectReason.NoMatch, RejectReason.Unplayable, RejectReason.ShortLinkUnresolved)) {
            assertFalse(entry(link(idA), reason).canAddAnyway, "$reason")
        }
        val bits = Payment.Bits(10)
        assertTrue(entry("Cheer10 ${link(idA)}", RejectReason.BelowMinimum(100), bits).canAddAnyway)
        assertFalse(entry("https://open.spotify.com/album/$idA", RejectReason.BelowMinimum(100), bits).canAddAnyway)
        assertTrue(entry("a song", RejectReason.BelowMinimum(100), bits).canAddAnyway, "asked for with the request command")
        assertFalse(entry("https://youtu.be/dQw4w9WgXcQ", RejectReason.BelowMinimum(100), bits).canAddAnyway)
    }

    @Test
    fun blockingAnArtistRemovesItsRequestsBeforeItReturns() = runTest {
        val p = parts()
        p.controller.enqueue(Request("x", track("t-x", "Bad", "bad"), Requester("V", "v", "u1"), RequestSource.CHAT, null, 1L))
        runCurrent()
        assertTrue(p.intake.blockArtist("bad", "Bad", null))
        // No runCurrent: a skip that follows at once (Block artist on Now Playing) must not hand this request over.
        assertTrue(p.controller.queue.value.items.isEmpty(), "gone before the block returns")
    }

    @Test
    fun aSweptRequestLeavesTheQueueOnlyOnceItsEntryIsOnDisk() = runTest {
        val p = parts()
        p.controller.enqueue(Request("paid", track("t-paid", "Bad", "bad"), Requester("V", "v", "u1"), RequestSource.BITS, Payment.Bits(100), 1L))
        runCurrent()
        val events = mutableListOf<RequestEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { p.controller.events.collect { events += it } }
        breakWrites("rejected.json")

        assertTrue(p.intake.blockArtist("bad", "Bad", null))
        runCurrent()

        assertEquals(listOf("paid"), p.controller.queue.value.items.map { it.id }, "stays queued while its entry is not on disk")
        assertTrue(events.filterIsInstance<RequestEvent.Removed>().isEmpty())
        assertEquals(listOf("paid"), p.rejected.entries.value.map { it.id }, "listed at once, saving retried")

        healWrites("rejected.json")
        advanceTimeBy(30_000); runCurrent()
        assertTrue(p.controller.queue.value.items.isEmpty(), "leaves the queue once the entry is saved")
        assertEquals(listOf("paid"), events.filterIsInstance<RequestEvent.Removed>().map { it.request.id })
        assertEquals(listOf("paid"), rejectedOnDisk())
    }

    @Test
    fun aRequestHandedOverDuringASweepIsNotListedAsRejected() = runTest {
        val p = parts()
        p.controller.enqueue(Request("paid", track("t-paid", "Bad", "bad"), Requester("V", "v", "u1"), RequestSource.BITS, Payment.Bits(100), 1L))
        runCurrent()
        breakWrites("rejected.json")
        assertTrue(p.intake.blockArtist("bad", "Bad", null)) // listed; it leaves the queue once that is on disk
        runCurrent()

        // Meanwhile the song on Spotify nears its end: the request is handed over to Spotify.
        p.player.plays(track("now"), progressMs = 190_000)
        p.controller.start()
        advanceTimeBy(1_000); runCurrent()
        assertEquals("paid", p.controller.handedOver.value?.id)

        healWrites("rejected.json")
        advanceTimeBy(30_000); runCurrent()
        assertTrue(p.rejected.entries.value.none { it.id == "paid" }, "it plays, so it is not listed as rejected")
        p.controller.stop()
    }

    private fun rejectedOnDisk(): List<String> =
        JsonFileStore(dir.resolve("rejected.json"), ListSerializer(RejectedEntry.serializer())) { emptyList() }.read().map { it.id }

    @Test
    fun paidRequestIsStillPendingWhenPendingJsonCannotBeWritten() = runTest {
        catalog.failure = SpotifyResult.Failed("boom")
        breakWrites("pending.json")
        val p = parts()

        val out = p.intake.submit(incoming("p1", payment = Payment.Bits(500), source = RequestSource.BITS))

        assertEquals(IntakeOutcome.Pending, out)
        assertTrue(p.rejected.entries.value.isEmpty())
        catalog.failure = null
        catalog.tracks[idA] = track(idA)
        advanceTimeBy(5_001); runCurrent() // retried in memory
        assertEquals(listOf("p1"), p.controller.queue.value.items.map { it.id })
    }

    @Test
    fun aPaidRejectionIsListedAtOnceAndSavedOnceTheFileWorks() = runTest {
        breakWrites("rejected.json")
        val p = parts()

        val out = p.intake.submit(incoming("p1", input = "https://open.spotify.com/album/$idA", payment = Payment.Bits(500), source = RequestSource.BITS))

        assertEquals(IntakeOutcome.Rejected(RejectReason.NotATrack("album"), null, listed = true), out)
        assertEquals(listOf("p1"), p.rejected.entries.value.map { it.id })
        runCurrent()
        assertTrue(p.rejected.saveProblem.value != null, "the failing save shows")
        healWrites("rejected.json")
        advanceTimeBy(30_000); runCurrent()
        assertEquals(listOf("p1"), rejectedOnDisk())
    }

    @Test
    fun aRejectionSavedLaterIsPartOfTheFlush() = runTest {
        dir.resolve("rejected.json").toFile().writeText("[]")
        val held = java.nio.file.Files.newByteChannel(
            dir.resolve("rejected.json"),
            java.nio.file.StandardOpenOption.READ,
            com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ,
        )
        val p = parts() // rejected.json cannot be read at start: a paid rejection is saved later
        advanceTimeBy(1_000)
        p.intake.submit(incoming("p1", input = "https://open.spotify.com/album/$idA", payment = Payment.Bits(500), source = RequestSource.BITS))
        held.close()
        advanceTimeBy(4_500); runCurrent() // the file is read again at 5 s; the rejection's own retry is at 6 s

        val flushed = kotlinx.coroutines.withTimeoutOrNull(100) { p.intake.awaitRejectionsSavedLater() }
        assertTrue(flushed != null, "Quit saves it at once, without waiting for the retry")
        assertEquals(listOf("p1"), p.rejected.entries.value.map { it.id })
        runCurrent()
        assertEquals(listOf("p1"), rejectedOnDisk())
    }

    @Test
    fun aFreeRejectionIsListedEvenWhileItsFileCannotBeWritten() = runTest {
        breakWrites("rejected.json")
        val p = parts()

        val out = p.intake.submit(incoming("r1", input = "https://open.spotify.com/album/$idA"))

        assertEquals(IntakeOutcome.Rejected(RejectReason.NotATrack("album"), null, listed = true), out)
        assertEquals(listOf("r1"), p.rejected.entries.value.map { it.id })
        healWrites("rejected.json")
        advanceTimeBy(30_000); runCurrent()
        assertEquals(listOf("r1"), rejectedOnDisk())
    }

    /** Collects every [IntakeRecord] the intake reports, from now on. */
    private fun TestScope.recordsOf(p: Parts): List<IntakeRecord> {
        val seen = mutableListOf<IntakeRecord>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { p.intake.records.collect { seen += it } }
        return seen
    }

    @Test
    fun everySubmitIsRecorded() = runTest {
        catalog.tracks[idA] = track(idA)
        settings.tryUpdate { it.copy(rules = Rules(maxQueueLength = 1)) }
        val p = parts()
        val records = recordsOf(p)

        val accepted = p.intake.submit(incoming("r1"))
        val rejected = p.intake.submit(incoming("r2", viewer = "u2"))
        val ignored = p.intake.submit(incoming("r3", input = "just a cheer", linkOnly = true, payment = Payment.Bits(100), source = RequestSource.BITS))
        catalog.failure = SpotifyResult.Failed("boom")
        val pending = p.intake.submit(incoming("r4", linkOnly = true, payment = Payment.Bits(100), source = RequestSource.BITS))
        runCurrent()

        assertEquals(listOf("r1", "r2", "r3", "r4"), records.map { it.incoming.id })
        assertEquals(listOf(accepted, rejected, ignored, pending), records.map { it.outcome })
        assertIs<IntakeOutcome.Accepted>(accepted)
        assertIs<IntakeOutcome.Rejected>(rejected)
        assertEquals(IntakeOutcome.Ignored, ignored)
        assertEquals(IntakeOutcome.Pending, pending)
    }

    @Test
    fun aSettledPendingRequestIsRecordedAgain() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.failure = SpotifyResult.Failed("boom")
        val p = parts()
        val records = recordsOf(p)
        p.intake.submit(incoming("p1", linkOnly = true, payment = Payment.Bits(100), source = RequestSource.BITS))

        catalog.failure = null
        advanceTimeBy(5_001)
        runCurrent()

        assertEquals(listOf("p1", "p1"), records.map { it.incoming.id })
        assertEquals(IntakeOutcome.Pending, records[0].outcome)
        assertIs<IntakeOutcome.Accepted>(records[1].outcome)
    }

    @Test
    fun aRejectionBeforeTheRulesIsRecorded() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        val records = recordsOf(p)
        val out = p.intake.rejectBeforeRules(
            incoming("b1", linkOnly = true, payment = Payment.Bits(10), source = RequestSource.BITS),
            RejectReason.BelowMinimum(100),
        )
        runCurrent()

        assertEquals(listOf(out), records.map { it.outcome })
    }

    @Test
    fun addAnywayIsRecorded() = runTest {
        catalog.tracks[idA] = track(idA)
        settings.tryUpdate { it.copy(rules = Rules(maxQueueLength = 0)) }
        val p = parts()
        val records = recordsOf(p)
        p.intake.submit(incoming("r1"))

        p.intake.addAnyway("r1")
        runCurrent()

        assertEquals(listOf("r1", "r1"), records.map { it.incoming.id })
        val added = assertIs<IntakeOutcome.Accepted>(records[1].outcome)
        assertEquals("r1", added.request.id)
        assertEquals(1, added.position)
    }

    @Test
    fun isKnownCoversQueueRejectedAndPending() = runTest {
        catalog.tracks[idA] = track(idA)
        settings.tryUpdate { it.copy(rules = Rules(maxQueueLength = 1)) }
        val p = parts()
        p.intake.submit(incoming("queued"))
        p.intake.submit(incoming("rejected", viewer = "u2"))
        catalog.failure = SpotifyResult.Failed("boom")
        p.intake.submit(incoming("pending", linkOnly = true, payment = Payment.Bits(100), source = RequestSource.BITS))
        runCurrent()

        assertTrue(p.intake.isKnown("queued"))
        assertTrue(p.intake.isKnown("rejected"))
        assertTrue(p.intake.isKnown("pending"))
        assertEquals(false, p.intake.isKnown("never-seen"))
    }

    @Test
    fun theStreamersOwnAddIsRecorded() = runTest {
        val p = parts()
        val records = recordsOf(p)
        val own = Request("own1", track(idA), Requester(""), RequestSource.MANUAL, null, createdAtEpochMs = 5L)

        p.intake.addOwn(own)
        runCurrent()

        assertEquals(listOf("own1"), p.controller.queue.value.items.map { it.id })
        val record = records.single()
        assertEquals("own1", record.incoming.id)
        assertEquals(RequestSource.MANUAL, record.incoming.source)
        assertEquals(IntakeOutcome.Accepted(own, position = 1, waitMs = 0), record.outcome)
    }

    /** [name] cannot be read (a folder sits in its place) until [putBack]. */
    private fun makeUnreadable(name: String) { dir.resolve(name).toFile().mkdirs() }
    private fun putBack(name: String, text: String = "[]") {
        dir.resolve(name).toFile().delete()
        dir.resolve(name).toFile().writeText(text)
    }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private val pendingFile get() =
        JsonFileStore(dir.resolve("pending.json"), ListSerializer(IncomingRequest.serializer())) { emptyList() }

    private fun pendingOnDisk(): List<String> = pendingFile.read().map { it.id }

    private fun queueOnDisk(): PersistedPlayback =
        JsonFileStore(dir.resolve("queue.json"), PersistedPlayback.serializer()) { PersistedPlayback() }.read()

    /** Collects [RequestIntake.pendingResolved] from now on. */
    private fun TestScope.settledOf(p: Parts): List<Pair<IncomingRequest, IntakeOutcome>> {
        val seen = mutableListOf<Pair<IncomingRequest, IntakeOutcome>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { p.intake.pendingResolved.collect { seen += it } }
        return seen
    }

    // A paid request is on disk in at least one place at every moment.

    @Test
    fun aPaidRequestIsInPendingJsonWhileItsLinkIsLookedUp() = runTest {
        catalog.tracks[idA] = track(idA)
        val slow = CompletableDeferred<Unit>()
        catalog.trackGates[idA] = slow
        val p = parts()
        backgroundScope.launch { p.intake.submit(cheer("p1")) }
        runCurrent()
        assertEquals(listOf("p1"), pendingOnDisk(), "before Spotify answers")

        slow.complete(Unit)
        runCurrent()
        assertEquals(listOf("p1"), queueOnDisk().queue.items.map { it.id })
        assertEquals(emptyList(), pendingOnDisk(), "gone once the queue is saved")
        pass(60_000)
        assertEquals(1, catalog.calls.size, "nothing tries it again")
    }

    @Test
    fun aPaidRequestIsInPendingJsonWhileItWaitsForItsTurn() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        val track = cheer("p1")
        val album = cheer("p2", "https://open.spotify.com/album/$idB") // answered without a lookup
        listOf(track, album).forEach(p.intake::keepUntilSubmitted)
        p.intake.start() // the file could only be read now, say
        pass(60_000)
        assertEquals(listOf("p1", "p2"), pendingOnDisk())
        assertTrue(catalog.calls.isEmpty(), "its source still hands it over")

        assertIs<IntakeOutcome.Accepted>(p.intake.submit(track))
        assertIs<IntakeOutcome.Rejected>(p.intake.submit(album))
        runCurrent()
        assertEquals(emptyList(), pendingOnDisk())
        assertEquals(listOf("p1"), queueOnDisk().queue.items.map { it.id })
        assertEquals(listOf("p2"), rejectedOnDisk())
        pass(60_000)
        assertEquals(1, catalog.calls.size, "nothing tries them again")
    }

    @Test
    fun aKeptRequestThatWasInTheQueueAllAlongIsLetGo() = runTest {
        catalog.tracks[idA] = track(idA)
        val before = parts()
        before.intake.submit(cheer("p1"))
        runCurrent()
        val saved = dir.resolve("queue.json").toFile().readText()
        dir.resolve("queue.json").toFile().delete()
        makeUnreadable("queue.json")

        val p = parts()
        assertFalse(p.intake.isKnownNow("p1"), "nobody can tell yet")
        p.intake.keepUntilSubmitted(cheer("p1")) // sent again
        runCurrent()
        assertEquals(listOf("p1"), pendingOnDisk())
        val known = backgroundScope.async { p.intake.letGoIfKnown("p1") }
        runCurrent()
        assertTrue(known.isActive, "it waits for the queue")

        putBack("queue.json", saved)
        pass(60_000)
        assertTrue(known.getCompleted())
        assertEquals(emptyList(), pendingOnDisk())
        assertTrue(p.intake.isKnownNow("p1"))
        assertEquals(listOf("p1"), queueOnDisk().queue.items.map { it.id })
    }

    @Test
    fun aKeptRequestThatWasPutBackAndThenBlockedIsLetGo() = runTest {
        val before = parts()
        before.controller.enqueue(paidRequest("p1"))
        runCurrent()
        before.intake.putBack(before.remove("p1"))
        before.intake.blockArtist("bad", "Bad", null)
        assertEquals(listOf("new-1"), rejectedOnDisk())

        val p = parts()
        p.intake.keepUntilSubmitted(cheer("p1")) // sent again
        assertTrue(p.intake.letGoIfKnown("p1"))
        runCurrent()
        assertEquals(emptyList(), pendingOnDisk())
    }

    @Test
    fun aKeptRequestThatIsNewStaysKept() = runTest {
        val p = parts()
        p.intake.keepUntilSubmitted(cheer("p1"))
        assertFalse(p.intake.letGoIfKnown("p1"))
        runCurrent()
        assertEquals(listOf("p1"), pendingOnDisk())
    }

    @Test
    fun aRefusedRequestDismissedBeforeItsTurnStaysGone() = runTest {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        val records = recordsOf(p)
        val listed = p.intake.listUntilFinished(cheer("b1"), RejectReason.BelowMinimum(1_000))
        runCurrent()
        assertEquals(listOf("b1"), rejectedOnDisk())
        assertTrue(records.isEmpty(), "the Log hears of it once")

        p.intake.dismiss("b1")
        p.intake.finishRefused(cheer("b1"), listed)
        runCurrent()
        assertEquals(emptyList(), rejectedOnDisk())
        assertEquals("b1", records.single().incoming.id)
    }

    /** What the cursor of a source that can fetch again goes by. */
    @Test
    fun notAllIsSavedWhileAPaidRequestIsOnlyInMemory() = runTest {
        catalog.failure = SpotifyResult.Failed("boom")
        makeUnreadable("pending.json")
        val p = parts()
        assertTrue(p.intake.awaitAllSaved(RequestSource.BITS))
        assertEquals(IntakeOutcome.Pending, p.intake.submit(cheer("p1")))
        p.intake.awaitSaved() // waits for no file that cannot be read
        assertFalse(p.intake.awaitAllSaved(RequestSource.BITS))
        assertTrue(p.intake.awaitAllSaved(RequestSource.DONOLINK), "another source's request is not its own to wait for")

        putBack("pending.json")
        breakWrites("pending.json")
        pass(5_001) // it can be read, but not be written yet
        val saved = backgroundScope.async { p.intake.awaitAllSaved(RequestSource.BITS) }
        runCurrent()
        assertTrue(saved.isActive, "still only in memory")
        healWrites("pending.json")
        pass(60_000)
        assertTrue(saved.getCompleted())
        assertEquals(listOf("p1"), pendingOnDisk())
    }

    @Test
    fun notAllIsSavedWhileAPaidRejectionIsOnlyInMemory() = runTest {
        makeUnreadable("rejected.json")
        val p = parts()
        p.intake.rejectBeforeRules(cheer("b1"), RejectReason.BelowMinimum(1_000))
        assertFalse(p.intake.awaitAllSaved(RequestSource.BITS))
        assertTrue(p.intake.awaitAllSaved(RequestSource.DONOLINK), "another source's request is not its own to wait for")
        assertTrue(p.intake.isKnown("b1"), "fetched again, it is not refused twice")

        putBack("rejected.json")
        pass(60_000)
        assertTrue(p.intake.awaitAllSaved(RequestSource.BITS))
        assertEquals(listOf("b1"), rejectedOnDisk())
    }

    @Test
    fun aPaidRequestCutOffDuringItsLookupIsPickedUpAtTheNextStart() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.trackGates[idA] = CompletableDeferred()
        val first = parts()
        val lookup = backgroundScope.launch { first.intake.submit(cheer("p1")) }
        runCurrent()
        first.job.cancel() // Quit
        lookup.cancel()
        runCurrent()

        catalog.trackGates.clear()
        val second = parts()
        val settled = settledOf(second)
        second.intake.start()
        pass(5_001)
        assertEquals(listOf("p1"), second.controller.queue.value.items.map { it.id })
        assertEquals(listOf("p1"), settled.map { it.first.id }, "and the viewer gets the answer")
        assertEquals(emptyList(), pendingOnDisk())
    }

    @Test
    fun aPaidRequestCutOffDuringItsLookupIsTriedAgainWhileTheAppRunsOn() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.trackGates[idA] = CompletableDeferred()
        val p = parts()
        val settled = settledOf(p)
        val lookup = backgroundScope.launch { p.intake.submit(cheer("p1")) }
        runCurrent()
        lookup.cancel() // the Twitch login ends
        runCurrent()

        catalog.trackGates.clear()
        pass(5_001)
        assertEquals(listOf("p1"), p.controller.queue.value.items.map { it.id })
        assertEquals(listOf("p1"), settled.map { it.first.id })
    }

    @Test
    fun aRequestItsSourceDidNotGetToIsKeptAtOnceAndQueuedOnce() = runTest {
        catalog.tracks[idA] = track(idA)
        val first = parts()
        first.intake.keepForLater(cheer("p1"))
        assertEquals(listOf("p1"), first.pending.pending.value.map { it.id }, "at once: the app may be closing")
        first.pending.awaitSaved() // the exit's flush
        assertEquals(listOf("p1"), pendingOnDisk())
        first.job.cancel()

        val second = parts()
        val settled = settledOf(second)
        second.intake.start()
        second.intake.keepForLater(cheer("p1"))
        pass(60_000)
        assertEquals(listOf("p1"), second.controller.queue.value.items.map { it.id })
        assertEquals(listOf("p1"), settled.map { it.first.id })
        assertEquals(1, catalog.calls.size)
        assertEquals(emptyList(), pendingOnDisk())
    }

    @Test
    fun aLookupThatBreaksIsTriedAgain() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.trackGates[idA] = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("odd answer")) }
        val p = parts()
        val out = runCatching { p.intake.submit(cheer("p1")) }
        assertTrue(out.isFailure)
        pass(5_001) // breaks again, which must not end the retries (nor the app)

        catalog.trackGates.clear()
        pass(15_001)
        assertEquals(listOf("p1"), p.controller.queue.value.items.map { it.id })
    }

    @Test
    fun aRefusedPaidRequestIsInRejectedJsonWhileItsLinkIsLookedUp() = runTest {
        catalog.tracks[idA] = track(idA)
        val slow = CompletableDeferred<Unit>()
        catalog.trackGates[idA] = slow
        val p = parts()
        val records = recordsOf(p)
        val lookup = backgroundScope.launch { p.intake.rejectBeforeRules(cheer("b1"), RejectReason.BelowMinimum(1_000)) }
        runCurrent()
        assertEquals(listOf("b1"), rejectedOnDisk())
        assertTrue(pendingOnDisk().isEmpty(), "the rules would let it in at the next start")

        slow.complete(Unit)
        runCurrent()
        assertTrue(lookup.isCompleted)
        assertEquals("Song $idA", p.rejected.entries.value.single().request?.track?.name, "its track follows, for Add anyway")
        assertEquals(track(idA), assertIs<IntakeOutcome.Rejected>(records.single().outcome).track)
    }

    @Test
    fun aRefusedPaidRequestGetsItsTrackAlsoWhileRejectedJsonIsUnreadable() = runTest {
        catalog.tracks[idA] = track(idA)
        makeUnreadable("rejected.json")
        val p = parts()
        p.intake.rejectBeforeRules(cheer("b1"), RejectReason.BelowMinimum(1_000))
        putBack("rejected.json")
        pass(60_000)
        assertEquals("Song $idA", p.rejected.entries.value.single().request?.track?.name)
    }

    @Test
    fun pendingRequestsReadLateAreResumed() = runTest {
        catalog.tracks[idA] = track(idA)
        pendingFile.write(listOf(cheer("p1")))
        val saved = dir.resolve("pending.json").toFile().readText()
        dir.resolve("pending.json").toFile().delete()
        makeUnreadable("pending.json")
        val p = parts()
        p.intake.start()
        runCurrent()

        putBack("pending.json", saved)
        pass(5_001) // read again
        pass(5_001) // tried
        assertEquals(listOf("p1"), p.controller.queue.value.items.map { it.id })
        assertEquals(emptyList(), pendingOnDisk())
    }

    @Test
    fun aPaidRequestThatComesWhilePendingJsonIsUnreadableIsInItAsSoonAsItCanBeRead() = runTest {
        catalog.failure = SpotifyResult.Failed("boom")
        pendingFile.write(listOf(cheer("p0")))
        val saved = dir.resolve("pending.json").toFile().readText()
        dir.resolve("pending.json").toFile().delete()
        makeUnreadable("pending.json")
        val p = parts()
        p.intake.start()
        pass(1_000)
        assertEquals(IntakeOutcome.Pending, p.intake.submit(cheer("p1")))

        putBack("pending.json", saved)
        pass(4_001)
        assertEquals(listOf("p0", "p1"), pendingOnDisk())
    }

    @Test
    fun quitWaitsUntilPendingJsonHasWhatItMissed() = runTest {
        catalog.failure = SpotifyResult.Failed("boom")
        makeUnreadable("pending.json")
        val p = parts()
        p.intake.submit(cheer("p1"))
        val quit = backgroundScope.launch { p.intake.awaitPendingSavedLater() }
        pass(1_000)
        assertTrue(quit.isActive)

        putBack("pending.json")
        pass(4_001)
        assertTrue(quit.isCompleted)
        assertEquals(listOf("p1"), pendingOnDisk())
    }

    @Test
    fun aSettledRequestIsNotQueuedAgainWhilePendingJsonIsUnreadable() = runTest {
        catalog.tracks[idA] = track(idA)
        makeUnreadable("pending.json")
        catalog.failure = SpotifyResult.Failed("boom")
        val p = parts()
        val settled = settledOf(p)
        p.intake.start()
        p.intake.submit(cheer("p1"))
        catalog.failure = null
        pass(5_001)
        assertEquals(listOf("p1"), p.controller.queue.value.items.map { it.id })
        assertEquals(listOf("p1"), settled.map { it.first.id }, "answered at once")

        p.controller.remove("p1") // the streamer takes it out
        pass(60_000)
        assertTrue(p.controller.queue.value.items.isEmpty(), "it stays out")
        putBack("pending.json")
        pass(60_000)
        assertTrue(p.controller.queue.value.items.isEmpty())
        assertEquals(1, settled.size)
        assertEquals(emptyList(), pendingOnDisk())
    }

    @Test
    fun aPaidRequestStaysInPendingJsonUntilTheQueueIsSaved() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.tracks[idB] = track(idB)
        catalog.failure = SpotifyResult.Failed("boom")
        val p = parts()
        val settled = settledOf(p)
        p.intake.submit(cheer("waited"))
        breakWrites("queue.json")
        catalog.failure = null
        pass(5_001)
        backgroundScope.launch { p.intake.submit(cheer("direct", link(idB))) }
        runCurrent()

        assertEquals(listOf("waited", "direct"), p.controller.queue.value.items.map { it.id })
        assertEquals(listOf("waited"), settled.map { it.first.id }, "the answer does not wait for the disk")
        assertEquals(listOf("waited", "direct"), pendingOnDisk(), "the only file that has them")

        healWrites("queue.json")
        pass(5_000)
        assertEquals(listOf("waited", "direct"), queueOnDisk().queue.items.map { it.id })
        assertEquals(emptyList(), pendingOnDisk())
    }

    @Test
    fun aSettledRequestDoesNotWaitForPendingJson() = runTest {
        catalog.tracks[idA] = track(idA)
        breakWrites("pending.json")
        val p = parts()
        assertIs<IntakeOutcome.Accepted>(p.intake.submit(cheer("queued")))
        assertIs<IntakeOutcome.Rejected>(p.intake.submit(cheer("listed", link(idB))))
        val saved = backgroundScope.launch { p.intake.awaitSaved() }
        runCurrent()
        assertTrue(saved.isCompleted, "queue.json and rejected.json have them")
        assertEquals(listOf("queued"), queueOnDisk().queue.items.map { it.id })
        assertEquals(listOf("listed"), rejectedOnDisk())
    }

    @Test
    fun aRequestThatWaitsForSpotifyIsWaitedForUntilAFileHasIt() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.failure = SpotifyResult.Failed("boom")
        breakWrites("pending.json")
        val p = parts()
        assertEquals(IntakeOutcome.Pending, p.intake.submit(cheer("p1")))
        val saved = backgroundScope.launch { p.intake.awaitSaved() }
        pass(60_000)
        assertTrue(saved.isActive, "no file has it")

        catalog.failure = null
        breakWrites("queue.json")
        pass(20_000)
        assertEquals(listOf("p1"), p.controller.queue.value.items.map { it.id })
        assertTrue(saved.isActive, "still in memory only")

        healWrites("queue.json")
        pass(5_000)
        assertEquals(listOf("p1"), queueOnDisk().queue.items.map { it.id })
        assertTrue(saved.isCompleted)
    }

    @Test
    fun whatWasSettledBeforeACrashIsNotSettledAgain() = runTest {
        // The app ended after the result was saved, before the request left pending.json.
        listOf("queued", "handed", "playing", "played", "listed", "waits").forEach { catalog.tracks[it.padEnd(22, '0')] = track(it.padEnd(22, '0')) }
        fun cheerFor(id: String) = cheer(id, link(id.padEnd(22, '0')))
        fun request(id: String) = Request(id, track(id.padEnd(22, '0')), Requester("V"), RequestSource.BITS, Payment.Bits(500), 1L)
        JsonFileStore(dir.resolve("queue.json"), PersistedPlayback.serializer()) { PersistedPlayback() }.write(
            PersistedPlayback(
                queue = RequestQueue(listOf(request("queued"))), handedOver = request("handed"), playing = request("playing"),
                history = listOf(PlayedEntry(request("played"), 1L)),
            ),
        )
        JsonFileStore(dir.resolve("rejected.json"), ListSerializer(RejectedEntry.serializer())) { emptyList() }.write(
            listOf(
                RejectedEntry(
                    "listed", request("listed"), "", Requester("V"), RequestSource.BITS, Payment.Bits(500), RejectReason.TrackBlocked, 1L,
                    refunded = false,
                ),
            ),
        )
        pendingFile.write(listOf("queued", "handed", "playing", "played", "listed", "waits").map(::cheerFor))
        val p = parts()
        val settled = settledOf(p)
        p.intake.start()
        pass(5_001)

        assertEquals(listOf("queued", "waits"), p.controller.queue.value.items.map { it.id })
        assertEquals(listOf("waits"), settled.map { it.first.id })
        assertEquals(listOf("listed"), p.rejected.entries.value.map { it.id })
        assertEquals(emptyList(), pendingOnDisk())
    }

    // "Add anyway" and blocks: a request changes files without ever being in neither.

    private fun paidRequest(id: String, artistId: String = "bad", source: RequestSource = RequestSource.BITS) =
        Request(id, track("t-$id", "Bad", artistId), Requester("V", "v", "u1"), source, if (source == RequestSource.MANUAL) null else Payment.Bits(100), 1L)

    /** A paid request in Rejected for its blocked artist, on disk. */
    private suspend fun TestScope.partsWithARejectedCheer(): Parts {
        catalog.tracks[idA] = track(idA)
        val p = parts()
        p.blacklist.addTrack(track(idA), null, 0)
        assertEquals(RejectReason.TrackBlocked, assertIs<IntakeOutcome.Rejected>(p.intake.submit(cheer("p1"))).reason)
        runCurrent()
        assertEquals(listOf("p1"), rejectedOnDisk())
        return p
    }

    @Test
    fun addAnywayKeepsTheEntryUntilTheQueueIsSaved() = runTest {
        val p = partsWithARejectedCheer()
        val records = recordsOf(p)
        breakWrites("queue.json")

        p.intake.addAnyway("p1")
        runCurrent()
        assertEquals(listOf("p1"), p.controller.queue.value.items.map { it.id })
        assertEquals(listOf("p1"), rejectedOnDisk(), "queue.json does not have it yet")
        p.intake.addAnyway("p1") // clicked again
        runCurrent()
        assertEquals(listOf("p1"), p.controller.queue.value.items.map { it.id })
        assertEquals(1, records.size, "one add, one row in the Log")

        healWrites("queue.json")
        pass(5_000)
        assertEquals(listOf("p1"), queueOnDisk().queue.items.map { it.id })
        assertEquals(emptyList(), rejectedOnDisk())
    }

    @Test
    fun addAnywayIsNotUndoneByABlockThatWaitedForTheDisk() = runTest {
        val p = parts()
        p.controller.enqueue(paidRequest("paid"))
        runCurrent()
        breakWrites("rejected.json")
        p.intake.blockArtist("bad", "Bad", null) // listed; it leaves the queue once that is on disk
        assertEquals(listOf("paid"), p.controller.queue.value.items.map { it.id })

        p.intake.addAnyway("paid")
        runCurrent()
        healWrites("rejected.json")
        pass(30_000)
        assertEquals(listOf("paid"), p.controller.queue.value.items.map { it.id }, "the streamer let it in")
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    @Test
    fun aRequestAddedAnywayWhileQueuedStaysAtTheNextBlock() = runTest {
        val (p, answers) = partsWhileHandingOver(paidRequest("paid"), SpotifyResult.Failed("no"))
        repeat(5) { p.player.addToQueueResults += SpotifyResult.Failed("no") }
        p.controller.enqueue(paidRequest("other", artistId = "worse"))
        p.intake.blockArtist("bad", "Bad", null)
        p.intake.addAnyway("paid")
        answers.complete(Unit)
        pass(250)
        assertEquals(listOf("paid", "other"), p.controller.queue.value.items.map { it.id }, "keeps its place")

        p.intake.blockArtist("worse", "Worse", null)
        assertEquals(listOf("paid"), p.controller.queue.value.items.map { it.id }, "the streamer let it in")
        assertEquals(listOf("other"), p.rejected.entries.value.map { it.id })
        p.controller.stop()
    }

    @Test
    fun blockingARequestJustAddedAnywayKeepsItsEntry() = runTest {
        val p = partsWithARejectedCheer()
        breakWrites("queue.json")
        p.intake.addAnyway("p1")
        runCurrent()

        p.intake.removeBlocked("p1", RejectReason.TrackBlocked) // blocked after all, from its queue row
        healWrites("queue.json")
        pass(30_000)
        assertTrue(p.controller.queue.value.items.isEmpty())
        assertEquals(listOf("p1"), rejectedOnDisk(), "in Rejected, not in neither")
    }

    private fun Parts.queued(): List<Request> = controller.queue.value.items

    /** What [Parts.controller] took out of the queue for the streamer's X. */
    private fun Parts.remove(id: String): RemovedRequest {
        val removed = mutableListOf<RemovedRequest>()
        controller.remove(id) { removed += it }
        return removed.single()
    }

    private val redeemed get() = paidRequest("red1").copy(
        track = track(idA), source = RequestSource.CHANNEL_POINTS, payment = null, sourceRef = "cp:reward:red1",
    )

    @Test
    fun aRemovedRequestComesBackWithoutItsRedemption() = runTest {
        val p = parts()
        val records = recordsOf(p)
        val other = paidRequest("p2").copy(payment = null)
        listOf(redeemed, other).forEach(p.controller::enqueue)
        runCurrent()
        val removed = p.remove("red1")
        p.intake.putBack(removed)
        p.intake.putBack(removed) // a double click
        runCurrent()

        val back = redeemed.copy(id = "new-1", originId = "red1", sourceRef = null)
        assertEquals(listOf(back, other), p.queued(), "its viewer, source and place; the points went back already")
        val record = records.single()
        assertEquals("red1", record.incoming.id, "one row in the Log, and one payment")
        assertEquals(IntakeOutcome.Accepted(back, 1, waitMs = 0), record.outcome)

        // Removed and put back once more: still that one request.
        p.intake.putBack(p.remove("new-1"))
        runCurrent()
        assertEquals(listOf("red1", null), p.queued().map { it.originId })
        assertEquals("red1", records.last().incoming.id)
    }

    @Test
    fun aRequestPutBackStaysTheSamePayment() = runTest {
        val p = parts()
        p.controller.enqueue(paidRequest("p1"))
        runCurrent()
        p.intake.putBack(p.remove("p1"))
        runCurrent()
        assertTrue(p.intake.isKnown("p1"), "its service reports it again: no second one")
        assertIs<IntakeOutcome.Accepted>(p.intake.submit(cheer("p1").also { catalog.tracks[idA] = track(idA) }))
        assertEquals(listOf("new-1"), p.queued().map { it.id })
    }

    @Test
    fun aRequestPutBackWhileTheQueueCannotBeSavedReachesTheLogOnceItCan() = runTest {
        val p = parts()
        p.controller.enqueue(paidRequest("p1"))
        runCurrent()
        val records = recordsOf(p)
        breakWrites("queue.json")
        p.intake.putBack(p.remove("p1"))
        runCurrent()
        assertEquals(listOf("new-1"), p.queued().map { it.id })
        assertEquals(emptyList(), records)
        assertEquals(listOf("p1"), queueOnDisk().queue.items.map { it.id })

        healWrites("queue.json")
        pass(5_000)
        assertEquals(listOf("p1"), records.map { it.incoming.id })
        assertEquals(listOf("new-1"), queueOnDisk().queue.items.map { it.id })
    }

    @Test
    fun aRequestPutBackIsStillUnderTheRules() = runTest {
        val p = parts()
        p.controller.enqueue(paidRequest("p1"))
        runCurrent()
        p.intake.putBack(p.remove("p1"))
        p.intake.blockArtist("bad", "Bad", null)
        assertTrue(p.queued().isEmpty(), "a block takes it out, as before it was removed")
        assertEquals(listOf("new-1"), p.rejected.entries.value.map { it.id })

        p.intake.addAnyway("new-1")
        runCurrent()
        assertEquals(listOf("p1"), p.queued().map { it.origin })
    }

    @Test
    fun addAnywayAddsNoSecondOneOfARequestThatWaitsUnderAnotherId() = runTest {
        val p = parts()
        p.intake.playAgain(paidRequest("p1"))
        runCurrent()
        p.intake.removeBlocked("new-1", RejectReason.TrackBlocked)
        assertEquals(listOf("new-1"), p.rejected.entries.value.map { it.id })
        p.intake.putBack(RemovedRequest(paidRequest("p1"), place = null))
        runCurrent()
        val records = recordsOf(p)

        p.intake.addAnyway("new-1")
        runCurrent()
        assertEquals(listOf("new-2"), p.queued().map { it.id }, "it was paid for once")
        assertTrue(p.queued().single().rulesWaived)
        assertTrue(p.rejected.entries.value.isEmpty())
        assertEquals(1, assertIs<IntakeOutcome.Accepted>(records.single().outcome).position)
    }

    @Test
    fun aPlayedRequestPlaysAgainFirstWhateverIsBlocked() = runTest {
        val p = parts()
        pass(60_000)
        val records = recordsOf(p)
        p.controller.enqueue(paidRequest("p2", artistId = "good"))
        p.intake.playAgain(redeemed)
        p.intake.playAgain(redeemed) // a double click
        runCurrent()
        val again = redeemed.copy(id = "new-1", originId = "red1", sourceRef = null, rulesWaived = true, createdAtEpochMs = 60_000)
        assertEquals(listOf(again, paidRequest("p2", artistId = "good")), p.queued())
        assertEquals(listOf("red1"), records.map { it.incoming.id })

        p.intake.blockTrack(track(idA), null)
        assertEquals(2, p.queued().size, "the streamer asked for it")
    }

    @Test
    fun aDismissedRejectionComesBackOnce() = runTest {
        val p = partsWithARejectedCheer()
        val entry = p.rejected.entries.value.single()
        val dismissed = assertNotNull(p.intake.dismiss("p1"))
        assertNull(p.intake.dismiss("p1"))
        assertTrue(p.rejected.entries.value.isEmpty())
        p.intake.restore(dismissed)
        p.intake.restore(dismissed)
        runCurrent()
        assertEquals(listOf(entry), p.rejected.entries.value)
        assertEquals(listOf("p1"), rejectedOnDisk())
    }

    @Test
    fun dismissingARequestThatWasJustAddedAnywayHasNothingToUndo() = runTest {
        val p = partsWithARejectedCheer()
        breakWrites("queue.json")
        p.intake.addAnyway("p1")
        runCurrent()
        assertNull(p.intake.dismiss("p1"), "it is in the queue: back in the list too, it could be added twice")
        healWrites("queue.json")
        pass(5_000)
        assertEquals(listOf("p1"), p.queued().map { it.id })
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    @Test
    fun addAnywayAfterARefundNoLongerRefersToTheRedemption() = runTest {
        val p = parts()
        fun entry(refunded: Boolean, request: Request) = RejectedEntry(
            request.id, request, "x", request.requester, request.source, request.payment, RejectReason.Closed, 1L, refunded,
        )
        p.rejected.add(entry(refunded = true, redeemed))
        p.rejected.add(entry(refunded = false, redeemed.copy(id = "red2", sourceRef = "cp:reward:red2")))
        val records = recordsOf(p)
        p.intake.addAnyway("red1")
        p.intake.addAnyway("red2")
        runCurrent()
        assertEquals(listOf(null, "cp:reward:red2"), p.queued().map { it.sourceRef })
        assertEquals(listOf("cp:reward:red1", "cp:reward:red2"), records.map { it.incoming.sourceRef }, "the Log knows which it was")
    }

    /** Own song [n] plays, near its end, and Spotify lists the 19 or 20 after it and then [shows]. */
    private fun TestScope.ownSongPlays(p: Parts, n: Int, shows: Request? = null) {
        val ids = (n + 1..n + 20).map { "own-$it" }.let { if (shows == null) it else it.dropLast(1) + shows.track.id }
        p.player.queueTracks = SpotifyResult.Ok(ids.map(::track))
        p.player.userQueueResult = SpotifyResult.Ok(ids)
        p.player.plays(track("own-$n"), progressMs = 190_000)
        pass(5_000)
    }

    /** Spotify took [first] twice and does not list it, with [behind] waiting; ten songs without it are over at song 11. */
    private fun TestScope.partsWithAStuckRequest(first: Request, vararg behind: Request, upTo: Int = 11): Parts {
        val p = parts()
        p.intake.start()
        ownSongPlays(p, 0)
        listOf(first, *behind).forEach(p.controller::enqueue)
        p.controller.start()
        for (n in 0..upTo) ownSongPlays(p, n)
        assertEquals(List(2) { first.track.uri }, p.player.callsTo("addToQueue").map { it.arg }.take(2))
        return p
    }

    @Test
    fun aRequestThatSpotifyNeverPlaysGoesToRejectedAndTheNextOneGoes() = runTest {
        val p = partsWithAStuckRequest(paidRequest("p1"), paidRequest("p2"), upTo = 10)
        assertEquals("p1", p.controller.handedOver.value?.id)
        assertTrue(p.rejected.entries.value.isEmpty())
        val events = mutableListOf<RequestEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { p.controller.events.collect { events += it } }

        ownSongPlays(p, 11)
        val entry = p.rejected.entries.value.single()
        assertEquals(listOf<Any?>("p1", RejectReason.Unplayable, Payment.Bits(100), paidRequest("p1")), listOf(entry.id, entry.reason, entry.payment, entry.request))
        assertEquals(listOf("p1"), rejectedOnDisk())
        assertEquals("p2", p.controller.handedOver.value?.id)
        assertEquals(listOf(RequestEvent.Removed(paidRequest("p1"), RemoveReason.NotPlayed), RequestEvent.HandedOver(paidRequest("p2"))), events)

        p.intake.addAnyway("p1")
        runCurrent()
        assertEquals(listOf("p1"), p.queued().map { it.id })
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    @Test
    fun theStreamersOwnSongThatNeverPlaysIsListedToo() = runTest {
        val p = partsWithAStuckRequest(paidRequest("own", source = RequestSource.MANUAL), paidRequest("own2", source = RequestSource.MANUAL))
        assertEquals("own2", p.controller.handedOver.value?.id)
        assertEquals(listOf("own" to RejectReason.Unplayable), p.rejected.entries.value.map { it.id to it.reason })
    }

    @Test
    fun aRequestFarBehindTheStreamersOwnSongsPlaysWithItsRequesterWhenNobodyWaits() = runTest {
        val p = partsWithAStuckRequest(paidRequest("p1"), upTo = 20)
        for (n in 21..40) ownSongPlays(p, n, shows = paidRequest("p1")) // 40 songs before it: now Spotify lists it
        p.player.plays(paidRequest("p1").track, progressMs = 1_000)
        pass(5_000)
        assertEquals(paidRequest("p1"), p.controller.nowPlaying.value?.request)
        ownSongPlays(p, 41)
        pass(10_000)
        assertEquals(listOf(paidRequest("p1")), p.controller.history.value.map { it.request })
        assertTrue(p.rejected.entries.value.isEmpty())
        assertEquals(2, p.player.callsTo("addToQueue").size)
    }

    @Test
    fun aRequestThatNeverPlaysMakesWayAsSoonAsAnotherOneCouldGo() = runTest {
        val p = partsWithAStuckRequest(paidRequest("p1"), upTo = 15)
        assertEquals("p1", p.controller.handedOver.value?.id, "it holds up nobody")
        assertTrue(p.rejected.entries.value.isEmpty())

        open.value = false
        p.controller.enqueue(paidRequest("p2"))
        runCurrent()
        assertEquals("p1", p.controller.handedOver.value?.id, "nothing goes to Spotify while requests are closed")
        assertTrue(p.rejected.entries.value.isEmpty())

        open.value = true
        pass(1_000)
        assertEquals(listOf("p1"), rejectedOnDisk())
        assertEquals("p2", p.controller.handedOver.value?.id)
    }

    @Test
    fun aRequestThatHoldsUpNobodyAnyMoreStaysWithSpotifyUntilTheNextOne() = runTest {
        val p = partsWithAStuckRequest(paidRequest("p1"), paidRequest("p2"), upTo = 10)
        breakWrites("rejected.json")
        ownSongPlays(p, 11)
        p.controller.remove("p2")
        healWrites("rejected.json")
        pass(30_000)
        assertEquals("p1", p.controller.handedOver.value?.id)
        assertTrue(p.rejected.entries.value.isEmpty(), "not in both")

        p.controller.enqueue(paidRequest("p3"))
        pass(1_000)
        assertEquals(listOf("p1"), rejectedOnDisk())
        assertEquals("p3", p.controller.handedOver.value?.id)
    }

    @Test
    fun aRequestThatNeverPlaysStaysUntilRejectedIsSaved() = runTest {
        val p = partsWithAStuckRequest(paidRequest("p1"), paidRequest("p2"), upTo = 10)
        breakWrites("rejected.json")
        ownSongPlays(p, 11)
        assertEquals("p1", p.controller.handedOver.value?.id, "else a crash now would lose it")
        assertEquals("p1", queueOnDisk().handedOver?.id)

        healWrites("rejected.json")
        pass(30_000)
        assertEquals("p2", p.controller.handedOver.value?.id)
        assertEquals(listOf("p1"), rejectedOnDisk())
    }

    @Test
    fun aRequestThatShowsUpBeforeRejectedIsSavedStaysWithSpotify() = runTest {
        val p = partsWithAStuckRequest(paidRequest("p1"), paidRequest("p2"), upTo = 10)
        breakWrites("rejected.json")
        ownSongPlays(p, 11)
        ownSongPlays(p, 12, shows = paidRequest("p1"))
        healWrites("rejected.json")
        pass(30_000)
        assertEquals("p1", p.controller.handedOver.value?.id)
        assertTrue(p.rejected.entries.value.isEmpty(), "not in both")
    }

    @Test
    fun addAnywayBeforeRejectedIsSavedKeepsTheRequestWithSpotify() = runTest {
        val p = partsWithAStuckRequest(paidRequest("p1"), paidRequest("p2"), upTo = 10)
        breakWrites("rejected.json")
        ownSongPlays(p, 11)
        p.intake.addAnyway("p1")
        runCurrent()
        healWrites("rejected.json")
        pass(30_000)
        assertEquals("p1", p.controller.handedOver.value?.id, "one of it, and not lost")
        assertEquals(listOf("p2"), p.queued().map { it.id })
        assertTrue(p.rejected.entries.value.isEmpty())
    }

    /** A free request, paid with Channel Points. */
    private fun points(id: String, artistId: String = "bad") =
        paidRequest(id, artistId, RequestSource.CHANNEL_POINTS).copy(payment = null, sourceRef = "cp:reward:$id")

    /** What leaves without playing from now on, and why. */
    private fun TestScope.removedOf(p: Parts): List<Pair<String, RemoveReason>> {
        val seen = mutableListOf<Pair<String, RemoveReason>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            p.controller.events.collect { if (it is RequestEvent.Removed) seen += it.request.id to it.why }
        }
        return seen
    }

    /** The stream ends for good: requests are closed and the free ones are cleared, as the app does. */
    private suspend fun TestScope.streamEnds(p: Parts) {
        open.value = false
        p.controller.clearFreeRequests()
        p.controller.awaitSaved()
        pass(1_000)
    }

    /** The app is closed; [parts] opens it again on what it saved. */
    private fun Parts.close() {
        controller.stop()
        job.cancel()
    }

    /** Spotify took [request], with [behind] waiting, and plays it after the song that is nearly over. */
    private fun TestScope.partsWithOneAtSpotify(request: Request, vararg behind: Request): Parts {
        val p = parts()
        p.intake.start()
        p.player.userQueueResult = SpotifyResult.Ok(listOf(request.track.id))
        p.player.queueTracks = SpotifyResult.Ok(listOf(request.track))
        p.player.plays(track("own-0"), progressMs = 190_000)
        p.controller.enqueue(request)
        p.controller.start()
        pass(3_000)
        assertEquals(request.id, p.controller.handedOver.value?.id)
        behind.forEach(p.controller::enqueue)
        runCurrent()
        return p
    }

    /** Own song [n] plays, [progressMs] in, and Spotify has nothing else: what was handed over is gone. */
    private fun TestScope.spotifyLostIt(p: Parts, n: Int, progressMs: Long) {
        p.player.userQueueResult = SpotifyResult.Ok(emptyList())
        p.player.queueTracks = SpotifyResult.Ok(emptyList())
        p.player.plays(track("own-$n"), progressMs)
        pass(5_000)
    }

    @Test
    fun aFreeRequestThatSpotifyNeverPlaysIsClearedAtTheEndOfTheStream() = runTest {
        val p = partsWithAStuckRequest(points("old"), upTo = 14)
        assertEquals("old", p.controller.stuck.value?.id, "nobody waits for it")
        val removed = removedOf(p)
        streamEnds(p)
        assertEquals(listOf("old" to RemoveReason.StreamEnded), removed)
        assertNull(p.controller.handedOver.value)
    }

    @Test
    fun aFreeRequestThatSpotifyDidNotPlayDoesNotHoldUpTheNextStream() = runTest {
        val first = partsWithAStuckRequest(points("old"), points("behind"), upTo = 5)
        val removed = removedOf(first)
        streamEnds(first)
        first.close()

        val p = parts()
        p.intake.start()
        ownSongPlays(p, 100)
        p.controller.start()
        ownSongPlays(p, 101)
        open.value = true
        p.controller.enqueue(points("new"))
        ownSongPlays(p, 102)
        assertEquals("new", p.controller.handedOver.value?.id)
        p.controller.enqueue(paidRequest("tip"))
        p.player.plays(points("new").track, progressMs = 190_000)
        pass(5_000)
        assertEquals("tip", p.controller.handedOver.value?.id)
        assertEquals(listOf("old" to RemoveReason.StreamEnded, "behind" to RemoveReason.StreamEnded), removed)
    }

    @Test
    fun aFreeRequestWithSpotifyWhenThePcWentOffIsClearedOnceSpotifyTurnsOutNotToHaveIt() = runTest {
        partsWithOneAtSpotify(points("old"), points("behind")).close()

        val second = parts()
        val cleared = removedOf(second)
        second.controller.start()
        streamEnds(second)
        assertEquals(listOf("behind" to RemoveReason.StreamEnded), cleared)
        assertEquals("old", second.controller.handedOver.value?.id, "Spotify can still play it")
        second.close() // before Spotify played anything

        val p = parts()
        val removed = removedOf(p)
        p.controller.start()
        spotifyLostIt(p, 9, progressMs = 10_000)
        assertEquals(listOf("old" to RemoveReason.StreamEnded), removed)
        assertEquals(PersistedPlayback(), queueOnDisk().copy(lastPlayed = null), "nothing is left for the next stream")
    }

    @Test
    fun aClearedRequestThatSpotifyPlaysAfterAllIsNotTakenOut() = runTest {
        val p = partsWithOneAtSpotify(points("old"))
        val events = mutableListOf<RequestEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { p.controller.events.collect { events += it } }
        streamEnds(p)
        p.player.plays(points("old").track, progressMs = 1_000)
        pass(20_000)
        assertEquals(points("old"), p.controller.nowPlaying.value?.request)
        assertEquals(listOf<RequestEvent>(RequestEvent.Started(points("old"))), events)
    }

    @Test
    fun aPaidRequestThatSpotifyLosesAfterTheStreamWaitsForTheNextOne() = runTest {
        val p = partsWithOneAtSpotify(paidRequest("p1"), points("free"))
        val removed = removedOf(p)
        streamEnds(p)
        spotifyLostIt(p, 1, progressMs = 10_000)
        assertEquals(listOf("free" to RemoveReason.StreamEnded), removed)
        assertEquals(listOf("p1"), p.queued().map { it.id })
    }

    @Test
    fun aFreeRequestOnItsWayToSpotifyAtTheEndOfTheStreamIsClearedWhenSpotifyDoesNotPlayIt() = runTest {
        val (refused, answersNo) = partsWhileHandingOver(points("old"), SpotifyResult.Failed("no"))
        val removed = removedOf(refused)
        streamEnds(refused)
        assertEquals(emptyList(), removed, "Spotify may take it")
        answersNo.complete(Unit)
        pass(1_000)
        assertEquals(listOf("old" to RemoveReason.StreamEnded), removed)
        refused.close()

        open.value = true
        val (taken, answersYes) = partsWhileHandingOver(points("old2"), SpotifyResult.Ok(Unit))
        val removedLater = removedOf(taken)
        streamEnds(taken)
        answersYes.complete(Unit)
        pass(1_000)
        assertEquals("old2", taken.controller.handedOver.value?.id)
        spotifyLostIt(taken, 1, progressMs = 10_000)
        assertEquals(listOf("old2" to RemoveReason.StreamEnded), removedLater)
    }

    private fun Parts.sentToSpotify(): List<String?> = player.callsTo("addToQueue").map { it.arg?.removePrefix("spotify:track:t-") }

    @Test
    fun aBlockedRequestThatComesBackFromSpotifyIsNotSentAgain() = runTest {
        val p = partsWithOneAtSpotify(points("troll"), paidRequest("p2", artistId = "good"))
        val removed = removedOf(p)
        p.intake.blockArtist("bad", "Bad", null)
        assertEquals("troll", p.controller.handedOver.value?.id, "it cannot be pulled back")

        spotifyLostIt(p, 1, progressMs = 190_000)
        assertEquals(listOf("troll", "p2"), p.sentToSpotify(), "the next one goes at once")
        assertEquals(listOf("troll" to RemoveReason.Blacklisted), removed)
        val entry = p.rejected.entries.value.single()
        assertEquals(listOf<Any?>("troll", RejectReason.ArtistBlocked, points("troll"), true), listOf(entry.id, entry.reason, entry.request, entry.refunded))
    }

    @Test
    fun aRequestBlockedBeforeARestartIsNotSentAgainEither() = runTest {
        val first = partsWithOneAtSpotify(paidRequest("p1"))
        first.intake.blockViewer("u1", "v", null)
        runCurrent()
        first.close()

        val p = parts()
        p.controller.start()
        spotifyLostIt(p, 1, progressMs = 190_000)
        assertEquals(emptyList(), p.sentToSpotify())
        p.intake.start()
        pass(1_000)
        assertEquals(listOf("p1" to RejectReason.ViewerBlocked), p.rejected.entries.value.map { it.id to it.reason })
        assertTrue(p.queued().isEmpty())
    }

    @Test
    fun aBlockedRequestThatComesBackWaitsForRejectedToBeSavedWithoutHoldingUpTheNext() = runTest {
        val p = partsWithOneAtSpotify(paidRequest("p1"), paidRequest("p2", artistId = "good"))
        val removed = removedOf(p)
        p.intake.blockTrack(paidRequest("p1").track, null)
        breakWrites("rejected.json")
        spotifyLostIt(p, 1, progressMs = 190_000)
        assertEquals(listOf("p1"), p.queued().map { it.id }, "else a crash now would lose it")
        assertEquals(listOf("p1", "p2"), p.sentToSpotify())
        assertEquals(emptyList(), removed)

        healWrites("rejected.json")
        pass(30_000)
        assertEquals(listOf("p1"), rejectedOnDisk())
        assertEquals(listOf("p1" to RemoveReason.Blacklisted), removed)
    }

    @Test
    fun whatTheStreamerWantsComesBackFromSpotifyAlsoWhenItIsBlocked() = runTest {
        for (wanted in listOf(paidRequest("own", source = RequestSource.MANUAL), paidRequest("anyway").copy(rulesWaived = true))) {
            val p = partsWithOneAtSpotify(wanted)
            p.intake.blockArtist("bad", "Bad", null)
            spotifyLostIt(p, 1, progressMs = 190_000)
            assertEquals(listOf<String?>(wanted.id, wanted.id), p.sentToSpotify())
            assertTrue(p.rejected.entries.value.isEmpty())
            p.close()
            dir.resolve("queue.json").toFile().delete()
        }
    }

    /** [request] is being sent to Spotify, which does not answer until the gate opens. */
    private fun TestScope.partsWhileHandingOver(request: Request, answer: SpotifyResult<Unit>): Pair<Parts, CompletableDeferred<Unit>> {
        val p = parts()
        val answers = CompletableDeferred<Unit>()
        p.player.addToQueueGate = answers
        p.player.addToQueueResults += answer
        p.player.plays(track("now"), progressMs = 190_000)
        p.controller.enqueue(request)
        p.controller.start()
        runCurrent()
        assertEquals(1, p.player.callsTo("addToQueue").size)
        return p to answers
    }

    @Test
    fun aBlockDuringTheHandOverTakesTheRequestOutWhenSpotifyRefuses() = runTest {
        val (p, answers) = partsWhileHandingOver(paidRequest("paid"), SpotifyResult.Failed("no"))
        p.intake.blockArtist("bad", "Bad", null)
        assertEquals(listOf("paid"), p.controller.queue.value.items.map { it.id }, "on its way to Spotify")

        answers.complete(Unit)
        pass(250)
        assertTrue(p.controller.queue.value.items.isEmpty())
        assertEquals(listOf("paid"), p.rejected.entries.value.map { it.id })
        pass(5_000)
        assertEquals(1, p.player.callsTo("addToQueue").size, "never offered again")
        p.controller.stop()
    }

    @Test
    fun aBlockDuringTheHandOverIsNotListedWhenSpotifyTakesIt() = runTest {
        val (p, answers) = partsWhileHandingOver(paidRequest("paid"), SpotifyResult.Ok(Unit))
        p.intake.blockArtist("bad", "Bad", null)
        answers.complete(Unit)
        pass(250)
        assertEquals("paid", p.controller.handedOver.value?.id)
        assertTrue(p.rejected.entries.value.isEmpty(), "it plays, so it is not rejected")
        p.controller.stop()
    }

    @Test
    fun anOwnAddBlockedDuringTheHandOverLeavesWhenSpotifyRefuses() = runTest {
        val (p, answers) = partsWhileHandingOver(paidRequest("own", source = RequestSource.MANUAL), SpotifyResult.Failed("no"))
        p.intake.removeBlocked("own", RejectReason.ArtistBlocked)
        answers.complete(Unit)
        pass(250)
        assertTrue(p.controller.queue.value.items.isEmpty())
        assertTrue(p.rejected.entries.value.isEmpty())
        p.controller.stop()
    }

    @Test
    fun anOwnAddLeavesAtOnceAlsoWhileRejectedJsonCannotBeSaved() = runTest {
        breakWrites("rejected.json")
        val p = parts()
        p.intake.submit(incoming("r1", "https://open.spotify.com/album/$idA")) // rejected.json has something to save
        p.controller.enqueue(paidRequest("own", source = RequestSource.MANUAL))
        p.intake.removeBlocked("own", RejectReason.ArtistBlocked)
        assertTrue(p.controller.queue.value.items.isEmpty())
    }

    @Test
    fun aBlacklistReadLateStillTakesOutWhatItBlocks() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.tracks[idB] = track(idB, artistId = "bad")
        JsonFileStore(dir.resolve("blacklist.json"), Blacklist.serializer()) { Blacklist() }.write(
            Blacklist(
                tracks = listOf(BlockedTrack(track(idA), 0)),
                artists = listOf(BlockedArtist("bad", "Bad", 0)),
                viewers = listOf(BlockedViewer("troll", "troll", 0)),
            ),
        )
        val saved = dir.resolve("blacklist.json").toFile().readText()
        dir.resolve("blacklist.json").toFile().delete()
        makeUnreadable("blacklist.json")
        val p = parts()
        p.intake.start()
        val c = "C".repeat(22)
        catalog.tracks[c] = track(c)
        catalog.tracks["D".repeat(22)] = track("D".repeat(22))
        p.intake.submit(incoming("song", link(idA)))
        p.intake.submit(incoming("artist", link(idB)))
        p.intake.submit(incoming("viewer", link(c), viewer = "troll"))
        p.intake.submit(incoming("fine", link("D".repeat(22))))
        assertEquals(4, p.controller.queue.value.items.size, "nothing is known to be blocked yet")

        putBack("blacklist.json", saved)
        pass(5_001)
        assertEquals(listOf("fine"), p.controller.queue.value.items.map { it.id })
        assertEquals(
            mapOf("song" to RejectReason.TrackBlocked, "artist" to RejectReason.ArtistBlocked),
            p.rejected.entries.value.associate { it.id to it.reason },
        )
    }

    @Test
    fun pendingPaidRequestsAreQueuedInTheOrderTheyCameIn() = runTest {
        catalog.tracks[idA] = track(idA)
        catalog.tracks[idB] = track(idB)
        catalog.failure = SpotifyResult.Failed("boom")
        val p = parts()
        p.intake.submit(cheer("p1", link(idA), at = 0))
        pass(21_000) // tried at 5 s and 20 s; again at 35 s
        p.intake.submit(cheer("p2", link(idB), at = 21_000)) // tried first at 26 s
        catalog.failure = null
        pass(5_001)

        assertEquals(listOf("p1", "p2"), p.controller.queue.value.items.map { it.id }, "one answer from Spotify lets the others try at once")
    }
}
