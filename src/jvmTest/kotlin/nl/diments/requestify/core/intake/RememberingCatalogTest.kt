package nl.diments.requestify.core.intake

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.spotify.SpotifyResult

class RememberingCatalogTest {
    private var now = 0L
    private val spotify = FakeSpotifyCatalog()
    private val catalog = RememberingCatalog(spotify) { now }

    private fun track(id: String, playable: Boolean = true) =
        Track(id, "spotify:track:$id", "Song $id", listOf("Artist"), 200_000, false, null, isPlayable = playable)

    private val halfAnHour = 30 * 60_000L

    @Test
    fun aTrackIsLookedUpOnceInHalfAnHour() = runTest {
        spotify.tracks["a"] = track("a")
        assertEquals(SpotifyResult.Ok(track("a")), catalog.track("a"))
        now = halfAnHour - 1
        assertEquals(SpotifyResult.Ok(track("a")), catalog.track("a"))
        assertEquals(listOf("track:a"), spotify.calls)

        spotify.tracks["a"] = track("a", playable = false)
        now = halfAnHour
        assertEquals(SpotifyResult.Ok(track("a", playable = false)), catalog.track("a"), "half an hour old: asked again")
        assertEquals(2, spotify.calls.size)
    }

    @Test
    fun aSearchIsRememberedHoweverItIsTyped() = runTest {
        spotify.searchResult = SpotifyResult.Ok(listOf(track("a"), track("b")))
        catalog.searchTracks("Never  Gonna ", 5)
        spotify.searchResult = SpotifyResult.Ok(emptyList())

        assertEquals(SpotifyResult.Ok(listOf(track("a"), track("b"))), catalog.searchTracks("never gonna", 5))
        assertEquals(listOf("search:Never  Gonna :5"), spotify.calls)
        catalog.searchTracks("never gonna give", 5)
        catalog.searchTracks("never gonna", 1)
        assertEquals(3, spotify.calls.size, "another search or limit is another answer")
    }

    @Test
    fun failuresAndEmptyAnswersAreNotRemembered() = runTest {
        spotify.failure = SpotifyResult.Failed("boom")
        assertEquals(SpotifyResult.Failed("boom"), catalog.track("a"))
        catalog.searchTracks("song", 5)
        spotify.failure = null
        assertEquals(SpotifyResult.NotFound, catalog.track("a"))
        assertEquals(SpotifyResult.Ok(emptyList()), catalog.searchTracks("song", 5))
        spotify.tracks["a"] = track("a", playable = false)
        catalog.track("a")

        spotify.tracks["a"] = track("a")
        spotify.searchResult = SpotifyResult.Ok(listOf(track("a")))
        assertEquals(SpotifyResult.Ok(track("a")), catalog.track("a"))
        assertEquals(SpotifyResult.Ok(listOf(track("a"))), catalog.searchTracks("song", 5))
    }

    /** 200 at most; what was not asked for longest goes first. */
    @Test
    fun theMemoryIsBounded() = runTest {
        for (i in 1..200) {
            spotify.tracks["t$i"] = track("t$i")
            catalog.track("t$i")
        }
        catalog.track("t1") // asked for again, so t2 is the oldest now
        spotify.tracks["new"] = track("new")
        catalog.track("new")
        spotify.calls.clear()

        catalog.track("t1")
        catalog.track("t3")
        catalog.track("new")
        assertEquals(emptyList(), spotify.calls)
        catalog.track("t2")
        assertEquals(listOf("track:t2"), spotify.calls)
    }

    @Test
    fun aClockThatWasSetBackAsksAgain() = runTest {
        now = 1_000_000
        spotify.tracks["a"] = track("a")
        catalog.track("a")
        now = 0
        catalog.track("a")
        assertEquals(2, spotify.calls.size)
    }
}
