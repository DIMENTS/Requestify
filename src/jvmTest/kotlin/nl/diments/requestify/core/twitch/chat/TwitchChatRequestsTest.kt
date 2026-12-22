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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.settings.setForTest
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.inCallerSaveContext
import nl.diments.requestify.core.stream.GateEvent
import nl.diments.requestify.core.stream.RequestsGate
import nl.diments.requestify.core.stream.RequestsMode
import nl.diments.requestify.core.stream.StreamState
import nl.diments.requestify.core.twitch.eventsub.EventSubEvent

/** `!requests`: opening and closing requests, and their last round, from the chat. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class TwitchChatRequestsTest {
    private lateinit var dir: Path
    private lateinit var savedLocale: Locale

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("requestify-chat-requests")
        savedLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
    }

    @AfterTest
    fun tearDown() {
        Locale.setDefault(savedLocale)
        dir.deleteRecursively()
    }

    private class Harness(val test: TestScope, val rig: TwitchTestRig, val gate: RequestsGate) {
        val events = mutableListOf<GateEvent>()
        val mode get() = gate.status.value.mode
        private var messages = 0

        /** Says [text] in chat; what the app answers, or null when it says nothing. */
        fun say(text: String, badge: String? = "moderator", name: String = "Mod_Anna"): String? {
            val id = "m${++messages}"
            fun message(id: String, text: String, badges: Set<String>) =
                rig.events.tryEmit(EventSubEvent.ChatMessage(id, "u-$name", name.lowercase(), name, text, badges, null))
            message(id, text, setOfNotNull(badge))
            message("$id-probe", "!song", emptySet()) // answered after it: whatever was going to be said, was
            test.awaitUntil("probe reply") { rig.twitch.sends.any { it.replyTo == "$id-probe" } }
            return rig.twitch.sends.singleOrNull { it.replyTo == id }?.message
        }
    }

    private fun TestScope.harness(live: Boolean = true): Harness {
        val rig = TwitchTestRig(this, dir)
        val gate = RequestsGate(
            file = JsonFileStore(dir.resolve("stream.json"), StreamState.serializer()) { StreamState() },
            twitchConnected = MutableStateFlow(true),
            scope = backgroundScope,
            clock = { testScheduler.currentTime },
            onStreamEnded = {},
            context = inCallerSaveContext(),
        )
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
            gate = gate,
        )
        gate.start()
        if (live) gate.onLive(true)
        rig.sender.start()
        chat.start()
        val harness = Harness(this, rig, gate)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { gate.events.collect { harness.events += it } }
        runCurrent()
        return harness
    }

    @Test
    fun aModeratorOpensAndClosesDuringTheStream() = runTest {
        val h = harness()
        assertEquals("Last round: no new requests, the queue plays on.", h.say("!requests last"))
        assertEquals(RequestsMode.LastRound, h.mode)
        assertEquals("Requests are closed.", h.say("!requests CLOSE please"))
        assertEquals(RequestsMode.Closed, h.mode)
        assertEquals("Requests are open.", h.say("!Requests open"))
        assertEquals(RequestsMode.Open, h.mode)
        assertEquals("Last round: no new requests, the queue plays on.", h.say("!requests laatste ronde"))
        assertEquals("Requests are closed.", h.say("!requests dicht"))
        assertEquals(List(5) { "Mod_Anna" }, h.events.map { event ->
            when (event) {
                is GateEvent.OpenedByHand -> event.by
                is GateEvent.LastRoundByHand -> event.by
                is GateEvent.ClosedByHand -> event.by
                else -> null
            }
        }, "the Log names the moderator")
    }

    @Test
    fun withoutAWordItSaysHowTheyStand() = runTest {
        val h = harness()
        assertEquals("Requests are open.", h.say("!requests"))
        h.gate.setMode(RequestsMode.LastRound)
        assertEquals("Last round: no new requests, the queue plays on.", h.say("!requests"))
        assertEquals("Usage: !requests open, last or close", h.say("!requests maybe"))
        assertEquals(RequestsMode.LastRound, h.mode, "only asked")
    }

    @Test
    fun whatTheyAlreadyAreIsConfirmedAndNotLogged() = runTest {
        val h = harness()
        assertEquals("Requests are open.", h.say("!requests open"))
        assertTrue(h.events.isEmpty())
        assertFalse(h.gate.status.value.manual)
    }

    @Test
    fun viewersAreIgnoredWithoutAWord() = runTest {
        val h = harness()
        for (badge in listOf(null, "subscriber", "vip")) {
            assertEquals(null, h.say("!requests close", badge))
            assertEquals(null, h.say("!requests", badge))
        }
        assertEquals(RequestsMode.Open, h.mode)
    }

    @Test
    fun offlineOnlyTheBroadcasterMay() = runTest {
        val h = harness(live = false)
        assertEquals(null, h.say("!requests open"))
        assertEquals(null, h.say("!requests"))
        assertEquals(RequestsMode.Closed, h.mode)

        assertEquals("Requests are open.", h.say("!requests open", badge = "broadcaster", name = "DIMENTS"))
        assertEquals(RequestsMode.Open, h.mode)
        assertEquals(null, (h.events.single() as GateEvent.OpenedByHand).by, "by the streamer, as in the app")
        assertEquals(null, h.say("!requests close"), "a moderator does not end the streamer's listening party")
        assertEquals(RequestsMode.Open, h.mode)
    }

    @Test
    fun itHasTheNameTheStreamerGaveIt() = runTest {
        val h = harness()
        h.rig.settings.setForTest { it.copy(twitch = it.twitch.copy(commands = it.twitch.commands.copy(requests = "verzoekjes"))) }
        assertEquals(null, h.say("!requests close"))
        assertEquals("Usage: !verzoekjes open, last or close", h.say("!verzoekjes ?"))
        assertEquals("Requests are closed.", h.say("!verzoekjes close"))
    }
}
