package nl.diments.requestify.core.twitch.chat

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
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.blacklist.Blacklist
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.spotify.CurrentlyPlaying
import nl.diments.requestify.core.spotify.SpotifyResult
import nl.diments.requestify.core.twitch.eventsub.EventSubEvent

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class TwitchChatModTest {
    private lateinit var dir: Path
    private lateinit var savedLocale: Locale

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("requestify-chat-mod")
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
    private val idC = "C".repeat(22)
    private fun link(id: String) = "https://open.spotify.com/track/$id"

    private class Harness(val rig: TwitchTestRig) {
        fun message(id: String, text: String, viewer: String = "u1", badges: Set<String> = emptySet()) {
            rig.events.tryEmit(
                EventSubEvent.ChatMessage(id, viewer, "login_$viewer", "Name $viewer", text, badges, null),
            )
        }

        fun mod(id: String, text: String, moderator: String = "mod1") = message(id, text, moderator, setOf("moderator"))

        val sends get() = rig.twitch.sends
    }

    private fun TestScope.harness(playing: Boolean = false): Harness {
        val rig = TwitchTestRig(this, dir)
        rig.catalog.tracks[idA] = rig.track(idA, "Alpha")
        rig.catalog.tracks[idB] = rig.track(idB, "Bravo")
        rig.catalog.tracks[idC] = rig.track(idC, "Charlie")
        if (playing) {
            rig.player.plays(rig.track(idA, "Alpha"), progressMs = 10_000)
            rig.controller.start()
        }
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
        runCurrent()
        if (playing) awaitUntil("now playing") { rig.controller.snapshot().nowPlaying != null }
        return Harness(rig)
    }

    @Test
    fun viewerCannotSkip() = runTest {
        val h = harness(playing = true)
        h.message("m1", "!skip", viewer = "u1")
        h.message("m2", "!skip", viewer = "u2", badges = setOf("subscriber", "vip"))
        h.message("probe", "!song", viewer = "u3")

        awaitUntil("probe reply") { h.sends.isNotEmpty() }
        settle()
        assertEquals(listOf("probe"), h.sends.map { it.replyTo })
        assertTrue(h.rig.player.callsTo("skipNext").isEmpty())
    }

    @Test
    fun modSkipSkips() = runTest {
        val h = harness(playing = true)
        h.message("m1", "!skip", viewer = "mod1", badges = setOf("moderator"))

        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertEquals(1, h.rig.player.callsTo("skipNext").size)
        assertEquals("m1", h.sends.single().replyTo)
        assertTrue("Skipped" in h.sends.single().message && "Alpha" in h.sends.single().message, h.sends.single().message)
    }

    @Test
    fun twoModsSkippingTheSameSongSkipOnlyThatSong() = runTest {
        val h = harness(playing = true)
        h.message("a", "!sr ${link(idB)}", viewer = "u1")
        awaitUntil("queued") { h.sends.size == 1 }
        h.message("m1", "!skip", viewer = "mod1", badges = setOf("moderator"))
        h.message("m2", "!skip", viewer = "mod2", badges = setOf("moderator")) // Spotify still reports Alpha
        awaitUntil("skipped") { h.sends.size == 2 }
        settle()

        h.rig.player.plays(h.rig.track(idB, "Bravo"))
        testScheduler.advanceTimeBy(3_000)
        awaitUntil("Bravo shows") { h.rig.controller.snapshot().nowPlaying?.track?.id == idB }
        h.message("m3", "!skip", viewer = "mod3", badges = setOf("moderator")) // heard Alpha on the delayed stream
        h.message("probe", "!queue", viewer = "u2")
        awaitUntil("probe reply") { h.sends.any { it.replyTo == "probe" } }
        settle()
        assertEquals(1, h.rig.player.callsTo("skipNext").size, "the request that came next is not skipped with it")
        assertEquals(listOf("a", "m1", "probe"), h.sends.map { it.replyTo })

        testScheduler.advanceTimeBy(2_000)
        h.message("m4", "!skip", viewer = "mod1", badges = setOf("moderator"))
        awaitUntil("skipped again") { h.sends.size == 4 }
        assertEquals(2, h.rig.player.callsTo("skipNext").size, "a while later it is another skip")
        assertTrue("Bravo" in h.sends.last().message, h.sends.last().message)
    }

    @Test
    fun aSkipOfASongTheStreamerJustPickedSkipsAndNamesThatOne() = runTest {
        val h = harness(playing = true)
        h.rig.player.plays(h.rig.track(idC, "Charlie")) // picked in Spotify itself: no poll has seen it yet
        h.message("m1", "!skip", viewer = "mod1", badges = setOf("moderator"))

        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertEquals(1, h.rig.player.callsTo("skipNext").size)
        assertTrue("Skipped" in h.sends.single().message && "Charlie" in h.sends.single().message, h.sends.single().message)
    }

    /** Spotify's quota is used up, or the device takes no commands: the stream still hears the song. */
    @Test
    fun aSkipThatSpotifyRefusesIsNotCalledSkipped() = runTest {
        for (refusal in listOf(SpotifyResult.RateLimited(3_600_000, quota = true), SpotifyResult.Failed("HTTP 403"))) {
            val h = harness(playing = true)
            h.rig.player.skipResult = refusal
            h.mod("m1", "!skip")
            awaitUntil("reply") { h.sends.isNotEmpty() }
            assertEquals("Couldn’t skip that song right now.", h.sends.single().message, "$refusal")
            assertEquals(1, h.rig.player.callsTo("skipNext").size)
            h.rig.controller.stop()
        }
    }

    /** Spotify gives such an item no name, but the app's own Next button skips it too. */
    @Test
    fun aLocalFileOrAPodcastCanBeSkippedAndIsNotCalledNothing() = runTest {
        val h = harness()
        h.rig.player.currentlyPlayingResult = SpotifyResult.Ok(CurrentlyPlaying(null, 10_000, true, 200_000, "spotify:local:mine"))
        h.rig.controller.start()
        settle()
        h.message("s1", "!song")
        awaitUntil("what plays") { h.sends.size == 1 }
        assertEquals("I can’t see which song is playing right now.", h.sends.last().message)
        h.mod("b1", "!blacklist")
        awaitUntil("nothing to block") { h.sends.size == 2 }
        assertEquals("I can’t see which song is playing right now.", h.sends.last().message)

        h.mod("m1", "!skip")
        awaitUntil("skipped") { h.sends.size == 3 }
        assertEquals("Skipped.", h.sends.last().message)
        assertEquals(1, h.rig.player.callsTo("skipNext").size)
    }

    /** A song came on since the last poll, and Spotify says so: that one is skipped, by its name. */
    @Test
    fun aSkipRightAfterALocalFileNamesTheSongThatPlaysNow() = runTest {
        val h = harness()
        h.rig.player.currentlyPlayingResult = SpotifyResult.Ok(CurrentlyPlaying(null, 10_000, true, 200_000, "spotify:local:mine"))
        h.rig.controller.start()
        settle()
        h.rig.player.plays(h.rig.track(idC, "Charlie"))
        h.mod("m1", "!skip")
        awaitUntil("skipped") { h.sends.size == 1 }
        assertEquals("Skipped: Charlie – Artist Charlie", h.sends.last().message)
    }

    /** Spotify's quota is used up for hours, so the song of the last poll is over: nobody means that one anymore. */
    @Test
    fun aSongThatIsLongOverIsNeitherBlockedNorNamed() = runTest {
        val h = harness(playing = true)
        h.rig.player.currentlyPlayingResult = SpotifyResult.RateLimited(4 * 3_600_000, quota = true)
        testScheduler.advanceTimeBy(3_600_000)
        h.message("a", "!sr ${link(idB)}", viewer = "u1")
        h.message("s1", "!song")
        h.message("q1", "!queue", viewer = "u1")
        h.mod("b1", "!blacklist")
        awaitUntil("four replies") { h.sends.size == 4 }
        assertEquals(
            listOf(
                "Added: Bravo – Artist Bravo at #1", "I can’t see which song is playing right now.",
                "1. Bravo – Artist Bravo; You are at #1", "I can’t see which song is playing right now.",
            ),
            h.sends.map { it.message },
        )
        assertTrue(h.rig.blacklist.blacklist.value.tracks.isEmpty())

        h.mod("m1", "!skip")
        awaitUntil("skipped") { h.sends.size == 5 }
        assertEquals("Skipped.", h.sends.last().message)
        assertEquals(1, h.rig.player.callsTo("skipNext").size)
    }

    /** Spotify gives no answer, but Alpha must be over: what plays now is another song, which somebody may have paid for. */
    @Test
    fun aBlacklistOfASongThatJustEndedNeverSkipsTheNextOne() = runTest {
        val h = harness(playing = true)
        h.rig.player.currentlyPlayingResult = SpotifyResult.RateLimited(4 * 3_600_000, quota = true)
        testScheduler.advanceTimeBy(230_000) // it had 190 s to go
        h.mod("b1", "!blacklist")
        awaitUntil("blocked") { h.sends.size == 1 }
        assertEquals("Blocked: Alpha – Artist Alpha", h.sends.single().message)
        assertEquals(idA, h.rig.blacklist.blacklist.value.tracks.single().track.id)
        assertTrue(h.rig.player.callsTo("skipNext").isEmpty())
    }

    /** The music can play for hours while the login is gone or Spotify's quota is used up. */
    @Test
    fun withoutAnAnswerFromSpotifyChatNeverSaysThatNothingPlays() = runTest {
        for (noAnswer in listOf(SpotifyResult.LoginNeeded, SpotifyResult.RateLimited(4 * 3_600_000, quota = true), SpotifyResult.Failed("timeout"))) {
            val h = harness()
            h.rig.player.currentlyPlayingResult = noAnswer
            h.rig.controller.start()
            settle()
            h.message("s1", "!song")
            awaitUntil("what plays") { h.sends.size == 1 }
            h.mod("b1", "!blacklist")
            awaitUntil("nothing to block") { h.sends.size == 2 }
            h.rig.player.skipResult = SpotifyResult.Failed("HTTP 503")
            h.mod("m1", "!skip")
            awaitUntil("not skipped") { h.sends.size == 3 }
            h.rig.player.skipResult = SpotifyResult.Ok(Unit)
            h.mod("m2", "!skip")
            awaitUntil("skipped") { h.sends.size == 4 }
            assertEquals(
                listOf(
                    "I can’t see which song is playing right now.", "I can’t see which song is playing right now.",
                    "Couldn’t skip that song right now.", "Skipped.",
                ),
                h.sends.map { it.message },
                "$noAnswer",
            )
            h.rig.controller.stop()
        }
    }

    @Test
    fun nothingPlaysUntilSpotifyGivesNoAnswerAnymore() = runTest {
        val h = harness()
        h.rig.controller.start()
        settle()
        h.message("s1", "!song")
        awaitUntil("nothing") { h.sends.size == 1 }
        h.rig.player.currentlyPlayingResult = SpotifyResult.Failed("timeout")
        testScheduler.advanceTimeBy(60_000)
        h.message("s2", "!song")
        awaitUntil("unknown") { h.sends.size == 2 }
        h.rig.player.currentlyPlayingResult = SpotifyResult.Ok(null)
        testScheduler.advanceTimeBy(60_000)
        h.message("s3", "!song")
        awaitUntil("nothing again") { h.sends.size == 3 }
        assertEquals(
            listOf("Nothing is playing.", "I can’t see which song is playing right now.", "Nothing is playing."),
            h.sends.map { it.message },
        )
    }

    @Test
    fun aSkipWhenTheMusicJustStoppedSaysNothingPlays() = runTest {
        val h = harness(playing = true)
        h.rig.player.currentlyPlayingResult = SpotifyResult.Ok(null) // no poll has seen it yet
        h.message("m1", "!skip", viewer = "mod1", badges = setOf("moderator"))

        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertTrue("nothing" in h.sends.single().message.lowercase(), h.sends.single().message)
        assertTrue(h.rig.player.callsTo("skipNext").isEmpty())
    }

    @Test
    fun broadcasterCanSkipAndNothingPlayingSaysSo() = runTest {
        val h = harness(playing = false)
        h.message("m1", "!skip", viewer = "streamer", badges = setOf("broadcaster"))

        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertTrue("nothing" in h.sends.single().message.lowercase(), h.sends.single().message)
        assertTrue(h.rig.player.callsTo("skipNext").isEmpty())
    }

    @Test
    fun leadModeratorCanRemovePositionTwo() = runTest {
        val h = harness()
        h.message("a", "!sr ${link(idA)}", viewer = "u1")
        h.message("b", "!sr ${link(idB)}", viewer = "u2")
        h.message("c", "!sr ${link(idC)}", viewer = "u3")
        awaitUntil("three replies") { h.sends.size == 3 }

        h.message("r1", "!remove 2", viewer = "mod1", badges = setOf("lead_moderator"))
        awaitUntil("remove reply") { h.sends.size == 4 }
        assertEquals(listOf("Alpha", "Charlie"), h.rig.queued.map { it.track.name })
        assertEquals("r1", h.sends.last().replyTo)
        assertTrue("Bravo" in h.sends.last().message, h.sends.last().message)
    }

    @Test
    fun viewerCannotRemove() = runTest {
        val h = harness()
        h.message("a", "!sr ${link(idA)}", viewer = "u1")
        awaitUntil("reply") { h.sends.size == 1 }

        h.message("r1", "!remove 1", viewer = "u1", badges = setOf("vip"))
        h.message("probe", "!song", viewer = "u2")
        awaitUntil("probe reply") { h.sends.size == 2 }
        settle()
        assertEquals(listOf("a", "probe"), h.sends.map { it.replyTo })
        assertEquals(1, h.rig.queued.size)
    }

    @Test
    fun removeInvalidPositionReplies() = runTest {
        val h = harness()
        h.message("a", "!sr ${link(idA)}", viewer = "u1")
        awaitUntil("reply") { h.sends.size == 1 }

        h.message("r1", "!remove 5", viewer = "mod1", badges = setOf("moderator"))
        h.message("r2", "!remove", viewer = "mod1", badges = setOf("moderator"))
        h.message("r3", "!remove 0", viewer = "mod1", badges = setOf("moderator"))
        awaitUntil("three replies") { h.sends.size == 4 }
        assertEquals(listOf("r1", "r2", "r3"), h.sends.drop(1).map { it.replyTo })
        assertTrue("No position 5" in h.sends[1].message, h.sends[1].message)
        assertEquals("Usage: !remove <position>", h.sends[2].message, "without a number: how to use it, not a literal n")
        assertTrue("No position 0" in h.sends[3].message, h.sends[3].message)
        assertEquals(listOf("Alpha"), h.rig.queued.map { it.track.name })
    }

    @Test
    fun removeUsageNamesTheConfiguredCommandInTheAppLanguage() = runTest {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        val h = harness()
        h.rig.settings.setForTest { s -> s.copy(twitch = s.twitch.copy(commands = s.twitch.commands.copy(remove = "weg"))) }

        h.message("r1", "!weg", viewer = "mod1", badges = setOf("moderator"))
        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertEquals("Gebruik: !weg <positie>", h.sends.single().message)
        assertEquals("r1", h.sends.single().replyTo)
    }

    @Test
    fun blacklistBlocksCurrentTrackByModAndSkips() = runTest {
        val h = harness(playing = true)
        h.message("m1", "!blacklist", viewer = "mod1", badges = setOf("moderator"))

        awaitUntil("reply") { h.sends.isNotEmpty() }
        val blocked = h.rig.blacklist.blacklist.value.tracks.single()
        assertEquals(idA, blocked.track.id)
        assertEquals("login_mod1", blocked.by)
        assertEquals(1, h.rig.player.callsTo("skipNext").size)
        assertEquals("m1", h.sends.single().replyTo)
        assertTrue("Alpha" in h.sends.single().message, h.sends.single().message)
    }

    @Test
    fun aBlacklistWhoseFileCannotBeWrittenStillBlocksAndSkips() = runTest {
        val h = harness(playing = true)
        java.nio.file.Files.createDirectory(dir.resolve("blacklist.json.tmp")) // the blacklist cannot be written yet
        h.message("m1", "!blacklist", viewer = "mod1", badges = setOf("moderator"))

        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertEquals(idA, h.rig.blacklist.blacklist.value.tracks.single().track.id, "applied at once, saving retried")
        assertEquals(1, h.rig.player.callsTo("skipNext").size)
        assertTrue("Alpha" in h.sends.single().message, h.sends.single().message)
    }

    /** The second moderator meant Alpha too: the song after it is neither blocked nor skipped. */
    @Test
    fun twoModsBlacklistingTheSameSongBlockOnlyThatSong() = runTest {
        val h = harness(playing = true)
        h.message("a", "!sr ${link(idB)}", viewer = "u1")
        awaitUntil("queued") { h.sends.size == 1 }
        h.mod("m1", "!blacklist")
        awaitUntil("blocked") { h.sends.size == 2 }

        h.rig.player.plays(h.rig.track(idB, "Bravo"))
        testScheduler.advanceTimeBy(3_000)
        awaitUntil("Bravo shows") { h.rig.controller.snapshot().nowPlaying?.track?.id == idB }
        h.mod("m2", "!blacklist", moderator = "mod2")
        h.message("probe", "!queue", viewer = "u2")
        awaitUntil("probe reply") { h.sends.any { it.replyTo == "probe" } }
        settle()
        assertEquals(listOf(idA), h.rig.blacklist.blacklist.value.tracks.map { it.track.id })
        assertEquals(1, h.rig.player.callsTo("skipNext").size)
        assertEquals(listOf("a", "m1", "probe"), h.sends.map { it.replyTo })

        testScheduler.advanceTimeBy(2_000)
        h.mod("m3", "!blacklist", moderator = "mod2")
        awaitUntil("meant for Bravo by now") { h.sends.size == 4 }
        assertEquals(listOf(idA, idB), h.rig.blacklist.blacklist.value.tracks.map { it.track.id })
    }

    /** `!blacklist` comes a moment after `!skip`, for the song that is over: silence would look like a block. */
    @Test
    fun aBlacklistRightAfterAnotherSkipSaysThatNothingIsBlocked() = runTest {
        val h = harness(playing = true)
        h.mod("m1", "!skip")
        awaitUntil("skipped") { h.sends.size == 1 }
        h.mod("m2", "!blacklist")
        awaitUntil("not blocked") { h.sends.size == 2 }
        assertEquals("A song was just skipped, so nothing was blocked.", h.sends.last().message)
        assertEquals("m2", h.sends.last().replyTo)
        assertTrue(h.rig.blacklist.blacklist.value.tracks.isEmpty())
        assertEquals(1, h.rig.player.callsTo("skipNext").size)
    }

    @Test
    fun blacklistAPositionBlocksThatSongAndTakesItOut() = runTest {
        val h = harness(playing = true)
        h.message("a", "!sr ${link(idB)}", viewer = "u1")
        h.message("b", "!sr ${link(idC)}", viewer = "u2")
        awaitUntil("two replies") { h.sends.size == 2 }

        h.mod("m1", "!blacklist 2")
        awaitUntil("reply") { h.sends.size == 3 }
        assertEquals("Blocked and removed: Charlie – Artist Charlie", h.sends.last().message)
        assertEquals("m1", h.sends.last().replyTo)
        val blocked = h.rig.blacklist.blacklist.value.tracks.single()
        assertEquals(idC to "login_mod1", blocked.track.id to blocked.by)
        assertEquals(listOf("Bravo"), h.rig.queued.map { it.track.name })
        assertEquals(RejectReason.TrackBlocked, h.rig.rejectedEntries.single().reason, "the streamer can still add it")
        assertTrue(h.rig.player.callsTo("skipNext").isEmpty(), "what plays goes on")

        h.mod("m2", "!blacklist 2")
        awaitUntil("no such position") { h.sends.size == 4 }
        assertEquals("No position 2.", h.sends.last().message)
        assertEquals(1, h.rig.blacklist.blacklist.value.tracks.size)
    }

    /** The rules leave the streamer's own songs alone, but a moderator points at this one. */
    @Test
    fun blacklistAPositionAlsoTakesOutAnOwnAdd() = runTest {
        val h = harness()
        val own = Request("own", h.rig.track(idB, "Bravo"), Requester("Streamer"), RequestSource.MANUAL, null, 0)
        h.rig.intake.addOwn(own)
        awaitUntil("queued") { h.rig.queued.isNotEmpty() }

        h.mod("m1", "!blacklist #1")
        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertEquals("Blocked and removed: Bravo – Artist Bravo", h.sends.single().message)
        assertTrue(h.rig.queued.isEmpty())
    }

    @Test
    fun blacklistAViewerBlocksThemAndTheirRequests() = runTest {
        val h = harness(playing = true)
        h.rig.twitch.users["troll"] = "u1" to "TrOll"
        h.message("a", "!sr ${link(idB)}", viewer = "u1")
        h.message("b", "!sr ${link(idC)}", viewer = "u2")
        awaitUntil("two replies") { h.sends.size == 2 }

        h.mod("m1", "!blacklist @TrOll")
        awaitUntil("reply") { h.sends.size == 3 }
        assertEquals("Blocked: TrOll can’t request songs anymore.", h.sends.last().message)
        val blocked = h.rig.blacklist.blacklist.value.viewers.single()
        assertEquals(Triple("u1", "troll", "login_mod1"), Triple(blocked.twitchUserId, blocked.login, blocked.by))
        assertEquals(listOf("Charlie"), h.rig.queued.map { it.track.name })
        assertTrue(h.rig.blacklist.blacklist.value.tracks.isEmpty())
        assertTrue(h.rig.player.callsTo("skipNext").isEmpty())
    }

    @Test
    fun theBroadcasterCannotBeBlacklisted() = runTest {
        val h = harness()
        h.rig.twitch.users["streamer"] = RecordingTwitchApi.BROADCASTER_ID to "Streamer"
        h.mod("m1", "!blacklist @streamer")

        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertEquals("The streamer can’t be blocked.", h.sends.single().message)
        assertTrue(h.rig.blacklist.blacklist.value.viewers.isEmpty())
    }

    @Test
    fun aViewerTwitchDoesNotKnowOrCannotLookUpIsNotBlacklisted() = runTest {
        val h = harness()
        h.mod("m1", "!blacklist @nobody")
        awaitUntil("not found") { h.sends.size == 1 }
        assertEquals("There’s no viewer named nobody.", h.sends.last().message)

        h.mod("m2", "!blacklist @no-login")
        awaitUntil("no login") { h.sends.size == 2 }
        assertEquals("There’s no viewer named no-login.", h.sends.last().message)

        h.rig.twitch.usersStatus = 503
        h.mod("m3", "!blacklist @nobody")
        awaitUntil("no answer") { h.sends.size == 3 }
        assertEquals("Couldn’t block that viewer right now. Try again in a moment.", h.sends.last().message)
        assertTrue(h.rig.blacklist.blacklist.value.viewers.isEmpty())
    }

    @Test
    fun blacklistWithOtherTextBlocksNothingAndExplainsTheCommand() = runTest {
        val h = harness(playing = true)
        h.message("a", "!sr ${link(idB)}", viewer = "u1")
        awaitUntil("queued") { h.sends.size == 1 }
        for ((i, text) in listOf("this song", "1 more time", "viewer").withIndex()) {
            h.mod("m$i", "!blacklist $text")
            awaitUntil("usage for $text") { h.sends.size == i + 2 }
            assertEquals(
                "Usage: !blacklist for the song that plays now, !blacklist <position> or !blacklist @viewer",
                h.sends.last().message,
            )
        }
        assertEquals(Blacklist(), h.rig.blacklist.blacklist.value)
        assertEquals(listOf("Bravo"), h.rig.queued.map { it.track.name })
        assertTrue(h.rig.player.callsTo("skipNext").isEmpty())
    }

    @Test
    fun viewerCannotBlacklist() = runTest {
        val h = harness(playing = true)
        h.rig.twitch.users["troll"] = "u9" to "Troll"
        h.message("a", "!sr ${link(idB)}", viewer = "u1")
        awaitUntil("queued") { h.sends.size == 1 }
        for (text in listOf("!blacklist", "!blacklist 1", "!blacklist @troll", "!blacklist what")) {
            h.message(text, text, viewer = "u1", badges = setOf("vip", "subscriber"))
        }
        h.message("probe", "!song", viewer = "u2")
        awaitUntil("probe reply") { h.sends.size == 2 }
        settle()
        assertEquals(listOf("a", "probe"), h.sends.map { it.replyTo })
        assertEquals(Blacklist(), h.rig.blacklist.blacklist.value)
    }

    @Test
    fun blacklistWithNothingPlayingSaysSo() = runTest {
        val h = harness(playing = false)
        h.message("m1", "!blacklist", viewer = "mod1", badges = setOf("moderator"))

        awaitUntil("reply") { h.sends.isNotEmpty() }
        assertTrue("nothing" in h.sends.single().message.lowercase(), h.sends.single().message)
        assertTrue(h.rig.blacklist.blacklist.value.tracks.isEmpty())
        assertTrue(h.rig.player.callsTo("skipNext").isEmpty())
    }
}
