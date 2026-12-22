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
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.queue.PersistedPlayback
import nl.diments.requestify.core.queue.QueueStore
import nl.diments.requestify.core.settings.setForTest
import nl.diments.requestify.core.spotify.RecentTrack
import nl.diments.requestify.core.spotify.SpotifyResult
import nl.diments.requestify.core.storage.JsonFileStore

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class SongStartPingTest {
    private lateinit var dir: Path
    private lateinit var savedLocale: Locale

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("requestify-ping")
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

    private fun TwitchTestRig.request(id: String, trackId: String, name: String, requester: Requester = Requester("Kim", "kim", "u1")) =
        Request(id, track(trackId, name), requester, RequestSource.CHAT, payment = null, createdAtEpochMs = 0)

    /** The rig with the request of each of [requests] made at 0 and with Spotify already, as it is [waitedMs] later. */
    private fun TestScope.rig(waitedMs: Long = 300_000, on: Boolean = true, saved: TwitchTestRig.() -> PersistedPlayback): TwitchTestRig {
        val rig = TwitchTestRig(this, dir)
        QueueStore(JsonFileStore(dir.resolve("queue.json"), PersistedPlayback.serializer()) { PersistedPlayback() }).save(rig.saved())
        rig.settings.setForTest { it.copy(twitch = it.twitch.copy(songStartPing = on)) }
        advanceTimeBy(waitedMs)
        rig.sender.start()
        return rig
    }

    private fun TestScope.ping(rig: TwitchTestRig) =
        SongStartPing(rig.controller, rig.settings, rig.replies, rig.sender, backgroundScope) { testScheduler.currentTime }

    /** [handedOver] is with Spotify and starts to play. */
    private fun TestScope.startPlaying(rig: TwitchTestRig, handedOver: Request) {
        rig.player.plays(handedOver.track)
        rig.controller.start()
        awaitUntil("playing") { rig.controller.snapshot().playing?.id == handedOver.id }
        settle()
    }

    @Test
    fun aViewerWhoWaitedFiveMinutesHearsOnceThatTheirSongStarts() = runTest {
        val rig = rig { PersistedPlayback(handedOver = request("r1", idA, "Alpha")) }
        ping(rig).start()
        startPlaying(rig, rig.request("r1", idA, "Alpha"))

        awaitUntil("ping") { rig.twitch.sends.isNotEmpty() }
        repeat(5) { advanceTimeBy(10_000); settle() } // still playing, polled again and again
        val sent = rig.twitch.sends.single()
        assertEquals("@Kim your song is playing now: Alpha – Artist Alpha", sent.message)
        assertEquals(null, sent.replyTo)
    }

    @Test
    fun nothingIsSaidWhenItIsOffOrTheViewerJustAskedOrIsNotKnownOnTwitch() = runTest {
        val r1 = TwitchTestRig(this, dir).request("r1", idA, "Alpha")
        for ((name, start) in listOf<Pair<String, () -> TwitchTestRig>>(
            "off" to { rig(on = false) { PersistedPlayback(handedOver = r1) } },
            "just asked" to { rig { PersistedPlayback(handedOver = r1.copy(createdAtEpochMs = testScheduler.currentTime + 1)) } },
            "no Twitch id" to { rig { PersistedPlayback(handedOver = r1.copy(requester = Requester("Jan"))) } },
        )) {
            val rig = start()
            ping(rig).start()
            startPlaying(rig, r1)
            assertTrue(rig.twitch.sends.isEmpty(), "$name: ${rig.twitch.sends}")
            rig.controller.stop()
        }
    }

    /** Spotify's recently played shows that it played: too late to tell anyone. */
    @Test
    fun aSongThatPlayedWhileTheAppWasClosedIsNotAnnounced() = runTest {
        val rig = rig { PersistedPlayback(handedOver = request("r1", idA, "Alpha"), handedOverAtEpochMs = 1_000) }
        rig.player.plays(rig.track(idB, "Bravo"))
        rig.player.recentSinceResult = SpotifyResult.Ok(listOf(RecentTrack(rig.track(idA, "Alpha"), 60_000)))
        ping(rig).start()
        rig.controller.start()

        awaitUntil("in history") { rig.controller.history.value.any { it.request.id == "r1" } }
        settle()
        assertTrue(rig.twitch.sends.isEmpty(), "${rig.twitch.sends}")
    }

    /** `!skip` finds that the request just started, and skips it: "your song is playing now" would be wrong. */
    @Test
    fun aSongThatIsSkippedAsItStartsIsNotAnnounced() = runTest {
        val rig = rig { PersistedPlayback(handedOver = request("r1", idA, "Alpha")) }
        rig.player.plays(rig.track(idB, "Bravo"), progressMs = 100_000)
        rig.player.userQueueResult = SpotifyResult.Ok(listOf(idA))
        rig.controller.start()
        awaitUntil("Bravo plays") { rig.controller.snapshot().nowPlaying?.track?.id == idB }
        ping(rig).start()

        rig.player.plays(rig.track(idA, "Alpha")) // since the last poll
        rig.controller.skipFromChat()
        rig.player.plays(rig.track(idB, "Bravo"))
        repeat(3) { advanceTimeBy(3_000); settle() }
        assertEquals(1, rig.player.callsTo("skipNext").size)
        assertTrue(rig.controller.history.value.any { it.request.id == "r1" })
        assertTrue(rig.twitch.sends.isEmpty(), "${rig.twitch.sends}")
    }

    /** Spotify took the song, but the streamer has the music paused. */
    @Test
    fun aSongThatIsPausedAsItStartsIsNotAnnounced() = runTest {
        val rig = rig { PersistedPlayback(handedOver = request("r1", idA, "Alpha")) }
        ping(rig).start()
        rig.player.plays(rig.track(idA, "Alpha"), isPlaying = false)
        rig.controller.start()
        awaitUntil("there") { rig.controller.snapshot().playing?.id == "r1" }
        settle()
        assertTrue(rig.twitch.sends.isEmpty(), "${rig.twitch.sends}")
    }

    @Test
    fun itIsSilentWithoutTwitch() = runTest {
        val rig = rig { PersistedPlayback(handedOver = request("r1", idA, "Alpha")) }
        val ping = ping(rig)
        ping.start()
        ping.stop()
        startPlaying(rig, rig.request("r1", idA, "Alpha"))
        ping.start() // connected again
        settle()
        assertTrue(rig.twitch.sends.isEmpty(), "${rig.twitch.sends}")
    }
}
