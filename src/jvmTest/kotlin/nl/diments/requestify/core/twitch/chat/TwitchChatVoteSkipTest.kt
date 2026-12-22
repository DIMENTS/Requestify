package nl.diments.requestify.core.twitch.chat

import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.queue.PersistedPlayback
import nl.diments.requestify.core.queue.QueueStore
import nl.diments.requestify.core.queue.RequestQueue
import nl.diments.requestify.core.settings.ChatPermission
import nl.diments.requestify.core.settings.TwitchSettings
import nl.diments.requestify.core.settings.setForTest
import nl.diments.requestify.core.spotify.SpotifyResult
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.twitch.eventsub.EventSubEvent

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class TwitchChatVoteSkipTest {
    private lateinit var dir: Path
    private lateinit var savedLocale: Locale

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("requestify-votes")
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

    private class Harness(val rig: TwitchTestRig) {
        private var messages = 0

        fun vote(vararg viewers: String, badges: Set<String> = emptySet()) = viewers.forEach { viewer ->
            rig.events.tryEmit(
                EventSubEvent.ChatMessage("$viewer-${messages++}", viewer, "login_$viewer", "Name $viewer", "!voteskip", badges, null),
            )
        }

        val said get() = rig.twitch.sends.map { it.message }
        val skips get() = rig.player.callsTo("skipNext").size
    }

    private fun request(id: String = "r1", source: RequestSource = RequestSource.CHAT, payment: Payment? = null, trackId: String = idA) = Request(
        id, nl.diments.requestify.core.model.Track(trackId, "spotify:track:$trackId", "Alpha", listOf("Artist Alpha"), 200_000, false, null, emptyList()),
        Requester("Kim", "kim", "asker"), source, payment, createdAtEpochMs = 0,
    )

    /**
     * Chat with !voteskip on while [playing] plays (null: the streamer's own music) and [handedOver] is next. Spotify
     * has it paused without [isPlaying], and has nothing at all without [active].
     */
    private fun TestScope.harness(
        playing: Request?,
        handedOver: Request? = null,
        isPlaying: Boolean = true,
        active: Boolean = true,
        settings: (TwitchSettings) -> TwitchSettings = { it.copy(voteSkipEnabled = true, voteSkipVotes = 3) },
    ): Harness {
        val rig = TwitchTestRig(this, dir)
        QueueStore(JsonFileStore(dir.resolve("queue.json"), PersistedPlayback.serializer()) { PersistedPlayback() })
            .save(PersistedPlayback(RequestQueue(), handedOver = handedOver, playing = playing))
        rig.settings.setForTest { it.copy(twitch = settings(it.twitch)) }
        if (active) rig.player.plays(playing?.track ?: rig.track(idA, "Alpha"), progressMs = 10_000, isPlaying)
        rig.player.userQueueResult = SpotifyResult.Ok(listOfNotNull(handedOver?.track?.id))
        rig.controller.start()
        val chat = TwitchChat(
            events = rig.events,
            intake = rig.intake,
            controller = rig.controller,
            api = rig.twitch.api,
            settings = rig.settings,
            replies = rig.replies,
            sender = rig.sender,
            broadcasterId = { RecordingTwitchApi.BROADCASTER_ID },
            scope = backgroundScope,
            clock = { testScheduler.currentTime },
        )
        rig.sender.start()
        chat.start()
        if (active) awaitUntil("now playing") { rig.controller.snapshot().nowPlaying != null } else settle()
        return Harness(rig)
    }

    private val firstVote = "1 of the 3 votes to skip Alpha – Artist Alpha. Vote too with !voteskip."

    @Test
    fun enoughViewersSkipTheSongOnceAndChatHearsTheFirstVoteAndTheResult() = runTest {
        val h = harness(request())
        h.vote("u1", "u1", "u2", "u1")
        awaitUntil("the first vote") { h.said.isNotEmpty() }
        settle()
        assertEquals(listOf(firstVote), h.said)
        assertEquals(0, h.skips)

        h.vote("u3", "u4", "u5") // together
        awaitUntil("the result") { h.said.size == 2 }
        settle()
        assertEquals("Voted away: Alpha – Artist Alpha", h.said.last())
        assertEquals(1, h.skips)

        advanceTimeBy(6_000) // Spotify is slow, and still plays it
        h.vote("u6", "u7", "u8")
        settle()
        assertEquals(1, h.skips)
        assertEquals(2, h.said.size)
    }

    @Test
    fun itIsOffUntilTheStreamerWantsIt() = runTest {
        val h = harness(request()) { it.copy(voteSkipVotes = 2) }
        h.vote("u1", "u2", "u3")
        settle()
        assertEquals(emptyList(), h.said)
        assertEquals(0, h.skips)
    }

    @Test
    fun aSingleViewerNeverSkipsWhateverTheFileSays() = runTest {
        val h = harness(request()) { it.copy(voteSkipEnabled = true, voteSkipVotes = 0) }
        h.vote("u1")
        awaitUntil("the first vote") { h.said.isNotEmpty() }
        settle()
        assertEquals(0, h.skips)
        h.vote("u2")
        awaitUntil("skipped") { h.skips == 1 }
    }

    @Test
    fun onlyAFreeRequestOfAViewerCanBeVotedAway() = runTest {
        for (playing in listOf(
            null,
            request(source = RequestSource.MANUAL),
            request(source = RequestSource.BITS, payment = Payment.Bits(100)),
        )) {
            val h = harness(playing)
            h.vote("u1", "u2", "u3", "u4")
            settle()
            assertEquals(emptyList(), h.said, "$playing")
            assertEquals(0, h.skips, "$playing")
            h.rig.controller.stop()
        }
        val redeemed = harness(request(source = RequestSource.CHANNEL_POINTS))
        redeemed.vote("u1", "u2", "u3")
        awaitUntil("skipped") { redeemed.skips == 1 }
    }

    /** The next request may be the same song again: the votes were against the one before it. */
    @Test
    fun votesGoWithTheRequest() = runTest {
        val h = harness(request("r1"), handedOver = request("r2", trackId = idB))
        h.vote("u1", "u2")
        awaitUntil("the first vote") { h.said.isNotEmpty() }
        h.rig.player.plays(h.rig.track(idB, "Alpha"))
        advanceTimeBy(3_000)
        awaitUntil("the next request plays") { h.rig.controller.snapshot().playing?.id == "r2" }

        h.vote("u3")
        awaitUntil("a first vote again") { h.said.size == 2 }
        settle()
        assertEquals(listOf(firstVote, firstVote), h.said)
        assertEquals(0, h.skips)
    }

    /** The stream runs behind: these votes were for the song that was just skipped. */
    @Test
    fun votesRightAfterASkipDoNotCountForTheNextSong() = runTest {
        val h = harness(request("r1"), handedOver = request("r2", trackId = idB))
        h.rig.controller.skipFromChat()
        h.rig.player.plays(h.rig.track(idB, "Alpha"))
        advanceTimeBy(1_500)
        awaitUntil("the next request plays") { h.rig.controller.snapshot().playing?.id == "r2" }
        h.vote("u1", "u2", "u3")
        settle()
        assertEquals(emptyList(), h.said)
        assertEquals(1, h.skips)

        advanceTimeBy(5_000)
        h.vote("u1", "u2", "u3")
        awaitUntil("the result") { h.said.size == 2 }
        assertEquals(2, h.skips)
    }

    /** The last poll was a moment ago: Spotify plays something else by the time the deciding vote comes. */
    @Test
    fun aSongThatIsOverByThenIsNotSkippedNorTheOneAfterIt() = runTest {
        val h = harness(request())
        h.vote("u1", "u2")
        awaitUntil("the first vote") { h.said.isNotEmpty() }
        settle()
        h.rig.player.plays(h.rig.track(idB, "Bravo"))
        h.vote("u3")
        settle()
        assertEquals(0, h.skips)
        assertEquals(listOf(firstVote), h.said)
    }

    /** The free song of the last poll can be over by now, and what plays then may be paid for. */
    @Test
    fun votesSkipNothingWhileSpotifyDoesNotSayWhatPlays() = runTest {
        for (noAnswer in listOf(SpotifyResult.RateLimited(600_000, quota = true), SpotifyResult.Failed("HTTP 503"))) {
            val h = harness(request("r1"), handedOver = request("r2", RequestSource.BITS, Payment.Bits(500), trackId = idB))
            h.rig.player.currentlyPlayingResult = noAnswer
            h.vote("u1", "u2", "u3")
            awaitUntil("the first vote") { h.said.isNotEmpty() }
            settle()
            assertEquals(0, h.skips, "$noAnswer")
            assertEquals(listOf(firstVote), h.said, "$noAnswer")
            h.rig.controller.stop()
        }
    }

    @Test
    fun aSongThatIsOverTakesNoVotesWhileSpotifyGivesNoAnswer() = runTest {
        val h = harness(request("r1"), handedOver = request("r2", RequestSource.BITS, Payment.Bits(500), trackId = idB))
        h.rig.player.currentlyPlayingResult = SpotifyResult.Failed("HTTP 503")
        advanceTimeBy(190_000)
        h.vote("u1", "u2", "u3")
        settle()
        assertEquals(emptyList(), h.said)
        assertEquals(0, h.skips)
    }

    /** By the time Spotify gets the skip it can play the request after it. */
    @Test
    fun aSongThatEndsInAMomentIsNotVotedAway() = runTest {
        val h = harness(request("r1"), handedOver = request("r2", RequestSource.BITS, Payment.Bits(500), trackId = idB))
        h.vote("u1", "u2")
        awaitUntil("the first vote") { h.said.isNotEmpty() }
        settle()
        h.rig.player.plays(request().track, progressMs = 196_000)
        h.vote("u3")
        settle()
        assertEquals(0, h.skips)
        assertEquals(listOf(firstVote), h.said)
    }

    /**
     * Spotify gave no answer to the skip: "voted away" would be wrong. There are enough votes, so any next one tries it
     * again, also from a viewer who voted before: perhaps nobody else watches. But only after a while, as every try costs
     * Spotify calls and chat does not hear that it failed.
     */
    @Test
    fun aSkipThatSpotifyRefusesIsNotAnnouncedAndAVoteTriesAgainAfterAWhile() = runTest {
        val h = harness(request())
        h.rig.player.skipResult = SpotifyResult.Failed("no answer")
        h.vote("u1", "u2", "u3")
        awaitUntil("tried") { h.skips == 1 }
        settle()
        repeat(29) {
            advanceTimeBy(1_000)
            h.vote("u1", "u4")
            settle()
        }
        assertEquals(1, h.skips)
        advanceTimeBy(1_000)
        h.vote("u1")
        awaitUntil("tried again") { h.skips == 2 }
        settle()
        assertEquals(listOf(firstVote), h.said)

        h.rig.player.skipResult = SpotifyResult.Ok(Unit)
        advanceTimeBy(30_000)
        h.vote("u1")
        awaitUntil("the result") { h.said.size == 2 }
        assertEquals("Voted away: Alpha – Artist Alpha", h.said.last())
        h.vote("u1", "u2")
        settle()
        assertEquals(3, h.skips)
    }

    /** The streamer stopped the music, for a talk or a break: a skip would start it again. */
    @Test
    fun aPausedSongCannotBeVotedAway() = runTest {
        val h = harness(request(), isPlaying = false)
        h.vote("u1", "u2", "u3", "u4")
        settle()
        assertEquals(emptyList(), h.said)
        assertEquals(0, h.skips)

        h.rig.player.plays(request().track, progressMs = 10_000)
        advanceTimeBy(3_000)
        awaitUntil("it plays again") { h.rig.controller.snapshot().nowPlaying?.isPlaying == true }
        h.vote("u1", "u2", "u3")
        awaitUntil("the result") { h.said.size == 2 }
        assertEquals(1, h.skips)
    }

    /** The last poll was a moment ago: it is paused by the time the deciding vote comes. */
    @Test
    fun aSongThatIsPausedByThenIsNotSkipped() = runTest {
        val h = harness(request())
        h.vote("u1", "u2")
        awaitUntil("the first vote") { h.said.isNotEmpty() }
        settle()
        h.rig.player.plays(request().track, progressMs = 12_000, isPlaying = false)
        h.vote("u3")
        settle()
        assertEquals(0, h.skips)
        assertEquals(listOf(firstVote), h.said)
    }

    /** The PC was shut down during the request, so it is still saved as the one that plays. */
    @Test
    fun aRequestLeftFromLastTimeCannotBeVotedAwayWhileNothingPlays() = runTest {
        val h = harness(request(), active = false)
        assertEquals("r1", h.rig.controller.loadedSnapshot().playing?.id)
        h.vote("u1", "u2", "u3")
        settle()
        assertEquals(emptyList(), h.said)
        assertEquals(0, h.skips)
    }

    @Test
    fun onlyWhoMayRequestSongsMayVote() = runTest {
        val h = harness(request()) { it.copy(voteSkipEnabled = true, voteSkipVotes = 2, chatPermission = ChatPermission.Subscribers) }
        h.rig.blacklist.addViewer("blocked", "login_blocked", null, 0)
        h.vote("u1", "u2", "u3")
        h.vote("blocked", "s1", badges = setOf("subscriber"))
        awaitUntil("the first vote") { h.said.isNotEmpty() }
        settle()
        assertEquals(0, h.skips)
        assertEquals(1, h.said.size, "nobody is told that they may not vote: ${h.said}")
        h.vote("s2", badges = setOf("subscriber"))
        awaitUntil("skipped") { h.skips == 1 }
    }
}
