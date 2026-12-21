package nl.diments.requestify.core.overlay

import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.NowPlayingKind
import nl.diments.requestify.core.settings.OverlayLayout
import nl.diments.requestify.core.settings.OverlaySettings
import nl.diments.requestify.core.settings.OverlayVisibility
import nl.diments.requestify.core.storage.AppJson

/** What the overlay's page shows, for everything that can play and wait. */
class OverlayStateTest {
    private val originalLocale = Locale.getDefault()

    @BeforeTest fun setUp() = Locale.setDefault(Locale.US)

    @AfterTest fun tearDown() = Locale.setDefault(originalLocale)

    private fun state(
        nowPlaying: NowPlaying? = null,
        handedOver: Request? = null,
        queue: List<Request> = emptyList(),
        settings: OverlaySettings = OverlaySettings(enabled = true, showNext = true),
        queuePlays: Boolean = true,
    ) = overlayState(settings, nowPlaying, handedOver, queue, queuePlays, testPalette(), testWords)

    private fun requesterOf(request: Request, settings: OverlaySettings = OverlaySettings()) =
        state(playing(request), settings = settings).song?.requester

    @Test
    fun aViewersSongShowsWhoAskedAndHow() {
        val song = state(playing(testRequest("a", name = "PixelPanda"))).song!!
        assertEquals("Song t-a", song.title)
        assertEquals("Artist A, Artist B", song.artist)
        assertEquals("https://i.scdn.co/image/t-a", song.artUrl)
        assertEquals(200_000, song.durationMs)
        assertEquals(60_000, song.progressMs)
        assertEquals(1_000_000, song.sampledAtEpochMs)
        assertEquals(OverlayRequester("PixelPanda", RequestSource.CHAT, "!sr"), song.requester)
    }

    @Test
    fun theChipSaysHowItWasPaid() {
        assertEquals("500 Bits", requesterOf(testRequest("a", RequestSource.BITS, Payment.Bits(500)))?.chip)
        assertEquals("Channel Points", requesterOf(testRequest("a", RequestSource.CHANNEL_POINTS))?.chip)
        val money = Payment.Money(500, "EUR")
        assertTrue(requesterOf(testRequest("a", RequestSource.STREAMELEMENTS, money))!!.chip!!.startsWith("SE €5"))
        assertTrue(requesterOf(testRequest("a", RequestSource.DONOLINK, money))!!.chip!!.startsWith("DonoLink €5"))
    }

    @Test
    fun ownMusicAndTheStreamersPickHaveNoChip() {
        assertEquals(OverlayRequester("Own music"), state(playing()).song?.requester)
        assertEquals(OverlayRequester("Streamer's pick"), requesterOf(testRequest("a", RequestSource.MANUAL)))
    }

    @Test
    fun anUnknownRequesterClaimsNothing() {
        val song = state(playing(requesterKnown = false)).song!!
        assertNull(song.requester, "neither a viewer nor own music")
    }

    @Test
    fun pausedShowsNothing() = assertNull(state(playing(testRequest("a"), isPlaying = false)).song)

    @Test
    fun theLastSongPlayedShowsNothing() {
        assertNull(state(playing(kind = NowPlayingKind.LastPlayed, isPlaying = false)).song)
        assertNull(state(playing(kind = NowPlayingKind.LastPlayed)).song, "whatever else it says")
    }

    @Test
    fun nothingPlayingShowsNothing() = assertNull(state().song)

    @Test
    fun hiddenDonorNamesNeverReachThePage() {
        val money = Payment.Money(500, "EUR")
        val hide = OverlaySettings(enabled = true, showNext = true, hideDonorNames = true)
        val shown = state(
            playing(testRequest("a", RequestSource.DONOLINK, money, name = "SecretOne")),
            handedOver = testRequest("b", RequestSource.STREAMELEMENTS, money, name = "SecretTwo"),
            queue = listOf(testRequest("c", RequestSource.BITS, Payment.Bits(100), name = "PixelPanda"), testRequest("d", name = "nachtuil")),
            settings = hide,
        )
        assertEquals("Anonymous", shown.song?.requester?.name)
        assertEquals(listOf("Anonymous", "PixelPanda", "nachtuil"), shown.next.map { it.requester?.name }, "a name on Twitch is no donor's")
        val json = AppJson.instance.encodeToString(OverlayState.serializer(), shown)
        assertFalse("secret" in json.lowercase(), json)
    }

