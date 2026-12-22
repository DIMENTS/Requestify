package nl.diments.requestify.core.twitch.bits

import nl.diments.requestify.core.settings.setForTest
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import nl.diments.requestify.core.intake.IntakeOutcome
import nl.diments.requestify.core.intake.IntakeRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.spotify.SpotifyResult
import nl.diments.requestify.core.twitch.chat.RecordingTwitchApi
import nl.diments.requestify.core.twitch.chat.TwitchChat
import nl.diments.requestify.core.twitch.chat.TwitchTestRig
import nl.diments.requestify.core.twitch.chat.awaitUntil
import nl.diments.requestify.core.twitch.chat.settle
import nl.diments.requestify.core.twitch.eventsub.EventSubEvent

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class BitsSourceTest {
    private lateinit var dir: Path
    private lateinit var savedLocale: Locale

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("requestify-bits")
        savedLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
    }

    @AfterTest
    fun tearDown() {
        Locale.setDefault(savedLocale)
        dir.deleteRecursively()
    }

    private val idA = "A".repeat(22)
    private val idB = "B".repeat(22)
    private fun link(id: String) = "https://open.spotify.com/track/$id"

    private class Harness(val rig: TwitchTestRig, val bits: BitsSource) {
        val sends get() = rig.twitch.sends

        fun cheer(
            id: String,
            message: String,
            bits: Int = 100,
            anonymous: Boolean = false,
            viewer: String = "u1",
        ) {
            rig.events.tryEmit(
                if (anonymous) {
                    EventSubEvent.Cheer(id, true, null, null, null, message, bits)
                } else {
                    EventSubEvent.Cheer(id, false, viewer, "login_$viewer", "Name $viewer", message, bits)
                },
            )
        }
    }

    private fun TestScope.harness(): Harness {
        val rig = TwitchTestRig(this, dir)
        rig.catalog.tracks[idA] = rig.track(idA, "Alpha")
        val bits = BitsSource(
            events = rig.events,
            intake = rig.intake,
            settings = rig.settings,
            replies = rig.replies,
            sender = rig.sender,
            scope = backgroundScope,
            clock = { testScheduler.currentTime },
        )
        rig.sender.start()
        bits.start()
        runCurrent()
        return Harness(rig, bits)
    }

    @Test
    fun cheerWithTrackLinkIsPaidRequest() = runTest {
        val h = harness()
        h.cheer("c1", "Cheer100 ${link(idA)} please", bits = 250)

        awaitUntil("reply") { h.sends.isNotEmpty() }
        val added = h.rig.queued.single()
        assertEquals("Alpha", added.track.name)
        assertEquals("c1", added.id)
        assertEquals(RequestSource.BITS, added.source)
        assertEquals(Payment.Bits(250), added.payment)
        assertEquals("Name u1", added.requester.displayName)
        assertEquals("login_u1", added.requester.login)
        assertEquals("u1", added.requester.twitchUserId)
        val reply = h.sends.single()
        assertNull(reply.replyTo)
        assertTrue(reply.message.startsWith("@Name u1 "), reply.message)
        assertTrue("Alpha" in reply.message && "#1" in reply.message, reply.message)
    }

    @Test
    fun cheerWithoutLinkIgnored() = runTest {
        val h = harness()
        h.cheer("c1", "Cheer100 great stream, play something nice")
        h.cheer("c2", "Cheer1", bits = 1)

        settle()
        assertTrue(h.sends.isEmpty())
        assertTrue(h.rig.queued.isEmpty())
        assertTrue(h.rig.rejectedEntries.isEmpty())
        assertTrue(h.rig.catalog.calls.isEmpty())
    }

    @Test
    fun aCheerWithTheRequestCommandIsAPaidRequestByName() = runTest {
        val h = harness()
        h.rig.catalog.searchResult = SpotifyResult.Ok(listOf(h.rig.track(idA, "Alpha")))
        h.cheer("c1", "love it! Cheer100 !SR alpha centauri", bits = 100)
        h.cheer("c2", "!sr Blink182 Cheer100", bits = 100, viewer = "u2")

        awaitUntil("replies") { h.sends.size == 2 }
        assertEquals(listOf("search:alpha centauri:5", "search:Blink182:5"), h.rig.catalog.calls)
        val added = h.rig.queued.first()
        assertEquals("c1", added.id)
        assertEquals(RequestSource.BITS, added.source)
        assertEquals(Payment.Bits(100), added.payment)
        assertTrue(h.sends.first().message.startsWith("@Name u1 "), h.sends.first().message)
    }

    @Test
    fun aCheerByNameWaitsForSpotifyLikeOneWithALink() = runTest {
        val h = harness()
        h.rig.catalog.failure = SpotifyResult.Failed("boom")
        h.cheer("c1", "!sr alpha Cheer100")
        awaitUntil("waiting for Spotify") { h.rig.catalog.calls.isNotEmpty() }
        settle()
        assertEquals(listOf("alpha"), TwitchTestRig(this, dir).pending.pending.value.map { it.input }, "on disk")

        h.rig.catalog.failure = null
        h.rig.catalog.searchResult = SpotifyResult.Ok(listOf(h.rig.track(idA, "Alpha")))
        advanceTimeBy(5_001)
        awaitUntil("queued after all") { h.rig.queued.isNotEmpty() }
        assertEquals(Payment.Bits(100), h.rig.queued.single().payment)
    }

    @Test
    fun aCheerByNameThatSpotifyDoesNotKnowIsListedAsPaid() = runTest {
        val h = harness()
        h.cheer("c1", "!sr qwertyuiop Cheer100")
        awaitUntil("reply") { h.sends.isNotEmpty() }
        val entry = h.rig.rejectedEntries.single()
        assertEquals(RejectReason.NoMatch, entry.reason)
        assertEquals(Payment.Bits(100), entry.payment)
        assertEquals("qwertyuiop", entry.input)
    }

    @Test
    fun aCheerForAVideoHearsThatItIsNoSpotifyLink() = runTest {
        val h = harness()
        h.cheer("c1", "Cheer100 !sr https://youtu.be/dQw4w9WgXcQ")
        h.cheer("c2", "Cheer100 look at this https://youtu.be/dQw4w9WgXcQ", viewer = "u2")

        awaitUntil("reply") { h.sends.isNotEmpty() }
        settle()
        assertEquals("@Name u1 That’s not a Spotify link. Use a Spotify link or the name of the song.", h.sends.single().message)
        assertEquals("c1", h.rig.rejectedEntries.single().id, "a video without the command is only a message")
        assertTrue(h.rig.catalog.calls.isEmpty())
    }

    /** Twitch sends a cheer to both; whatever it says, exactly one of them makes a request of it, or none does. */
    @Test
    fun chatAndBitsNeverBothTakeOneCheer() = runTest {
        val h = harness()
        h.rig.catalog.searchResult = SpotifyResult.Ok(listOf(h.rig.track(idB, "Bravo")))
        h.rig.settings.setForTest { it.copy(rules = it.rules.copy(noDuplicates = false, maxPerViewer = 100)) }
        TwitchChat(
            events = h.rig.events, intake = h.rig.intake, controller = h.rig.controller, api = h.rig.twitch.api, settings = h.rig.settings,
            replies = h.rig.replies, sender = h.rig.sender, broadcasterId = { RecordingTwitchApi.BROADCASTER_ID }, scope = backgroundScope,
            clock = { testScheduler.currentTime },
        ).start()
        runCurrent()
        val nobody = null
        val cheers = listOf(
            Triple("!sr bravo Cheer100", 100, RequestSource.BITS),
            Triple("Cheer100 !sr bravo", 100, RequestSource.BITS),
            Triple("!sr ${link(idA)} Cheer100", 100, RequestSource.BITS),
            Triple("!sr bravo Cheer10", 10, RequestSource.CHAT), // too few: a !sr like any other
            Triple("Cheer10 !sr bravo", 10, nobody), // refused as Bits
            Triple("!sr ${link(idA)} Cheer10", 10, nobody), // refused as Bits
            Triple("!sr Cheer100", 100, nobody), // chat says how it works
            Triple("nice song Cheer100", 100, nobody),
        )
        cheers.forEachIndexed { i, (text, bits, source) ->
            val before = h.rig.queued.size
            val refused = h.rig.rejectedEntries.size
            val sends = h.sends.size
            val mote = "Cheer$bits"
            h.rig.events.tryEmit(
                EventSubEvent.ChatMessage(
                    "m$i", "u1", "login_u1", "Name u1", text, emptySet(), null,
                    isCheer = true, textWithoutCheermotes = text.replace(mote, ""), cheeredBits = bits,
                ),
            )
            h.cheer("c$i", text, bits)
            if (text != "nice song Cheer100") awaitUntil("an answer to $text") { h.sends.size > sends }
            settle()
            val added = h.rig.queued.filter { it.id == "m$i" || it.id == "c$i" }
            assertEquals(listOfNotNull(source), added.map { it.source }, text)
            assertEquals(before + added.size, h.rig.queued.size, text)
            assertEquals(if (i == 4 || i == 5) refused + 1 else refused, h.rig.rejectedEntries.size, text)
            assertTrue(h.sends.size <= sends + 1, "one answer to $text")
        }
    }

    @Test
    fun withChatOffACheerByNameWithTooFewBitsIsRefused() = runTest {
        val h = harness()
        h.rig.catalog.searchResult = SpotifyResult.Ok(listOf(h.rig.track(idA, "Alpha")))
        h.rig.settings.setForTest { it.copy(twitch = it.twitch.copy(chatEnabled = false)) }
        h.cheer("c1", "!sr alpha Cheer10", bits = 10)

        awaitUntil("reply") { h.sends.isNotEmpty() }
        val entry = h.rig.rejectedEntries.single()
        assertEquals(RejectReason.BelowMinimum(100), entry.reason)
        assertEquals("Alpha", entry.request?.track?.name, "for Add anyway")
    }

    @Test
    fun cheermotesAreTheWordsThatAddUpToTheBits() {
        assertEquals("!sr alpha", withoutCheermotes("!sr alpha Cheer100", 100))
        assertEquals("!sr alpha", withoutCheermotes("Cheer50 Kappa30 !sr alpha 4Head20", 100))
        assertEquals("!sr Blink182", withoutCheermotes("Cheer50 !sr Blink182 cheer50", 100))
        assertEquals("!sr Maroon5 Sugar", withoutCheermotes("streamer300 !sr Maroon5 Sugar", 300), "a channel's own")
        assertEquals("!sr Blink182", withoutCheermotes("!sr Blink182 Cheer182", 182))
        assertEquals("!sr U2 One", withoutCheermotes("!sr U2 One", 100), "nothing adds up")
        assertEquals("", withoutCheermotes("Cheer1", 1))
    }

    @Test
    fun aCheerWithoutALinkIsRecordedAsIgnored() = runTest {
        val h = harness()
        val records = java.util.concurrent.CopyOnWriteArrayList<IntakeRecord>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { h.rig.intake.records.collect { records += it } }
        h.cheer("c1", "Cheer100 great stream")

        awaitUntil("record") { records.isNotEmpty() }
        settle()
        assertEquals(listOf("c1"), records.map { it.incoming.id })
        assertEquals(IntakeOutcome.Ignored, records.single().outcome)
        assertTrue(h.sends.isEmpty())
        assertTrue(h.rig.queued.isEmpty())
    }

    @Test
    fun cheerWithShortLinkIsFollowedAndQueued() = runTest {
        val h = harness()
        h.rig.shortLinks.leadsTo("https://spotify.link/abc", "${link(idA)}?si=x")
        h.cheer("c1", "Cheer100 spotify.link/abc", bits = 100)

        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertEquals("Alpha", h.rig.queued.single().track.name)
        assertEquals(Payment.Bits(100), h.rig.queued.single().payment)
        assertTrue("Alpha" in h.sends.single().message, h.sends.single().message)
    }

    @Test
    fun cheerWithUnresolvableShortLinkIsListedAndAnswered() = runTest {
        val h = harness()
        h.cheer("c1", "Cheer100 https://spotify.link/nowhere", bits = 100)

        awaitUntil("reply") { h.sends.isNotEmpty() }
        val entry = h.rig.rejectedEntries.single()
        assertEquals("c1", entry.id)
        assertEquals(RejectReason.ShortLinkUnresolved, entry.reason)
        assertEquals(Payment.Bits(100), entry.payment)
        assertTrue(h.rig.queued.isEmpty())
        assertEquals("@Name u1 Use the open.spotify.com link.", h.sends.single().message)
    }

    @Test
    fun belowMinimumIsRejectedPaidAndListed() = runTest {
        val h = harness()
        h.cheer("c1", "Cheer50 ${link(idA)}", bits = 50)

        awaitUntil("reply") { h.sends.isNotEmpty() }
        val entry = h.rig.rejectedEntries.single()
        assertEquals("c1", entry.id)
        assertEquals(RejectReason.BelowMinimum(100), entry.reason)
        assertEquals(Payment.Bits(50), entry.payment)
        assertEquals(RequestSource.BITS, entry.source)
        assertTrue(h.rig.queued.isEmpty())
        assertEquals("Alpha", entry.request?.track?.name, "listed with its track, so it can be added anyway")
        val reply = h.sends.single()
        assertNull(reply.replyTo)
        assertTrue(reply.message.startsWith("@Name u1 "), reply.message)
        assertTrue("100 Bits" in reply.message, reply.message)

        h.rig.intake.addAnyway("c1")
        awaitUntil("added anyway") { h.rig.queued.isNotEmpty() }
        assertEquals(Payment.Bits(50), h.rig.queued.single().payment)
        assertTrue(h.rig.rejectedEntries.isEmpty())
    }

    @Test
    fun belowMinimumWhileSpotifyIsDownIsStillListed() = runTest {
        val h = harness()
        h.rig.catalog.failure = SpotifyResult.Failed("boom")
        h.cheer("c1", "Cheer50 ${link(idA)}", bits = 50)

        awaitUntil("reply") { h.sends.isNotEmpty() }
        val entry = h.rig.rejectedEntries.single()
        assertEquals(RejectReason.BelowMinimum(100), entry.reason)
        assertNull(entry.request, "no track to add: the row offers Dismiss")
        assertTrue("100 Bits" in h.sends.single().message, h.sends.single().message)
    }

    @Test
    fun albumLinkIsRejectedPaid() = runTest {
        val h = harness()
        h.cheer("c1", "Cheer100 https://open.spotify.com/album/$idA", bits = 100)

        awaitUntil("reply") { h.sends.isNotEmpty() }
        val entry = h.rig.rejectedEntries.single()
        assertEquals(RejectReason.NotATrack("album"), entry.reason)
        assertEquals(Payment.Bits(100), entry.payment)
        assertTrue(h.rig.queued.isEmpty())
        assertTrue(h.sends.single().message.startsWith("@Name u1 "), h.sends.single().message)
    }

    @Test
    fun anonymousCheerHasNoNameInReply() = runTest {
        val h = harness()
        h.cheer("c1", "Cheer100 ${link(idA)}", anonymous = true)

        awaitUntil("reply") { h.sends.isNotEmpty() }
        val added = h.rig.queued.single()
        assertEquals("Anonymous", added.requester.displayName)
        assertNull(added.requester.twitchUserId)
        assertNull(added.requester.login)
        val reply = h.sends.single()
        assertFalse("@" in reply.message, reply.message)
        assertFalse("Anonymous" in reply.message, reply.message)
        assertTrue("Alpha" in reply.message, reply.message)
    }

    @Test
    fun anonymousBelowMinimumIsListedAndAnswered() = runTest {
        val h = harness()
        h.cheer("c1", "Cheer10 ${link(idA)}", bits = 10, anonymous = true)

        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertEquals("Anonymous", h.rig.rejectedEntries.single().requester.displayName)
        assertFalse("@" in h.sends.single().message, h.sends.single().message)
    }

    @Test
    fun switchedOffIgnoresCheers() = runTest {
        val h = harness()
        h.rig.settings.setForTest { it.copy(twitch = it.twitch.copy(bitsEnabled = false)) }
        h.cheer("c1", "Cheer100 ${link(idA)}")

        settle()
        assertTrue(h.sends.isEmpty())
        assertTrue(h.rig.queued.isEmpty())
        assertTrue(h.rig.rejectedEntries.isEmpty())
    }

    @Test
    fun spotifyDownCheerWaitsThenRepliesWhenQueued() = runTest {
        val h = harness()
        h.rig.catalog.failure = SpotifyResult.Failed("boom")
        h.cheer("c1", "Cheer100 ${link(idA)}")

        awaitUntil("waiting for Spotify") { h.rig.catalog.calls.isNotEmpty() }
        settle()
        assertTrue(h.sends.isEmpty()) // nothing to say yet
        assertTrue(h.rig.queued.isEmpty())
        assertTrue(h.rig.rejectedEntries.isEmpty())

        h.rig.catalog.failure = null
        advanceTimeBy(5_001)
        awaitUntil("reply once queued") { h.sends.isNotEmpty() }
        assertEquals("Alpha", h.rig.queued.single().track.name)
        val reply = h.sends.single()
        assertNull(reply.replyTo)
        assertTrue(reply.message.startsWith("@Name u1 "), reply.message)
        assertTrue("Alpha" in reply.message, reply.message)
    }

    /** A kill, a power cut or Windows shutting down: nobody calls stop(). */
    @Test
    fun aCheerWaitingBehindASlowLookupIsOnDiskFromItsArrival() = runTest {
        val h = harness()
        h.rig.catalog.tracks[idB] = h.rig.track(idB, "Bravo")
        h.rig.catalog.trackGates[idA] = CompletableDeferred() // a slow Spotify
        h.cheer("c1", "Cheer100 ${link(idA)}")
        awaitUntil("looking up") { h.rig.catalog.calls.isNotEmpty() }
        h.cheer("c2", "Cheer100 ${link(idB)}", viewer = "u2")
        h.cheer("c3", "Cheer50 ${link(idB)}", bits = 50, viewer = "u3")
        h.cheer("c4", "Cheer100 https://open.spotify.com/album/$idB", viewer = "u4")

        val next = TwitchTestRig(this, dir) // what the next start would find
        assertEquals(listOf("c1", "c2", "c4"), next.pending.pending.value.map { it.id })
        assertEquals("c3", next.rejectedEntries.single().id, "never waiting: the rules alone would let it in")
        assertEquals(RejectReason.BelowMinimum(100), next.rejectedEntries.single().reason)

        // The app goes on: each has one outcome, in the order they came.
        h.rig.catalog.trackGates.getValue(idA).complete(Unit)
        awaitUntil("replies") { h.sends.size == 4 }
        assertEquals(listOf("c1", "c2"), h.rig.queued.map { it.id })
        assertEquals(setOf("c3", "c4"), h.rig.rejectedEntries.map { it.id }.toSet())
        assertEquals("Bravo", h.rig.rejectedEntries.single { it.id == "c3" }.request?.track?.name)
        awaitUntil("no longer waiting") { h.rig.pending.pending.value.isEmpty() }
        advanceTimeBy(60_000)
        settle()
        assertEquals(4, h.sends.size, "nothing is tried or answered again")
    }

    @Test
    fun whatAViewerCheeredForCountsAlsoWhenTheSettingsChangeWhileItWaits() = runTest {
        val h = harness()
        h.rig.catalog.tracks[idB] = h.rig.track(idB, "Bravo")
        h.rig.catalog.trackGates[idA] = CompletableDeferred()
        h.cheer("c1", "Cheer100 ${link(idA)}")
        awaitUntil("looking up") { h.rig.catalog.calls.isNotEmpty() }
        h.cheer("c2", "Cheer100 ${link(idB)}", viewer = "u2")
        h.rig.settings.setForTest { it.copy(twitch = it.twitch.copy(bitsEnabled = false, bitsMinimum = 500)) }

        h.rig.catalog.trackGates.getValue(idA).complete(Unit)
        awaitUntil("both queued") { h.rig.queued.size == 2 }
        awaitUntil("no longer waiting") { h.rig.pending.pending.value.isEmpty() }
        assertTrue(h.rig.rejectedEntries.isEmpty())
    }

    @Test
    fun aRefusedCheerIsNotAnsweredAfterANewLogin() = runTest {
        val h = harness()
        h.rig.catalog.tracks[idB] = h.rig.track(idB, "Bravo")
        h.rig.catalog.trackGates[idA] = CompletableDeferred()
        val slow = CompletableDeferred<Unit>()
        h.rig.catalog.trackGates[idB] = slow
        h.cheer("c1", "Cheer100 ${link(idA)}")
        awaitUntil("looking up") { h.rig.catalog.calls.isNotEmpty() }
        h.cheer("c2", "Cheer50 ${link(idB)}", bits = 50, viewer = "u2")
        h.bits.stop() // the Twitch login died
        h.rig.sender.stop()
        slow.complete(Unit)
        awaitUntil("its track, for Add anyway") { h.rig.rejectedEntries.single().request?.track?.name == "Bravo" }

        advanceTimeBy(3_600_000)
        h.rig.sender.start()
        h.bits.start()
        settle()
        assertTrue(h.sends.isEmpty(), "${h.sends}")
        assertEquals("c2", h.rig.rejectedEntries.single().id)
    }

    /** Nothing runs between the stop and the checks, like after a fatal error, which blocks the thread these coroutines need. */
    @Test
    fun cheersNotHandledYetAreKeptWhenTheSourceStops() = runTest {
        val h = harness()
        h.rig.catalog.tracks[idB] = h.rig.track(idB, "Bravo")
        h.rig.catalog.trackGates[idA] = CompletableDeferred() // a slow Spotify
        h.cheer("c1", "Cheer100 ${link(idA)}")
        awaitUntil("looking up") { h.rig.catalog.calls.isNotEmpty() }
        h.cheer("c2", "Cheer100 ${link(idB)}", viewer = "u2")
        h.cheer("c3", "Cheer50 ${link(idB)}", bits = 50, viewer = "u3")
        h.cheer("c4", "Cheer100 great stream", viewer = "u4")
        runCurrent()
        h.cheer("c5", "Cheer250 ${link(idB)}", bits = 250, anonymous = true)
        h.bits.stop()

        assertEquals(listOf("c1", "c2", "c5"), h.rig.pending.pending.value.map { it.id })
        val last = h.rig.pending.pending.value.last()
        assertEquals(Payment.Bits(250), last.payment)
        assertEquals("Anonymous", last.requester.displayName)
        val refused = h.rig.rejectedEntries.single()
        assertEquals("c3", refused.id, "never waiting: the rules alone would let it in")
        assertEquals(RejectReason.BelowMinimum(100), refused.reason)

        // The login died, but the app goes on: they are still requests.
        h.rig.catalog.trackGates.clear()
        advanceTimeBy(5_001)
        awaitUntil("queued") { h.rig.queued.size == 3 }
        assertEquals(setOf("c1", "c2", "c5"), h.rig.queued.map { it.id }.toSet())
        assertEquals(listOf("c3"), h.rig.rejectedEntries.map { it.id })
        awaitUntil("no longer waiting") { h.rig.pending.pending.value.isEmpty() }
    }

    @Test
    fun cheersLeftWhileBitsAreOffAreNotKept() = runTest {
        val h = harness()
        h.rig.settings.setForTest { it.copy(twitch = it.twitch.copy(bitsEnabled = false)) }
        h.cheer("c1", "Cheer100 ${link(idA)}")
        h.bits.stop()

        settle()
        assertTrue(h.rig.pending.pending.value.isEmpty())
        assertTrue(h.rig.queued.isEmpty())
    }

    @Test
    fun stopEndsTheSource() = runTest {
        val h = harness()
        h.bits.stop()
        runCurrent()
        h.cheer("c1", "Cheer100 ${link(idA)}")

        settle()
        assertTrue(h.sends.isEmpty())
        assertTrue(h.rig.queued.isEmpty())
    }
}
