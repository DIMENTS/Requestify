package nl.diments.requestify.ui.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import nl.diments.requestify.core.intake.RejectedEntry
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RejectReason
import nl.diments.requestify.core.model.Request
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.playback.SpotifyHealth
import nl.diments.requestify.core.queue.PlayedEntry
import nl.diments.requestify.ui.common.LocalAnnouncer
import nl.diments.requestify.ui.theme.BrandSeed
import nl.diments.requestify.ui.theme.LocalReducedMotion
import nl.diments.requestify.ui.theme.RequestifyTheme

@OptIn(ExperimentalTestApi::class)
class QueuePaneTest {
    private val originalLocale = Locale.getDefault()

    @BeforeTest fun useEnglish() = Locale.setDefault(Locale.ENGLISH)
    @AfterTest fun restoreLocale() = Locale.setDefault(originalLocale)

    private val blindingLights = Track("t1", "spotify:track:t1", "Blinding Lights", listOf("The Weeknd"), 200_000, false, null)
    private val r1 = Request("r1", blindingLights, Requester("kaasboer"), RequestSource.DONOLINK, Payment.Money(500, "EUR"), createdAtEpochMs = 1L)

    /** [r1] with an id that no [chatRequest] has. */
    private val paid = r1.copy(id = "paid")

    private fun stateWith(queue: List<Request>, upcoming: List<Track> = emptyList()) = HomeUiState(
        queue = queue,
        queueDurationMs = queue.sumOf { it.track.durationMs },
        history = emptyList(),
        nowPlaying = null,
        health = SpotifyHealth.Ok,
        results = emptyList(),
        addMessage = null,
        upcoming = upcoming,
    )

    /** "Song n" (3:20) asked for in chat by "viewern". */
    private fun chatRequest(n: Int): Request {
        val track = Track("t$n", "spotify:track:t$n", "Song $n", listOf("Artist"), 200_000, false, null)
        return Request("r$n", track, Requester("viewer$n"), RequestSource.CHAT, null, createdAtEpochMs = n.toLong())
    }

    /** What Spotify itself plays after the requests: "Spotify n" by "Band n", 3:01, 3:02, … long. */
    private fun spotifyTracks(count: Int) = (1..count).map {
        Track("s$it", "spotify:track:s$it", "Spotify $it", listOf("Band $it"), 180_000L + it * 1_000L, false, null)
    }

    @Composable
    private fun Pane(
        state: HomeUiState,
        onRemove: (String) -> Unit = {},
        onBlock: (Request, BlockTarget) -> Unit = { _, _ -> },
        onPlayAgain: (Request) -> Unit = {},
        onUndo: (Undo) -> Unit = {},
        onUndoClose: (Undo) -> Unit = {},
        onUndoHeld: (Boolean) -> Unit = {},
        onDismiss: (String) -> Unit = {},
        onMove: (String, Int) -> Unit = { _, _ -> },
    ) {
        RequestifyTheme(BrandSeed, dark = true) {
            QueuePane(
                onPlayAgain = onPlayAgain,
                onUndo = onUndo,
                onUndoClose = onUndoClose,
                onUndoHeld = onUndoHeld,
                state = state,
                onAddInput = {},
                onAddSubmit = { false },
                onAddTrack = {},
                onRemove = onRemove,
                onBlock = onBlock,
                onAddAnyway = {},
                onDismiss = onDismiss,
                onMove = onMove,
            )
        }
    }

    private fun ComposeUiTest.top(text: String) = onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top

    /** Presses at [start], moves to [end] in small steps like a real mouse, and lets go. */
    private fun ComposeUiTest.drag(start: Offset, end: Offset) {
        val step = (end - start) / 20f
        onRoot().performMouseInput {
            moveTo(start)
            press()
        }
        repeat(20) {
            onRoot().performMouseInput { moveBy(step) }
            mainClock.advanceTimeBy(16)
        }
        onRoot().performMouseInput { release() }
        waitForIdle()
    }

