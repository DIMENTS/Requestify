package nl.diments.requestify.core.twitch.chat

import nl.diments.requestify.core.settings.ChatCommandNames
import nl.diments.requestify.core.stream.RequestsMode

sealed interface ChatCommand {
    /** `!sr <input>`; [input] is empty when the viewer gave none. */
    data class Request(val input: String) : ChatCommand

    data object Song : ChatCommand

    data object Queue : ChatCommand

    data object WrongSong : ChatCommand

    data object Skip : ChatCommand

    /** `!remove <n>`; [position] is null without a number. */
    data class Remove(val position: Int?) : ChatCommand

    data class Blacklist(val target: BlacklistTarget) : ChatCommand

    /** `!requests <word>`; [word] is what they are set to, null without one: how do they stand? */
    data class Requests(val word: RequestsWord?) : ChatCommand

    data object VoteSkip : ChatCommand
}

/** What `!blacklist` is about. */
sealed interface BlacklistTarget {
    /** Nothing behind the command: the song that plays now. */
    data object PlayingSong : BlacklistTarget

    /** `!blacklist 3`: the song at that `!queue` position. */
    data class Position(val position: Int) : BlacklistTarget

    /** `!blacklist @viewer`; [name] is without the `@`. */
    data class Viewer(val name: String) : BlacklistTarget

    /** Anything else blocks nothing: a song may start with a number, and a name can be anyone's. */
    data object Unclear : BlacklistTarget
}

/** What follows `!requests`. */
sealed interface RequestsWord {
    /** `open`, `last` or `close`; in Dutch `open`, `laatste` or `dicht`. */
    data class Choose(val mode: RequestsMode) : RequestsWord

    data object Unknown : RequestsWord
}

/**
 * The command a chat message starts with: `!` and a configured name, case-insensitive, as a whole first word. Text
 * that only contains a command further on is not a command. A name used twice is the older command's: `!requests` and
 * `!voteskip` came later, so they never take a name the streamer had given already.
 */
fun parseChatCommand(text: String, names: ChatCommandNames): ChatCommand? {
    val trimmed = text.trimStart()
    if (!trimmed.startsWith("!")) return null
    val word = trimmed.substring(1).takeWhile { !it.isWhitespace() }
    if (word.isEmpty()) return null
    val rest = trimmed.substring(1 + word.length).replace(REPEAT_MARK, "").trim()
    fun named(name: String) = name.isNotBlank() && word.equals(name.trim().removePrefix("!"), ignoreCase = true)
    return when {
        named(names.request) -> ChatCommand.Request(rest)
        named(names.song) -> ChatCommand.Song
        named(names.queue) -> ChatCommand.Queue
        named(names.wrongSong) -> ChatCommand.WrongSong
        named(names.skip) -> ChatCommand.Skip
        named(names.remove) ->
            ChatCommand.Remove(rest.takeWhile { !it.isWhitespace() }.removePrefix("#").toIntOrNull())
        named(names.blacklist) -> ChatCommand.Blacklist(blacklistTarget(rest))
        named(names.requests) -> ChatCommand.Requests(requestsWord(rest))
        named(names.voteSkip) -> ChatCommand.VoteSkip
        else -> null
    }
}

/**
 * What follows the request command (`!sr`, or what the streamer called it) on its line, wherever in [text] that is: who pays
 * often writes a greeting first. Null without the command as a word of its own, or with nothing behind it.
 */
fun textBehindRequest(text: String, names: ChatCommandNames): String? {
    val name = names.request.trim().removePrefix("!").ifBlank { return null }
    val command = Regex("(?<!\\S)!${Regex.escape(name)}(?!\\S)", RegexOption.IGNORE_CASE).find(text) ?: return null
    val rest = text.substring(command.range.last + 1).replace(REPEAT_MARK, "").trim()
    return rest.lineSequence().first().trim().ifEmpty { null }
}

private fun requestsWord(rest: String): RequestsWord? = when (rest.takeWhile { !it.isWhitespace() }.lowercase()) {
    "" -> null
    "open" -> RequestsWord.Choose(RequestsMode.Open)
    "last", "laatste" -> RequestsWord.Choose(RequestsMode.LastRound)
    "close", "dicht" -> RequestsWord.Choose(RequestsMode.Closed)
    else -> RequestsWord.Unknown
}

private fun blacklistTarget(text: String): BlacklistTarget = when {
    text.isEmpty() -> BlacklistTarget.PlayingSong
    text == "@" || text.any { it.isWhitespace() } -> BlacklistTarget.Unclear
    text.startsWith("@") -> BlacklistTarget.Viewer(text.drop(1))
    else -> text.removePrefix("#").toIntOrNull()?.let(BlacklistTarget::Position) ?: BlacklistTarget.Unclear
}

/** The invisible character (U+E0000) chat programs add to a message that is sent again, as Twitch drops an equal one. */
private const val REPEAT_MARK = "\uDB40\uDC00"

/** What a chatter is in the broadcaster's channel, from their badges; a higher role may do what a lower one may. */
enum class ChatRole { Viewer, Subscriber, Vip, Moderator, Broadcaster }

fun roleOf(badges: Set<String>): ChatRole = when {
    "broadcaster" in badges -> ChatRole.Broadcaster
    "moderator" in badges || "lead_moderator" in badges -> ChatRole.Moderator
    "vip" in badges -> ChatRole.Vip
    "subscriber" in badges || "founder" in badges -> ChatRole.Subscriber
    else -> ChatRole.Viewer
}
