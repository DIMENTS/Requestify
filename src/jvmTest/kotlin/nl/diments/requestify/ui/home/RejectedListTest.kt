package nl.diments.requestify.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import nl.diments.requestify.core.intake.AddAnywayLookup
import nl.diments.requestify.core.intake.RejectedEntry
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.ui.theme.BrandSeed
import nl.diments.requestify.ui.theme.RequestifyTheme

@OptIn(ExperimentalTestApi::class)
class RejectedListTest {
    private val originalLocale = Locale.getDefault()

    @BeforeTest fun useEnglish() = Locale.setDefault(Locale.ENGLISH)
    @AfterTest fun restoreLocale() = Locale.setDefault(originalLocale)

    private val echoes = Track("t1", "spotify:track:t1", "Echoes", listOf("Pink Floyd"), 1_380_000, false, null)
    private val bigcheer = Requester("BigCheer", "bigcheer", "7")
    private val bitsRequest = Request("r1", echoes, bigcheer, RequestSource.BITS, Payment.Bits(500), createdAtEpochMs = 1L)

    private fun entry(
        id: String = "r1",
        request: Request? = bitsRequest,
        reason: RejectReason = RejectReason.TooLong(420_000),
        refunded: Boolean = false,
    ) = RejectedEntry(
        id, request, input = "Pink Floyd - Echoes", requester = bigcheer, source = RequestSource.BITS,
        payment = Payment.Bits(500), reason = reason, atEpochMs = 1L, refunded = refunded,
    )