    @Test
    fun rowShowsTheRequestAndRemovesItFromTheMenu() = runComposeUiTest {
        var removed: String? = null
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                QueuePane(
                    state = stateWith(listOf(r1)),
                    onAddInput = {},
                    onAddSubmit = { false },
                    onAddTrack = {},
                    onRemove = { removed = it },
                    onBlock = { _, _ -> },
                    onAddAnyway = {},
                    onDismiss = {},
                    onMove = { _, _ -> },
                )
            }
        }
        onNodeWithText("Blinding Lights").assertIsDisplayed()
        onNodeWithText("The Weeknd").assertIsDisplayed()
        onNodeWithText("3:20").assertIsDisplayed()
        onNodeWithText("DonoLink €5").assertIsDisplayed()
        onNodeWithText("kaasboer").assertIsDisplayed()

        onNodeWithContentDescription("Actions for Blinding Lights").performClick()
        onNodeWithText("Remove").performClick()
        assertEquals("r1", removed)
    }

    @Test
    fun spotifysStatusIsLeftToTheTitleBar() = runComposeUiTest {
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                QueuePane(
                    state = stateWith(listOf(r1)),
                    onAddInput = {},
                    onAddSubmit = { false },
                    onAddTrack = {},
                    onRemove = {},
                    onBlock = { _, _ -> },
                    onAddAnyway = {},
                    onDismiss = {},
                    onMove = { _, _ -> },
                )
            }
        }
        onNodeWithText("Queue").assertIsDisplayed()
        onNodeWithText("Spotify connected").assertDoesNotExist()
    }

    @Test
    fun aQueueThatCannotBeReadSaysSo() = runComposeUiTest {
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                QueuePane(
                    state = stateWith(emptyList()).copy(loadFailing = true),
                    onAddInput = {},
                    onAddSubmit = { false },
                    onAddTrack = {},
                    onRemove = {},
                    onBlock = { _, _ -> },
                    onAddAnyway = {},
                    onDismiss = {},
                    onMove = { _, _ -> },
                )
            }
        }
        onNodeWithText("Couldn’t read the saved queue — retrying").assertIsDisplayed()
    }

    @Test
    fun draggedRowIsMovedOnceWhenDropped() = runComposeUiTest {
        val queue = (1..3).map {
            val track = Track("t$it", "spotify:track:t$it", "Song $it", listOf("Artist"), 200_000, false, null)
            Request("r$it", track, Requester("viewer$it"), RequestSource.CHAT, payment = null, createdAtEpochMs = it.toLong())
        }
        val moves = mutableListOf<Pair<String, Int>>()
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                QueuePane(
                    state = stateWith(queue),
                    onAddInput = {},
                    onAddSubmit = { false },
                    onAddTrack = {},
                    onRemove = {},
                    onBlock = { _, _ -> },
                    onAddAnyway = {},
                    onDismiss = {},
                    onMove = { id, to -> moves += id to to },
                )
            }
        }
        // Drag the third row's handle up past the first row, in small steps like a real mouse.
        val handles = onAllNodesWithContentDescription("Drag to reorder")
        val start = handles[2].fetchSemanticsNode().boundsInRoot.center
        val firstRow = handles[0].fetchSemanticsNode().boundsInRoot.center
        val step = Offset(0f, (firstRow.y - start.y - 10f) / 20)

        onRoot().performMouseInput {
            moveTo(start)
            press()
        }
        repeat(20) {
            onRoot().performMouseInput { moveBy(step) }
            mainClock.advanceTimeBy(16)
        }
        assertTrue(moves.isEmpty(), "the move is committed on drop, not while dragging")
        onRoot().performMouseInput { release() }
        assertEquals(listOf("r3" to 0), moves)
    }

    @Test
    fun mergedListShowsRequestsThenSpotifyInOrder() = runDesktopComposeUiTest(width = 800, height = 900) {
        setContent { Pane(stateWith(listOf(chatRequest(1), chatRequest(2)), upcoming = spotifyTracks(3))) }

        val order = listOf("Song 1", "Song 2", "Then in Spotify", "Spotify 1", "Spotify 2", "Spotify 3")
        val tops = order.map { top(it) }
        assertTrue(tops.zipWithNext().all { (a, b) -> a < b }, "top to bottom: $order, but the tops are $tops")

        onAllNodesWithText("Your music").assertCountEquals(3)
        onAllNodesWithContentDescription("Actions for", substring = true).assertCountEquals(2)
        onNodeWithContentDescription("Actions for Song 1").assertIsDisplayed()
        onNodeWithContentDescription("Actions for Song 2").assertIsDisplayed()
        onAllNodesWithContentDescription("Drag to reorder").assertCountEquals(2)
        onNodeWithText("Queue · 2").assertIsDisplayed()
        onNodeWithText("Total 6:40").assertIsDisplayed() // the requests' total only
    }

    @Test
    fun spotifyRowsAlignWithRequestRows() = runDesktopComposeUiTest(width = 800, height = 900) {
        setContent { Pane(stateWith(listOf(chatRequest(1)), upcoming = spotifyTracks(1))) }

        val requestTitle = onNodeWithText("Song 1").getBoundsInRoot()
        val spotifyTitle = onNodeWithText("Spotify 1").getBoundsInRoot()
        assertEquals(requestTitle.left, spotifyTitle.left, "titles start at the same x")

        val requestDuration = onNodeWithText("3:20").getBoundsInRoot()
        val spotifyDuration = onNodeWithText("3:01").getBoundsInRoot()
        assertEquals(requestDuration.right, spotifyDuration.right, "durations end at the same x")

        val requestChip = onNodeWithText("Chat").getBoundsInRoot()
        val spotifyChip = onNodeWithText("Your music").getBoundsInRoot()
        assertEquals(requestChip.right, spotifyChip.right, "chips end at the same x")
    }

    @Test
    fun thenInSpotifyHiddenWhenEmpty() = runDesktopComposeUiTest(width = 800, height = 900) {
        var state by mutableStateOf(stateWith(listOf(chatRequest(1)), upcoming = spotifyTracks(2)))
        setContent { Pane(state) }
        onNodeWithText("Then in Spotify").assertIsDisplayed()

        state = stateWith(listOf(chatRequest(1))) // Spotify has nothing lined up
        waitForIdle()
        onNodeWithText("Then in Spotify").assertDoesNotExist()
        onNodeWithText("Spotify 1").assertDoesNotExist()
        onNodeWithText("Your music").assertDoesNotExist()
        onNodeWithText("Song 1").assertIsDisplayed()

        state = stateWith(emptyList())
        waitForIdle()
        onNodeWithText("The queue is empty. New requests show up here.").assertIsDisplayed()
    }

    @Test
    fun anEmptyQueueStillShowsWhatSpotifyPlaysNext() = runDesktopComposeUiTest(width = 800, height = 900) {
        setContent { Pane(stateWith(emptyList(), upcoming = spotifyTracks(2)).copy(handedOver = chatRequest(1))) }

        val order = listOf("Up next in Spotify", "Song 1", "Then in Spotify", "Spotify 1", "Spotify 2")
        val tops = order.map { top(it) }
        assertTrue(tops.zipWithNext().all { (a, b) -> a < b }, "top to bottom: $order, but the tops are $tops")
        onNodeWithText("The queue is empty. New requests show up here.").assertDoesNotExist()
        onNodeWithText(noRequestsYet).assertDoesNotExist() // the handed-over request is one
    }

    @Test
    fun aHandedOverRequestCanBeRemovedOnlyWhileSpotifyDoesNotListIt() = runDesktopComposeUiTest(width = 800, height = 900) {
        val removed = mutableListOf<String>()
        var state by mutableStateOf(stateWith(listOf(chatRequest(2))).copy(handedOver = chatRequest(1)))
        setContent { Pane(state, onRemove = { removed += it }) }
        onNodeWithText("Up next in Spotify").assertIsDisplayed()
        onNodeWithContentDescription("Remove").assertDoesNotExist()
        val title = onNodeWithText("Song 1").getBoundsInRoot()

        state = state.copy(handedOverRemovable = true)
        waitForIdle()
        onNodeWithText("Up next in Spotify").assertDoesNotExist()
        onNodeWithText("Sent to Spotify, not in its list yet").assertIsDisplayed()
        assertEquals(title.left, onNodeWithText("Song 1").getBoundsInRoot().left)
        val button = onNodeWithContentDescription("Remove").getBoundsInRoot()
        assertEquals(onNodeWithContentDescription("Actions for Song 2").getBoundsInRoot().left, button.left, "in one column")
        onNodeWithContentDescription("Remove").performClick()
        assertEquals(listOf("r1"), removed)
    }

    private val noRequestsYet = "No requests yet — new requests show up here"

    @Test
    fun withoutRequestsSpotifysTracksFollowAQuietHint() = runDesktopComposeUiTest(width = 800, height = 900) {
        var state by mutableStateOf(stateWith(emptyList(), upcoming = spotifyTracks(2)))
        setContent { Pane(state) }

        val order = listOf(noRequestsYet, "Then in Spotify", "Spotify 1", "Spotify 2")
        val tops = order.map { top(it) }
        assertTrue(tops.zipWithNext().all { (a, b) -> a < b }, "top to bottom: $order, but the tops are $tops")
        onAllNodesWithText(noRequestsYet).assertCountEquals(1)
        onNodeWithText("The queue is empty. New requests show up here.").assertDoesNotExist()

        state = stateWith(listOf(chatRequest(1)), upcoming = spotifyTracks(2)) // the first request came in
        waitForIdle()
        onNodeWithText(noRequestsYet).assertDoesNotExist()
        onNodeWithText("Song 1").assertIsDisplayed()
    }

    @Test
    fun upcomingRowsAreNotDraggable() = runDesktopComposeUiTest(width = 800, height = 900) {
        val moves = mutableListOf<Pair<String, Int>>()
        val state = stateWith(listOf(chatRequest(1), chatRequest(2)), upcoming = spotifyTracks(3))
        setContent { Pane(state) { id, to -> moves += id to to } }

        // Where a request's drag handle is, but on the last of Spotify's rows; dragged up past every request.
        val handleX = onAllNodesWithContentDescription("Drag to reorder")[0].fetchSemanticsNode().boundsInRoot.center.x
        val start = Offset(handleX, onNodeWithText("Spotify 3").fetchSemanticsNode().boundsInRoot.center.y)
        drag(start, Offset(handleX, top("Song 1") - 10f))

        assertTrue(moves.isEmpty(), "moved: $moves")
        val order = listOf("Song 1", "Song 2", "Then in Spotify", "Spotify 1", "Spotify 2", "Spotify 3")
        assertTrue(order.map { top(it) }.zipWithNext().all { (a, b) -> a < b }, "nothing moved on screen either")
    }

    @Test
    fun aRequestIsNeverDroppedAmongSpotifysTracks() = runDesktopComposeUiTest(width = 800, height = 900) {
        val moves = mutableListOf<Pair<String, Int>>()
        val state = stateWith(listOf(chatRequest(1), chatRequest(2)), upcoming = spotifyTracks(3))
        setContent { Pane(state) { id, to -> moves += id to to } }

        // The first request's handle, dragged down past every one of Spotify's rows.
        val handle = onAllNodesWithContentDescription("Drag to reorder")[0].fetchSemanticsNode().boundsInRoot.center
        val below = onNodeWithText("Spotify 3").fetchSemanticsNode().boundsInRoot.bottom + 10f
        drag(handle, Offset(handle.x, below))

        assertEquals(listOf("r1" to 1), moves, "the last place among the requests, never past them")
    }

    @Test
    fun aRequestThatGoesFirstShowsAtTheTopOfAFullList() = runDesktopComposeUiTest(width = 800, height = 500) {
        val upcoming = spotifyTracks(15) // more rows than the window has room for
        var state by mutableStateOf(stateWith(listOf(chatRequest(1), chatRequest(2)), upcoming))
        setContent { Pane(state) }
        waitForIdle()

        state = stateWith(listOf(paid, chatRequest(1), chatRequest(2)), upcoming) // paid: ahead of the free ones
        waitForIdle()
        onNodeWithText("Blinding Lights").assertIsDisplayed()
        assertTrue(top("Blinding Lights") < top("Song 1"), "the paid request is on top")

        // The request Spotify has goes on top of everything.
        state = stateWith(listOf(paid, chatRequest(1), chatRequest(2)), upcoming).copy(handedOver = chatRequest(3))
        waitForIdle()
        onNodeWithText("Up next in Spotify").assertIsDisplayed()
        assertTrue(top("Up next in Spotify") < top("Blinding Lights"))
    }

    @Test
    fun aListTheStreamerScrolledKeepsItsPlace() = runDesktopComposeUiTest(width = 800, height = 500) {
        val queue = (1..12).map(::chatRequest)
        var state by mutableStateOf(stateWith(queue))
        setContent { Pane(state) }
        onNode(hasScrollToIndexAction()).performScrollToIndex(4)
        val before = top("Song 5")

        state = stateWith(listOf(paid) + queue)
        waitForIdle()
        assertEquals(before, top("Song 5"), "the row the streamer looks at stays where it is")
        onNodeWithText("Blinding Lights").assertDoesNotExist()
    }

    @Test
    fun theSongPlayedLastShowsAtTheTopOfAFullPlayedList() = runDesktopComposeUiTest(width = 800, height = 500) {
        val history = (20 downTo 1).map { PlayedEntry(chatRequest(it), playedAtEpochMs = it.toLong()) }
        var state by mutableStateOf(stateWith(emptyList()).copy(history = history))
        setContent { Pane(state) }
        onNodeWithText("Played").performClick()
        waitForIdle()

        state = state.copy(history = listOf(PlayedEntry(paid, playedAtEpochMs = 21L)) + history)
        waitForIdle()
        onNodeWithText("Blinding Lights").assertIsDisplayed()
        assertTrue(top("Blinding Lights") < top("Song 20"))
    }

    private fun ComposeUiTest.openMenu(song: String) {
        onNodeWithContentDescription("Actions for $song").performClick()
        waitForIdle()
    }

    @Test
    fun aRequestMovesOnePlaceFromItsMenu() = runDesktopComposeUiTest(width = 800, height = 900) {
        val moves = mutableListOf<Pair<String, Int>>()
        val state = stateWith(listOf(chatRequest(1), chatRequest(2), chatRequest(3)), upcoming = spotifyTracks(2))
        setContent { Pane(state) { id, to -> moves += id to to } }

        openMenu("Song 2")
        onNodeWithText("Move up").performClick()
        waitForIdle()
        openMenu("Song 2")
        onNodeWithText("Move down").performClick()
        waitForIdle()
        assertEquals(listOf("r2" to 0, "r2" to 2), moves)

        // At the ends of the queue there is one way to go; Spotify's own tracks below it are no place for a request.
        openMenu("Song 1")
        onNodeWithText("Move up").assertDoesNotExist()
        onNodeWithText("Move down").performClick()
        waitForIdle()
        openMenu("Song 3")
        onNodeWithText("Move down").assertDoesNotExist()
        onNodeWithText("Move up").performClick()
        assertEquals(listOf("r1" to 1, "r3" to 1), moves.drop(2))
    }

    @Test
    fun anyRequestCanPlayNextFromItsMenu() = runDesktopComposeUiTest(width = 800, height = 900) {
        val moves = mutableListOf<Pair<String, Int>>()
        var state by mutableStateOf(stateWith(listOf(paid, chatRequest(1), chatRequest(2), chatRequest(3))))
        setContent { Pane(state) { id, to -> moves += id to to } }

        openMenu("Song 3") // a free one goes before a paid one too: the streamer decides
        onNodeWithText("Play next").performClick()
        waitForIdle()
        assertEquals(listOf("r3" to 0), moves)

        openMenu("Blinding Lights")
        onNodeWithText("Remove").assertIsDisplayed()
        onNodeWithText("Play next").assertDoesNotExist() // it is the next one already
        onNodeWithText("Remove").performClick()
        waitForIdle()

        openMenu("Song 1")
        state = stateWith(listOf(chatRequest(1), chatRequest(2))) // the paid one went to Spotify: Song 1 is first now
        waitForIdle()
        onNodeWithText("Play next").performClick()
        assertEquals(1, moves.size, "nothing left to pass")
    }

    @Test
    fun aPlayedRequestGoesBackInTheQueueFromItsMenu() = runDesktopComposeUiTest(width = 800, height = 900) {
        val again = mutableListOf<Request>()
        setContent {
            Pane(stateWith(emptyList()).copy(history = listOf(PlayedEntry(chatRequest(2), 2L), PlayedEntry(r1, 1L))), onPlayAgain = { again += it })
        }
        onNodeWithText("Played").performClick()
        openMenu("Blinding Lights")
        onNodeWithText("Back in the queue").performClick()
        waitForIdle()
        assertEquals(listOf(r1), again)
        onNodeWithText("Back in the queue").assertDoesNotExist()
    }

    private val snackbar = hasTestTag(UNDO_SNACKBAR_TAG)

    /** A click right after the snackbar came in does nothing: it may be the second one of a double-click. */
    private fun ComposeUiTest.passFirstHalfSecond() {
        mainClock.advanceTimeBy(500)
        waitForIdle()
    }

    /** Moves the pointer to [position] in two steps: a real mouse never gets there in one. */
    private fun ComposeUiTest.pointAt(position: Offset) {
        onRoot().performMouseInput { moveTo(position - Offset(2f, 0f)) }
        onRoot().performMouseInput { moveTo(position) }
        waitForIdle()
    }

    @Test
    fun aRemovalCanBeUndoneFromTheBottomOfTheQueue() = runDesktopComposeUiTest(width = 800, height = 600) {
        val undone = mutableListOf<Undo>()
        val closed = mutableListOf<Undo>()
        val said = mutableListOf<String>()
        var state by mutableStateOf(stateWith((1..20).map(::chatRequest)))
        setContent {
            CompositionLocalProvider(LocalAnnouncer provides { said += it }) {
                Pane(state, onUndo = { undone += it }, onUndoClose = { closed += it })
            }
        }
        onNode(snackbar).assertDoesNotExist()
        val first = Undo("Blinding Lights") {}
        state = state.copy(undo = first)
        waitForIdle()
        onNodeWithText("Removed: Blinding Lights").assertIsDisplayed()
        val pane = onRoot().getBoundsInRoot()
        val bar = onNode(snackbar).getBoundsInRoot()
        assertEquals(16.dp, pane.bottom - bar.bottom, "above the bottom edge")
        passFirstHalfSecond()
        onNodeWithText("Undo").performClick()
        assertEquals(listOf(first), undone)

        val second = Undo("Song 1") {}
        state = state.copy(undo = second) // removed next: it takes the place of the first
        waitForIdle()
        onNodeWithText("Removed: Blinding Lights").assertDoesNotExist()
        passFirstHalfSecond()
        onNodeWithContentDescription("Close").performClick()
        assertEquals(listOf(second), closed)
        assertEquals(listOf("Removed: Blinding Lights", "Removed: Song 1"), said, "a screen reader says each once")

        state = state.copy(undo = null)
        waitForIdle()
        onNode(snackbar).assertDoesNotExist()
    }

    @Test
    fun theOfferToUndoIsHeldWhileThePointerIsOnIt() = runDesktopComposeUiTest(width = 800, height = 600) {
        val held = mutableListOf<Boolean>()
        var state by mutableStateOf(stateWith(listOf(r1)))
        setContent { Pane(state, onUndoHeld = { held += it }) }
        onNodeWithText("Queue").performClick() // it is a mouse that removes it: the focus stays where it is
        state = state.copy(undo = Undo("Song") {})
        waitForIdle()
        assertEquals(false, held.last())
        val center = onNode(snackbar).fetchSemanticsNode().boundsInRoot.center
        pointAt(center)
        assertEquals(true, held.last())
        pointAt(Offset(5f, 5f))
        assertEquals(false, held.last())
        pointAt(center)
        assertEquals(true, held.last())
        state = state.copy(undo = null)
        waitForIdle()
        assertEquals(false, held.last(), "it is gone: nothing is held")
    }

    /** The pane in the smallest window, on Rejected with one row, whose dismiss button is where the snackbar comes in. */
    private fun inTheSmallestWindow(
        events: MutableList<String>,
        held: MutableList<Boolean> = mutableListOf(),
        test: ComposeUiTest.(dismiss: Offset) -> Unit,
    ) = runDesktopComposeUiTest(width = 576, height = 264) {
        val entry = RejectedEntry("r1", r1, "x", r1.requester, r1.source, r1.payment, RejectReason.Duplicate, 1L, refunded = false)
        var state by mutableStateOf(stateWith(emptyList()).copy(rejected = listOf(entry, entry.copy(id = "r2")), rejectedBadge = 2))
        setContent {
            Pane(
                state,
                onDismiss = { id ->
                    events += "dismiss $id"
                    state = state.copy(rejected = state.rejected.filter { it.id != id }, undo = Undo("Blinding Lights") {})
                },
                onUndo = { events += "undo" },
                onUndoClose = { events += "close" },
                onUndoHeld = { held += it },
            )
        }
        onNodeWithText("Rejected", substring = true).performClick()
        waitForIdle()
        val dismiss = onAllNodesWithContentDescription("Dismiss")[0].fetchSemanticsNode().boundsInRoot.center
        test(dismiss)
    }

    @Test
    fun aDoubleClickOnARowLeavesTheOfferToUndo() {
        for (gapMs in listOf(16L, 100L, 200L, 400L)) {
            val events = mutableListOf<String>()
            inTheSmallestWindow(events) { dismiss ->
                mainClock.autoAdvance = false
                onRoot().performMouseInput { click(dismiss) }
                mainClock.advanceTimeBy(gapMs)
                onRoot().performMouseInput { click(dismiss) }
                mainClock.advanceTimeBy(1_000)
                mainClock.autoAdvance = true
                waitForIdle()
                assertEquals(listOf("dismiss r1"), events, "clicked again after $gapMs ms")
                assertTrue(onNode(snackbar).fetchSemanticsNode().boundsInRoot.contains(dismiss), "it is under the pointer")
                onNodeWithText("Undo").performClick()
                assertEquals(listOf("dismiss r1", "undo"), events)
            }
        }
    }

    @Test
    fun aPointerThatRestsWhereTheSnackbarComesInDoesNotHoldIt() {
        val held = mutableListOf<Boolean>()
        inTheSmallestWindow(mutableListOf(), held) { dismiss ->
            onRoot().performMouseInput { click(dismiss) }
            passFirstHalfSecond()
            assertTrue(onNode(snackbar).fetchSemanticsNode().boundsInRoot.contains(dismiss), "it is under the pointer")
            assertEquals(listOf(false), held.distinct(), "it goes after ten seconds, or it would cover the list")

            pointAt(dismiss - Offset(5f, 0f))
            assertEquals(true, held.last(), "now it is pointed at")
        }
    }

    @Test
    fun theOfferToUndoKeepsItsHeightWhenProblemsLeaveTheListNoRoom() {
        fun ComposeUiTest.height() = onNode(snackbar).getBoundsInRoot().let { it.bottom - it.top }
        val undone = mutableListOf<Undo>()
        runDesktopComposeUiTest(width = 576, height = 264) {
            var state by mutableStateOf(stateWith(listOf(r1)).copy(undo = Undo("Song") {}))
            setContent { Pane(state, onUndo = { undone += it }) }
            waitForIdle()
            val height = height()
            state = state.copy(blockFailing = true, loadFailing = true)
            waitForIdle()
            assertEquals(height, height())
            passFirstHalfSecond()
            onNodeWithText("Undo").performClick()
        }
        assertEquals(1, undone.size)
    }

    @Test
    fun afterARemovalWithTheKeyboardUndoHasTheFocus() = runDesktopComposeUiTest(width = 800, height = 600) {
        val undone = mutableListOf<Undo>()
        val held = mutableListOf<Boolean>()
        var state by mutableStateOf(stateWith((1..3).map(::chatRequest)))
        setContent {
            Pane(
                state,
                onRemove = { id -> state = state.copy(queue = state.queue.filter { it.id != id }, undo = Undo("Song 1") {}) },
                onUndo = { undone += it },
                onUndoHeld = { held += it },
            )
        }
        val menu = onNodeWithContentDescription("Actions for Song 1")
        var tabs = 0
        while (onAllNodes(hasContentDescription("Actions for Song 1") and isFocused()).fetchSemanticsNodes().isEmpty()) {
            assertTrue(tabs++ < 20, "Tab gets to the row's menu")
            menu.performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
        }
        menu.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        val remove = onNode(hasText("Remove") and hasClickAction())
        remove.requestFocus()
        remove.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        val undo = onNode(hasText("Undo") and hasClickAction())
        undo.assertIsFocused()
        assertEquals(true, held.last(), "it waits for a keyboard user")
        passFirstHalfSecond()
        undo.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(1, undone.size)
    }

    @Test
    fun aRemovalTakesTheFocusFromNoOneTyping() = runDesktopComposeUiTest(width = 800, height = 600) {
        var state by mutableStateOf(stateWith(listOf(r1)))
        setContent { Pane(state) }
        val field = onNode(hasSetTextAction())
        field.requestFocus()
        waitForIdle()
        state = state.copy(undo = Undo("Song") {}) // Spotify refused a request that was removed meanwhile
        waitForIdle()
        field.assertIsFocused()
    }

    private fun snackbarComesIn(reduced: Boolean): Pair<DpRect, DpRect> {
        lateinit var result: Pair<DpRect, DpRect>
        runDesktopComposeUiTest(width = 800, height = 600) {
            var state by mutableStateOf(stateWith(listOf(r1)))
            setContent { CompositionLocalProvider(LocalReducedMotion provides reduced) { Pane(state) } }
            waitForIdle()
            mainClock.autoAdvance = false
            state = state.copy(undo = Undo("Song") {})
            mainClock.advanceTimeBy(64)
            val during = onNode(snackbar).getBoundsInRoot()
            mainClock.advanceTimeBy(1_000)
            result = during to onNode(snackbar).getBoundsInRoot()
        }
        return result
    }

    @Test
    fun theSnackbarSlidesInUnlessAnimationEffectsAreOff() {
        val (during, after) = snackbarComesIn(reduced = false)
        assertNotEquals(after, during)
        val (still, there) = snackbarComesIn(reduced = true)
        assertEquals(there, still)
    }

    @Test
    fun aSingleRequestHasNowhereToMove() = runComposeUiTest {
        setContent { Pane(stateWith(listOf(chatRequest(1)))) }
        openMenu("Song 1")
        onNodeWithText("Remove").assertIsDisplayed()
        onNodeWithText("Move up").assertDoesNotExist()
        onNodeWithText("Move down").assertDoesNotExist()
    }

    @Test
    fun anOpenRowMenuKeepsItsItemsAndMovesFromWhereTheRequestIsNow() = runDesktopComposeUiTest(width = 800, height = 900) {
        val moves = mutableListOf<Pair<String, Int>>()
        var state by mutableStateOf(stateWith(listOf(chatRequest(1), chatRequest(2), chatRequest(3))))
        setContent { Pane(state) { id, to -> moves += id to to } }
        openMenu("Song 2")

        state = stateWith(listOf(chatRequest(2), chatRequest(3))) // Song 1 went to Spotify: Song 2 is first now
        waitForIdle()
        // The items stay, so "Remove" does not slide to where "Move down" was; there is nothing above the request now.
        onNodeWithText("Move up").performClick()
        waitForIdle()
        assertEquals(emptyList(), moves)

        openMenu("Song 3")
        state = stateWith(listOf(paid, chatRequest(2), chatRequest(3)))
        waitForIdle()
        onNodeWithText("Move up").performClick()
        assertEquals(listOf("r3" to 1), moves)
    }

    @Test
    fun aDoubleClickOnARowsMenuButtonDoesNothingToTheRequest() = runDesktopComposeUiTest(width = 800, height = 560) {
        val done = mutableListOf<String>()
        val queue = (1..12).map { n -> chatRequest(n).copy(requester = Requester("viewer$n", "viewer$n", "$n")) }
        setContent {
            Pane(
                stateWith(queue),
                onRemove = { done += "remove $it" },
                onBlock = { request, target -> done += "block ${request.id} $target" },
                onMove = { id, to -> done += "move $id to $to" },
            )
        }
        // The rows that are in the window: their menus open below the button, above it and where neither has the room.
        for (n in 1..5) {
            val button = onNodeWithContentDescription("Actions for Song $n").assertIsDisplayed()
            mainClock.autoAdvance = false
            button.performMouseInput { click() }
            mainClock.advanceTimeBy(100)
            onNodeWithText("Block viewer").assertIsDisplayed()
            button.performMouseInput { click() }
            mainClock.autoAdvance = true
            waitForIdle()
            assertEquals(emptyList(), done, "after a double-click on row $n")
            onNodeWithText("Block viewer").assertDoesNotExist()
        }
    }

    @Test
    fun anOpenRowMenuStaysInPlaceWhenItsRowMovesDown() = runDesktopComposeUiTest(width = 800, height = 500) {
        val upcoming = spotifyTracks(15) // more rows than the window has room for
        var state by mutableStateOf(stateWith(listOf(chatRequest(1), chatRequest(2)), upcoming))
        setContent { Pane(state) }
        openMenu("Song 1")
        val row = top("Song 1")
        val remove = onNodeWithText("Remove").fetchSemanticsNode().boundsInWindow

        state = stateWith(listOf(paid, chatRequest(1), chatRequest(2)), upcoming)
        waitForIdle()
        assertTrue(top("Song 1") > row, "the paid request went first")
        assertEquals(remove, onNodeWithText("Remove").fetchSemanticsNode().boundsInWindow)
    }

    private fun rejectedEntry(id: String, payment: Payment?, request: Request? = r1) = nl.diments.requestify.core.intake.RejectedEntry(
        id, request, input = "in", requester = Requester("Viewer"), source = RequestSource.BITS, payment = payment,
        reason = nl.diments.requestify.core.model.RejectReason.TooLong(420_000), atEpochMs = 1L, refunded = false,
    )

    @Test
    fun rejectedTabShowsPaidBadge() = runComposeUiTest {
        val rejected = listOf(
            rejectedEntry("e1", Payment.Bits(500)),
            rejectedEntry("e2", payment = null),
        )
        setContent { Pane(stateWith(emptyList()).copy(rejected = rejected, rejectedBadge = 1)) }

        onNodeWithText("Rejected").assertIsDisplayed()
        onNodeWithText("1").assertIsDisplayed() // the badge: one paid request waits for the streamer

        onNodeWithText("Rejected").performClick()
        waitForIdle()
        onAllNodesWithText("Longer than 7:00").assertCountEquals(2)
    }

    @Test
    fun noBadgeWithoutPaidRejections() = runComposeUiTest {
        setContent { Pane(stateWith(emptyList()).copy(rejected = listOf(rejectedEntry("e2", null)), rejectedBadge = 0)) }
        onNodeWithText("Rejected").assertIsDisplayed()
        onNodeWithText("0").assertDoesNotExist()
    }

    @Test
    fun rowMenuOffersBlockViewerOnlyForTwitchViewers() = runComposeUiTest {
        val twitchViewer = Request(
            "r2", Track("t2", "spotify:track:t2", "Song 2", listOf("Band"), 200_000, false, null, listOf("band-1")),
            Requester("Fan", "fan", "42"), RequestSource.CHAT, null, createdAtEpochMs = 2L,
        )
        val blocks = mutableListOf<Pair<String, BlockTarget>>()
        setContent {
            RequestifyTheme(BrandSeed, dark = true) {
                QueuePane(
                    state = stateWith(listOf(r1, twitchViewer)),
                    onAddInput = {},
                    onAddSubmit = { false },
                    onAddTrack = {},
                    onRemove = {},
                    onBlock = { request, target -> blocks += request.id to target },
                    onAddAnyway = {},
                    onDismiss = {},
                    onMove = { _, _ -> },
                )
            }
        }
        // r1 is a DonoLink request: no Twitch viewer to block.
        onNodeWithContentDescription("Actions for Blinding Lights").performClick()
        onNodeWithText("Remove").assertIsDisplayed()
        onNodeWithText("Block song").assertIsDisplayed()
        onNodeWithText("Block artist").assertIsDisplayed()
        onNodeWithText("Block viewer").assertDoesNotExist()
        onNodeWithText("Block song").performClick()
        waitForIdle()

        onNodeWithContentDescription("Actions for Song 2").performClick()
        onNodeWithText("Block viewer").assertIsDisplayed()
        onNodeWithText("Block viewer").performClick()

        assertEquals(
            listOf("r1" to BlockTarget.Song(blindingLights), "r2" to BlockTarget.Viewer(twitchViewer.requester)),
            blocks,
        )
    }
}