    @Test
    fun nextIsWhatSpotifyHasThenTheQueueAndNobodyIsLeftOut() {
        val shown = state(
            playing(testRequest("a")),
            handedOver = testRequest("b", RequestSource.BITS, Payment.Bits(100)),
            queue = listOf(testRequest("c", RequestSource.MANUAL), testRequest("d")),
        )
        assertEquals(listOf("b", "c", "d"), shown.next.map { it.key })
        assertEquals("Streamer's pick", shown.next[1].requester?.name)
    }

    @Test
    fun nextIsCapped() {
        val shown = state(playing(), queue = List(20) { testRequest("q$it") })
        assertEquals(List(OVERLAY_NEXT_LIMIT) { "q$it" }, shown.next.map { it.key })
    }

    @Test
    fun nextIsEmptyWhenTheStreamerDoesNotWantIt() {
        val shown = state(playing(), testRequest("b"), listOf(testRequest("c")), OverlaySettings(enabled = true))
        assertFalse(shown.showNext)
        assertEquals(emptyList(), shown.next)
    }

    /** With requests closed the queue waits: only what Spotify already has will play. */
    @Test
    fun whileClosedOnlyTheRequestSpotifyHasIsNext() {
        val shown = state(playing(), testRequest("b"), listOf(testRequest("c")), queuePlays = false)
        assertEquals(listOf("b"), shown.next.map { it.key })
        assertTrue(state(playing(testRequest("a")), queuePlays = false).song != null, "what plays still shows")
    }

    /** The page tells a new song by its key: also a second request for the same track. */
    @Test
    fun everyRequestHasAKeyOfItsOwn() {
        val track = testTrack("same")
        val first = state(playing(testRequest("a"), track)).song!!.key
        assertNotEquals(first, state(playing(testRequest("b"), track)).song!!.key)
        assertEquals(first, state(playing(testRequest("a"), track).copy(progressMs = 90_000)).song!!.key)
    }

    @Test
    fun theStreamersChoicesGoAlong() {
        val shown = state(settings = OverlaySettings(true, OverlayLayout.Large, OverlayVisibility.PerSong, showNext = true))
        val json = AppJson.instance.encodeToString(OverlayState.serializer(), shown)
        assertTrue(""""layout":"large"""" in json, json)
        assertTrue(""""visibility":"per_song"""" in json, json)
        assertTrue(""""showNext":true""" in json, json)
    }

    @Test
    fun aVeryLongNameIsCutOffBeforeItIsSent() {
        val shown = state(playing(testRequest("a", name = "x".repeat(5_000))))
        assertTrue(shown.song!!.requester!!.name.length <= 200)
    }

    @Test
    fun cuttingALongNameNeverSplitsAnEmoji() {
        val name = state(playing(testRequest("a", name = "x" + "\uD83C\uDFB5".repeat(200)))).song!!.requester!!.name
        assertFalse(name.last().isHighSurrogate(), "half an emoji")
    }

    @Test
    fun aRequesterWithoutADisplayNameShowsTheLogin() {
        val request = testRequest("a").let { it.copy(requester = it.requester.copy(displayName = "", login = "pixelpanda")) }
        assertEquals("pixelpanda", requesterOf(request)?.name)
    }

    @Test
    fun theExampleShowsOnlyWhileNothingPlays() {
        val real = state(playing(testRequest("a")))
        assertEquals(real, real.orExample(testWords))
        val example = state().orExample(testWords)
        assertEquals("Example song", example.song?.title)
        assertNull(example.song?.sampledAtEpochMs, "it plays from when the page got it")
        assertEquals(OVERLAY_NEXT_LIMIT, example.next.size)
        assertEquals("500 Bits", example.next[1].requester?.chip)
        assertEquals(emptyList(), state(settings = OverlaySettings(enabled = true)).orExample(testWords).next)
    }
}
