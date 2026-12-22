package nl.diments.requestify.core.twitch.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import nl.diments.requestify.core.settings.ChatCommandNames
import nl.diments.requestify.core.stream.RequestsMode

class ChatCommandTest {
    private val names = ChatCommandNames()

    @Test
    fun parsesConfiguredNamesCaseInsensitively() {
        assertEquals(ChatCommand.Request("never gonna"), parseChatCommand("!SR never gonna", names))
        assertEquals(ChatCommand.Song, parseChatCommand("!Song", names))
        assertEquals(ChatCommand.Queue, parseChatCommand("  !queue  ", names))
        assertEquals(ChatCommand.WrongSong, parseChatCommand("!wrongsong", names))
        assertEquals(ChatCommand.Skip, parseChatCommand("!skip", names))
        assertEquals(ChatCommand.Blacklist, parseChatCommand("!blacklist", names))
        assertEquals(ChatCommand.Request(""), parseChatCommand("!sr", names))
        assertEquals(ChatCommand.Request("x"), parseChatCommand("!play x", names.copy(request = "play")))
        assertNull(parseChatCommand("!sr x", names.copy(request = "play")))
    }

    @Test
    fun ignoresTextThatOnlyContainsTheCommandLater() {
        assertNull(parseChatCommand("hey !sr never gonna", names))
        assertNull(parseChatCommand("sr never gonna", names))
        assertNull(parseChatCommand("!srnever gonna", names))
        assertNull(parseChatCommand("!unknown", names))
        assertNull(parseChatCommand("!", names))
        assertNull(parseChatCommand("", names))
    }

    @Test
    fun removeTakesPosition() {
        assertEquals(ChatCommand.Remove(3), parseChatCommand("!remove 3", names))
        assertEquals(ChatCommand.Remove(2), parseChatCommand("!REMOVE #2 please", names))
        assertEquals(ChatCommand.Remove(null), parseChatCommand("!remove", names))
        assertEquals(ChatCommand.Remove(null), parseChatCommand("!remove abc", names))
    }

    @Test
    fun requestsTakesAWordInEitherLanguage() {
        fun mode(text: String) = ((parseChatCommand(text, names) as ChatCommand.Requests).word as RequestsWord.Choose).mode
        assertEquals(RequestsMode.Open, mode("!requests open"))
        assertEquals(RequestsMode.LastRound, mode("!Requests LAST"))
        assertEquals(RequestsMode.LastRound, mode("!requests laatste ronde"))
        assertEquals(RequestsMode.Closed, mode("!requests   close now"))
        assertEquals(RequestsMode.Closed, mode("!requests dicht"))
        assertEquals(ChatCommand.Requests(null), parseChatCommand("!requests", names))
        assertEquals(ChatCommand.Requests(RequestsWord.Unknown), parseChatCommand("!requests later", names))
    }

    /** `!requests` came with an update: a streamer may have given that name to another command long before. */
    @Test
    fun aNameInUseStaysWithTheCommandThatHadIt() {
        assertEquals(ChatCommand.Request("open"), parseChatCommand("!requests open", names.copy(request = "requests")))
        assertEquals(ChatCommand.Queue, parseChatCommand("!requests", names.copy(queue = "requests")))
        assertEquals(ChatCommand.Blacklist, parseChatCommand("!requests", names.copy(blacklist = "Requests")))
    }

    @Test
    fun rolesFromBadges() {
        assertEquals(ChatRole.Viewer, roleOf(emptySet()))
        assertEquals(ChatRole.Viewer, roleOf(setOf("premium", "bits")))
        assertEquals(ChatRole.Subscriber, roleOf(setOf("subscriber")))
        assertEquals(ChatRole.Subscriber, roleOf(setOf("founder")))
        assertEquals(ChatRole.Vip, roleOf(setOf("vip", "subscriber")))
        assertEquals(ChatRole.Moderator, roleOf(setOf("moderator", "vip")))
        assertEquals(ChatRole.Moderator, roleOf(setOf("lead_moderator")))
        assertEquals(ChatRole.Broadcaster, roleOf(setOf("broadcaster", "moderator")))
        assertEquals(true, ChatRole.Moderator > ChatRole.Vip)
    }
}