    @Test
    fun rowShowsReasonAndActions() = runComposeUiTest {
        var added: String? = null
        var dismissed: String? = null
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                RejectedList(listOf(entry(refunded = true)), onAddAnyway = { added = it }, onDismiss = { dismissed = it })
            }
        }
        onNodeWithText("Echoes").assertIsDisplayed()
        onNodeWithText("Pink Floyd").assertIsDisplayed()
        onNodeWithText("500 Bits").assertIsDisplayed()
        onNodeWithText("BigCheer").assertIsDisplayed()
        onNodeWithText("Longer than 7:00 · points refunded").assertIsDisplayed()

        onNodeWithContentDescription("Add anyway").performClick()
        assertEquals("r1", added)
        onNodeWithContentDescription("Dismiss").performClick()
        assertEquals("r1", dismissed)
    }

    @Test
    fun donationReasonsHaveText() = runComposeUiTest {
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                RejectedList(
                    listOf(
                        entry(id = "d1", reason = RejectReason.BelowMinimumAmount(100, "EUR")),
                        entry(id = "d2", reason = RejectReason.OtherCurrency("USD")),
                    ),
                    onAddAnyway = {},
                    onDismiss = {},
                )
            }
        }
        onNodeWithText("Below the minimum (€1)").assertIsDisplayed()
        onNodeWithText("Other currency (USD)").assertIsDisplayed()
    }

    /** Refused before Spotify was asked for its song: "Add anyway" looks it up, and the row says how that goes. */
    @Test
    fun rowWhoseSongWasNotLookedUpOffersAddAnywayAndSaysHowThatGoes() = runComposeUiTest {
        var lookup by mutableStateOf<AddAnywayLookup?>(null)
        var clicks = 0
        val closed = RejectedEntry("r3", null, "some song", bigcheer, RequestSource.CHAT, null, RejectReason.Closed, 1L, refunded = false)
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                RejectedList(listOf(closed), { clicks++ }, {}, lookups = listOfNotNull(lookup?.let { "r3" to it }).toMap())
            }
        }
        onNodeWithText("some song").assertIsDisplayed()
        onNodeWithText("Requests were closed").assertIsDisplayed()
        onNodeWithContentDescription("Add anyway").performClick()
        assertEquals(1, clicks)

        lookup = AddAnywayLookup.LookingUp
        onNodeWithContentDescription("Looking up the song").assertIsDisplayed()
        onNodeWithContentDescription("Add anyway").assertDoesNotExist()

        lookup = AddAnywayLookup.Failed(RejectReason.SpotifyUnavailable)
        onNodeWithText("Spotify couldn’t be reached").assertIsDisplayed()
        onNodeWithContentDescription("Add anyway").performClick()
        assertEquals(2, clicks, "it can be tried again")

        lookup = AddAnywayLookup.Failed(RejectReason.NoMatch)
        onNodeWithText("No track found").assertIsDisplayed()
        onNodeWithContentDescription("Add anyway").assertDoesNotExist()
        onNodeWithContentDescription("Dismiss").assertIsDisplayed()
    }

    @Test
    fun rowWithoutTrackOffersOnlyDismiss() = runComposeUiTest {
        var dismissed: String? = null
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                RejectedList(
                    listOf(entry(id = "r2", request = null, reason = RejectReason.NoMatch)),
                    onAddAnyway = {},
                    onDismiss = { dismissed = it },
                )
            }
        }
        onNodeWithText("Pink Floyd - Echoes").assertIsDisplayed()
        onNodeWithText("No track found").assertIsDisplayed()
        onNodeWithContentDescription("Add anyway").assertDoesNotExist()
        onNodeWithContentDescription("Dismiss").performClick()
        assertEquals("r2", dismissed)
    }

    @Test
    fun emptyStateSaysNothingWasRejected() = runComposeUiTest {
        setContent { RequestifyTheme(BrandSeed, dark = true) { RejectedList(emptyList(), {}, {}) } }
        onNodeWithText("Nothing has been rejected.").assertIsDisplayed()
    }

    @Test
    fun aLongDonorNameLeavesTheTitleAndTheButtonsTheirRoom() = runDesktopComposeUiTest(width = 600, height = 500) {
        val donor = "A donor who typed a whole sentence where the name goes, because the form lets them do exactly that"
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                RejectedList(listOf(entry().copy(requester = Requester(donor))), onAddAnyway = {}, onDismiss = {})
            }
        }
        val name = onNodeWithText(donor).getBoundsInRoot()
        assertTrue(name.right - name.left <= RequesterMaxWidth, "the name takes ${name.right - name.left}")
        val title = onNodeWithText("Echoes").getBoundsInRoot()
        assertTrue(title.right <= name.left && title.right - title.left > 40.dp, "the title gets ${title.right - title.left}")
        for (button in listOf("Add anyway", "Dismiss")) {
            val bounds = onNodeWithContentDescription(button).getBoundsInRoot()
            assertTrue(bounds.right <= 600.dp && bounds.right - bounds.left >= 40.dp, "$button is at $bounds")
        }
    }

    @Test
    fun aNewRejectionShowsAtTheTopOfAFullList() = runDesktopComposeUiTest(width = 800, height = 500) {
        fun numbered(n: Int) = entry(id = "e$n", request = bitsRequest.copy(id = "e$n", track = echoes.copy(id = "t$n", name = "Song $n")))
        val entries = (20 downTo 1).map(::numbered)
        var shown by mutableStateOf(entries)
        setContent { RequestifyTheme(BrandSeed, dark = true) { RejectedList(shown, onAddAnyway = {}, onDismiss = {}) } }
        waitForIdle()

        shown = listOf(numbered(21)) + entries
        waitForIdle()
        onNodeWithText("Song 21").assertIsDisplayed()
    }

    @Test
    fun everyReasonHasAText() = runComposeUiTest {
        val reasons = listOf(
            RejectReason.NotATrack("album") to "Only tracks can be requested",
            RejectReason.NotATrack(RejectReason.NotATrack.OTHER_LINK) to "Not a Spotify link",
            RejectReason.NoMatch to "No track found",
            RejectReason.Unplayable to "Spotify can’t play this for you",
            RejectReason.SpotifyUnavailable to "Spotify couldn’t be reached",
            RejectReason.ViewerBlocked to "On the blacklist",
            RejectReason.TrackBlocked to "On the blacklist",
            RejectReason.ArtistBlocked to "On the blacklist",
            RejectReason.Explicit to "Explicit tracks are blocked",
            RejectReason.TooShort(30_000) to "Shorter than 0:30",
            RejectReason.TooLong(420_000) to "Longer than 7:00",
            RejectReason.Closed to "Requests were closed",
            RejectReason.QueueFull(25) to "The queue is full (25)",
            RejectReason.ViewerLimit(1) to "Already 1 request in the queue",
            RejectReason.ViewerLimit(2) to "Already 2 requests in the queue",
            RejectReason.Cooldown(95_000) to "On cooldown, 1:35 left",
            RejectReason.Cooldown(60_000, heldBack = true) to "Too many failed requests, wait a minute",
            RejectReason.Duplicate to "Already queued or played recently",
            RejectReason.BelowMinimum(100) to "Below the minimum (100 Bits)",
            RejectReason.ShortLinkUnresolved to "Use the open.spotify.com link",
        )
        val shown = mutableListOf<String>()
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                reasons.forEach { (reason, _) -> shown += reason.text() }
            }
        }
        assertEquals(reasons.map { it.second }, shown)
    }
}
