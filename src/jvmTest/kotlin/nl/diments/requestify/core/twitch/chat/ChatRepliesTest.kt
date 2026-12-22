package nl.diments.requestify.core.twitch.chat

import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import nl.diments.requestify.core.intake.IntakeOutcome
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.NowPlayingKind
import nl.diments.requestify.core.playback.PlaybackSnapshot
import nl.diments.requestify.core.settings.ChatPermission
import nl.diments.requestify.core.stream.RequestsMode

class ChatRepliesTest {
    private lateinit var savedLocale: Locale

    @BeforeTest fun setUp() { savedLocale = Locale.getDefault() }
    @AfterTest fun tearDown() { Locale.setDefault(savedLocale) }

    /** A track, artist and viewer named like commands: a reply must never start with one. */
    private val track = Track("t1", "spotify:track:t1", "!skip all", listOf("!remove 1"), 200_000, false, null)
    private val request = Request("r1", track, Requester("!blacklist", "viewer", "u1"), RequestSource.CHAT, null, 0)

    private val reasons = listOf(
        RejectReason.NotATrack("album"), RejectReason.NotATrack("unknown"), RejectReason.NotATrack(RejectReason.NotATrack.OTHER_LINK),
        RejectReason.NoMatch, RejectReason.Unplayable,
        RejectReason.SpotifyUnavailable, RejectReason.TrackBlocked, RejectReason.ArtistBlocked, RejectReason.Explicit,
        RejectReason.TooShort(30_000), RejectReason.TooLong(420_000), RejectReason.Closed, RejectReason.QueueFull(25),
        RejectReason.ViewerLimit(2), RejectReason.Cooldown(95_000), RejectReason.Duplicate, RejectReason.BelowMinimum(100),
        RejectReason.ShortLinkUnresolved, RejectReason.BelowMinimumAmount(100, "EUR"), RejectReason.OtherCurrency("USD"),
    )

    private suspend fun everyReply(): List<String> {
        val replies = ChatReplies()
        val playing = NowPlaying(track, 1_000, true, request, 0)
        val snapshot = PlaybackSnapshot(listOf(request), request, request, emptyList(), playing)
        val ownMusic = snapshot.copy(nowPlaying = playing.copy(request = null), playing = null)
        val nothing = snapshot.copy(nowPlaying = null, queue = emptyList(), handedOver = null)
        return buildList {
            for (position in listOf(0, 1, 3)) {
                for (waitMs in listOf(null, 0L, 400_000L)) {
                    add(replies.outcome(IntakeOutcome.Accepted(request, position, waitMs), null, refundedPoints = false))
                }
            }
            for (reason in reasons) {
                add(replies.outcome(IntakeOutcome.Rejected(reason, track, listed = true), null, refundedPoints = false))
                add(replies.outcome(IntakeOutcome.Rejected(reason, track, listed = true), null, refundedPoints = true))
            }
            add(replies.usage("sr", null))
            ChatPermission.entries.forEach { add(replies.denied(it, null)) }
            add(replies.song(snapshot, 0, null))
            add(replies.song(ownMusic, 0, null))
            add(replies.song(nothing, 0, null))
            add(replies.queue(snapshot, "u1", 0, null))
            add(replies.queue(snapshot.copy(handedOverOutOfSight = true), "u1", 0, null))
            add(replies.queue(nothing, "u1", 0, null))
            add(replies.queue(snapshot.copy(handedOver = null), null, 0, null))
            add(replies.wrongSong(request, null))
            add(replies.wrongSong(null, null))
            add(replies.wrongSongStays(null))
            add(replies.song(nothing.copy(namelessPlays = true), 0, null))
            add(replies.skipped(track, null))
            add(replies.skipped(null, null))
            add(replies.skipFailed(null))
            add(replies.blacklisted(track, null))
            add(replies.blockedNotSkipped(track, null))
            add(replies.blacklistFailed(null))
            add(replies.blacklistTooLate(null))
            add(replies.blockedAndRemoved(track, null))
            add(replies.blacklistUsage("blacklist", null))
            add(replies.viewerBlacklisted("!skip", null))
            add(replies.viewerNotFound("!skip", null))
            add(replies.viewerBlacklistFailed(null))
            add(replies.broadcasterNotBlocked(null))
            add(replies.removed(request, 1, "remove", null))
            add(replies.removed(null, 4, "remove", null))
            add(replies.removed(null, null, "remove", null))
            RequestsMode.entries.forEach { add(replies.requests(it, null)) }
            add(replies.requestsUsage("requests", null))
            add(ChatReplies(lastRound = { true }).outcome(IntakeOutcome.Rejected(RejectReason.Closed, track, listed = true), null, refundedPoints = true))
        }.filterNotNull()
    }

    /** Each 200 s long, and asked by the viewer with that id. */
    private fun requestBy(viewerId: String, n: Int) = Request(
        "r$n", Track("t$n", "spotify:track:t$n", "Song $n", listOf("Artist"), 200_000, false, null),
        Requester("Viewer", "viewer", viewerId), RequestSource.CHAT, null, 0,
    )

    /** 80 s of its 200 s are left at 20 s on the clock. */
    private val playing = NowPlaying(track, progressMs = 100_000, isPlaying = true, request = null, sampledAtEpochMs = 0)

    private fun snapshot(vararg viewers: String, handedOver: String? = null, playing: NowPlaying? = this.playing, queuePlays: Boolean = true) =
        PlaybackSnapshot(
            viewers.mapIndexed { i, viewer -> requestBy(viewer, i + 1) }, handedOver?.let { requestBy(it, 0) }, null, emptyList(), playing, queuePlays,
        )

    private suspend fun you(snapshot: PlaybackSnapshot) = ChatReplies().queue(snapshot, "u1", nowMs = 20_000, null).substringAfterLast("; ")

    @Test
    fun queueTellsAboutHowLongTheAskersRequestsTake() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        assertEquals("Jij staat op #1 (≈ 2 min)", you(snapshot("u1")))
        assertEquals("Jij staat op #1 (≈ 5 min)", you(snapshot("u1", handedOver = "u2")), "after the one Spotify has")
        assertEquals("Jij staat op #2 (≈ 5 min), #4 (≈ 12 min)", you(snapshot("u2", "u1", "u2", "u1")))
        val atItsEnd = playing.copy(progressMs = 200_000)
        assertEquals("Jij staat op #1 (≈ 1 min)", you(snapshot("u1", playing = atItsEnd)))
    }

    @Test
    fun queueTellsNoTimeWhileNothingGoesToSpotifyOrItIsPaused() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        assertEquals("Jij staat op #1", you(snapshot("u1", queuePlays = false)))
        assertEquals("Jij staat op #1", you(snapshot("u1", playing = playing.copy(isPlaying = false))))
        assertEquals("Jij staat op #1", you(snapshot("u1", playing = playing.copy(kind = NowPlayingKind.LastPlayed))))
        assertEquals("Jij staat op #1", you(snapshot("u1", playing = null)))
    }

    @Test
    fun queueSaysWhoseRequestIsNext() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        assertEquals("Straks: Song 0 – Artist; Jouw nummer is het volgende", ChatReplies().queue(snapshot(handedOver = "u1"), "u1", 20_000, null))
        assertEquals(
            "Straks: Song 0 – Artist; 1. Song 1 – Artist; Jouw nummer is het volgende; Jij staat op #1 (≈ 5 min)",
            ChatReplies().queue(snapshot("u1", handedOver = "u1"), "u1", 20_000, null),
        )
        Locale.setDefault(Locale.ENGLISH)
        assertEquals("Next: Song 0 – Artist", ChatReplies().queue(snapshot(handedOver = "u2"), "u1", 20_000, null))
        assertEquals("Next: Song 0 – Artist", ChatReplies().queue(snapshot(handedOver = "u2"), null, 20_000, null))
    }

    /** Spotify does not list it: it is behind at least 20 songs of the streamer's own, or Spotify dropped it. */
    @Test
    fun aRequestThatSpotifyDoesNotListIsNotCalledNext() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        val outOfSight = snapshot("u2", handedOver = "u1").copy(handedOverOutOfSight = true)
        assertEquals(
            "Naar Spotify gestuurd: Song 0 – Artist; 1. Song 1 – Artist; Jouw nummer kan nog even duren",
            ChatReplies().queue(outOfSight, "u1", 20_000, null),
        )
        assertEquals("Jij staat op #1", ChatReplies().queue(outOfSight, "u2", 20_000, null).substringAfterLast("; "))
        Locale.setDefault(Locale.ENGLISH)
        assertEquals(
            "Sent to Spotify: Song 0 – Artist; 1. Song 1 – Artist; Your song can take a while",
            ChatReplies().queue(outOfSight, "u1", 20_000, null),
        )
    }

    private suspend fun song(playing: NowPlaying, nowMs: Long = 20_000) =
        ChatReplies().song(snapshot(playing = playing), nowMs, null)

    /** The streamer's own add has no requester's name, nor does every donation have one. */
    @Test
    fun songNeverNamesARequesterWithoutAName() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        fun by(requester: Requester, source: RequestSource) = playing.copy(
            track = track.copy(name = "Alpha", artists = listOf("Artist")),
            request = request.copy(requester = requester, source = source),
        )
        assertEquals("Nu aan: Alpha – Artist (aangevraagd door Kim)", song(by(Requester("Kim", "kim", "u1"), RequestSource.CHAT)))
        assertEquals("Nu aan: Alpha – Artist (de eigen muziek van de streamer)", song(by(Requester(""), RequestSource.MANUAL)))
        assertEquals("Nu aan: Alpha – Artist (aangevraagd door kim)", song(by(Requester(" ", "kim", "u1"), RequestSource.CHAT)))
        assertEquals("Nu aan: Alpha – Artist", song(by(Requester(""), RequestSource.STREAMELEMENTS)))
    }

    /** Spotify gave no answer since: something else plays by now, for hours perhaps. */
    @Test
    fun aSongThatIsLongOverIsNotTheOneThatPlaysAndTellsNoTime() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        val end = 100_000L // 100 s are left of it at 0
        assertTrue(song(playing, end + 89_999).startsWith("Nu aan: "), "the next answer can still be on its way")
        assertEquals("Ik kan nu niet zien welk nummer er speelt.", song(playing, end + 90_000))
        assertTrue(song(playing.copy(isPlaying = false), end + 90_000).startsWith("Nu aan: "), "paused, it does not end")

        suspend fun you(nowMs: Long) = ChatReplies().queue(snapshot("u1"), "u1", nowMs, null).substringAfterLast("; ")
        assertEquals("Jij staat op #1 (≈ 1 min)", you(end + 89_999))
        assertEquals("Jij staat op #1", you(end + 90_000))
    }

    /** Nor is the last-played card a sign that nothing plays then: it is from before. */
    @Test
    fun nothingPlaysOnlyWhenSpotifySaysSo() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        suspend fun song(snapshot: PlaybackSnapshot) = ChatReplies().song(snapshot, 20_000, null)
        for (state in listOf(snapshot(playing = null), snapshot(playing = playing.copy(kind = NowPlayingKind.LastPlayed)))) {
            assertEquals("Er speelt niets.", song(state))
            assertEquals("Ik kan nu niet zien welk nummer er speelt.", song(state.copy(pollFailed = true)))
        }
        assertTrue(song(snapshot().copy(pollFailed = true)).startsWith("Nu aan: "), "one missed answer changes nothing")
    }

    @Test
    fun aViewerWithManyRequestsStillGetsAReplyThatFits() = runBlocking {
        val text = ChatReplies().queue(snapshot(*Array(80) { "u1" }), "u1", 20_000, null)
        assertTrue(text.length <= 500, "${text.length} characters")
        assertTrue("You are at #1 (≈ 2 min), #2 (≈ 5 min)" in text, text)
    }

    @Test
    fun anAddedRequestTellsNoTimeWhenThatCannotBeTold() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        suspend fun added(waitMs: Long?) = ChatReplies().outcome(IntakeOutcome.Accepted(requestBy("u1", 1), 3, waitMs), null, refundedPoints = false)
        assertEquals("Toegevoegd: Song 1 – Artist op #3", added(null))
        assertEquals("Toegevoegd: Song 1 – Artist op #3 (zo meteen)", added(0))
        assertEquals("Toegevoegd: Song 1 – Artist op #3 (≈ 7 min)", added(400_000))
    }

    @Test
    fun blacklistWithoutASkipSaysBlockedOnly() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        val text = ChatReplies().blockedNotSkipped(Track("t2", "spotify:track:t2", "Alpha", listOf("Artist"), 200_000, false, null), null)
        assertEquals("Geblokkeerd: Alpha – Artist", text)
    }

    /** The saved reason stays "closed"; only the words differ, and points that came back are still mentioned. */
    @Test
    fun aRequestRefusedDuringTheLastRoundHearsSo() = runBlocking {
        var lastRound = true
        val replies = ChatReplies(lastRound = { lastRound })
        val closed = IntakeOutcome.Rejected(RejectReason.Closed, track, listed = true)
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        assertEquals("Het is de laatste ronde: er kunnen geen verzoekjes meer bij.", replies.outcome(closed, null, refundedPoints = false))
        assertEquals(
            "@Jan Het is de laatste ronde: er kunnen geen verzoekjes meer bij. Je punten zijn teruggegeven.",
            replies.outcome(closed, "@Jan ", refundedPoints = true),
        )
        Locale.setDefault(Locale.ENGLISH)
        assertEquals("It’s the last round: no new requests.", replies.outcome(closed, null, refundedPoints = false))
        lastRound = false
        assertEquals("Requests are closed right now.", replies.outcome(closed, null, refundedPoints = false))
    }

    @Test
    fun oneRequestIsNotPlural() = runBlocking {
        suspend fun says(reason: RejectReason) =
            ChatReplies().outcome(IntakeOutcome.Rejected(reason, track, listed = true), null, refundedPoints = false)
        Locale.setDefault(Locale.ENGLISH)
        assertEquals("You already have 1 request waiting.", says(RejectReason.ViewerLimit(1)))
        assertEquals("You already have 2 requests waiting.", says(RejectReason.ViewerLimit(2)))
        assertEquals("The queue is full (1 request).", says(RejectReason.QueueFull(1)))
        assertEquals("The queue is full (25 requests).", says(RejectReason.QueueFull(25)))
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        assertEquals("Je hebt al 1 verzoekje in de wachtrij.", says(RejectReason.ViewerLimit(1)))
        assertEquals("Je hebt al 2 verzoekjes in de wachtrij.", says(RejectReason.ViewerLimit(2)))
        assertEquals("De wachtrij is vol (1 verzoekje).", says(RejectReason.QueueFull(1)))
    }

    @Test
    fun noReplyStartsWithACommand() = runBlocking {
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("nl-NL"))) {
            Locale.setDefault(locale)
            for (reply in everyReply()) {
                assertFalse(reply.startsWith("!"), "$locale: \"$reply\" would be read as a command")
            }
        }
    }

    @Test
    fun donorNamesCannotBreakTheReply() = runBlocking {
        val names = listOf("", "   ", "!skip", "/me hi", "🎵", "a".repeat(300))
        val outcomes = listOf(
            IntakeOutcome.Accepted(request, 2, 400_000),
            IntakeOutcome.Accepted(request, 0, 0),
            IntakeOutcome.Rejected(RejectReason.BelowMinimumAmount(500, "EUR"), track, listed = true),
            IntakeOutcome.Rejected(RejectReason.TrackBlocked, track, listed = true),
        )
        val prefixes = mapOf(Locale.ENGLISH to "Donation request from ", Locale.forLanguageTag("nl-NL") to "Donatieverzoek van ")
        for ((locale, prefix) in prefixes) {
            Locale.setDefault(locale)
            for (name in names) {
                for (outcome in outcomes) {
                    val reply = assertNotNull(ChatReplies().donationOutcome(outcome, name), "$locale $name $outcome")
                    assertTrue(reply.startsWith(prefix), "$locale: \"$reply\"")
                    assertFalse(reply.startsWith("!") || reply.startsWith("/"), "$locale: \"$reply\"")
                    assertTrue(reply.length <= 500, "$locale: ${reply.length} characters")
                    assertFalse(name.length > 50 && name in reply, "a long name is cut")
                }
            }
            assertNull(ChatReplies().donationOutcome(IntakeOutcome.Ignored, "Jan"))
            assertNull(ChatReplies().donationOutcome(IntakeOutcome.Pending, "Jan"))
        }
    }
}
