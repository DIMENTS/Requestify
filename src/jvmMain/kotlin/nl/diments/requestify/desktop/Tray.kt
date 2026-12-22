package nl.diments.requestify.desktop

import java.awt.AWTException
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BaseMultiResolutionImage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import nl.diments.requestify.core.health.ConnectionProblem
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.NowPlayingKind
import nl.diments.requestify.core.playback.SpotifyHealth
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.storage.SaveProblem
import nl.diments.requestify.core.stream.GateStatus
import nl.diments.requestify.core.stream.RequestsMode
import nl.diments.requestify.resources.Res
import nl.diments.requestify.resources.connection_all_connected
import nl.diments.requestify.resources.connection_nothing_connected
import nl.diments.requestify.resources.now_playing_idle_title
import nl.diments.requestify.resources.now_playing_pause
import nl.diments.requestify.resources.now_playing_play
import nl.diments.requestify.resources.now_playing_skip
import nl.diments.requestify.resources.requests_last_round
import nl.diments.requestify.resources.tray_cannot_save
import nl.diments.requestify.resources.tray_close_requests
import nl.diments.requestify.resources.tray_open
import nl.diments.requestify.resources.tray_open_requests
import nl.diments.requestify.resources.tray_quit
import nl.diments.requestify.resources.tray_tooltip
import nl.diments.requestify.ui.common.statusLook
import org.jetbrains.compose.resources.getString

/** What the tray icon shows: the warning mark, its tooltip and what its menu says ([trayMenu]). */
data class TrayLook(
    val warning: Boolean,
    val tooltip: String,
    /** At the top of the menu. */
    val statusLine: String,
    val player: TrayPlayer = TrayPlayer(),
    val mode: RequestsMode = RequestsMode.Closed,
    /** [GateStatus.closedForNow]. */
    val closedForNow: Boolean = false,
)

/** What the tray's menu shows of Spotify; [title] is null while nothing plays. */
data class TrayPlayer(
    val title: String? = null,
    val isPlaying: Boolean = false,
    val canSkip: Boolean = false,
    val canPlay: Boolean = false,
)

/** The most characters of a song in the menu: Windows makes the menu as wide as its longest line. */
private const val MAX_TITLE_CHARS = 50

/**
 * What the tray shows of [now]: the last played song does not play, so there is nothing to skip, but it can be played
 * again. Without a Spotify login neither does anything.
 */
fun trayPlayer(now: NowPlaying?, health: SpotifyHealth): TrayPlayer {
    val live = now?.takeIf { it.kind == NowPlayingKind.Live }
    val loggedIn = health != SpotifyHealth.LoggedOut && health != SpotifyHealth.LoginNeeded
    return TrayPlayer(
        title = live?.track?.let { track -> (listOf(track.name) + track.artists.joinToString(", ")).filter(String::isNotBlank).joinToString(" – ").cutOff() },
        isPlaying = live?.isPlaying == true,
        canSkip = live != null && loggedIn,
        canPlay = now != null && loggedIn,
    )
}

/** At most [MAX_TITLE_CHARS] long, with "…" for what is missing; an emoji on the edge goes as a whole. */
private fun String.cutOff(): String {
    if (length <= MAX_TITLE_CHARS) return this
    val kept = take(MAX_TITLE_CHARS - 1)
    return (if (kept.last().isHighSurrogate()) kept.dropLast(1) else kept).trimEnd() + "…"
}

/**
 * The tray's look as it changes. Spotify is asked what plays every few seconds, but a new look only comes when something
 * the tray shows is different.
 */
fun trayLooks(
    problems: Flow<List<ConnectionProblem>>,
    saveProblems: Flow<List<SaveProblem>>,
    nothingConnected: Flow<Boolean>,
    nowPlaying: Flow<NowPlaying?>,
    health: Flow<SpotifyHealth>,
    gate: Flow<GateStatus>,
): Flow<TrayLook> = combine(
    combine(problems, saveProblems, nothingConnected, ::Triple),
    combine(nowPlaying, health, ::trayPlayer).distinctUntilChanged(),
    gate.map { it.mode to it.closedForNow }.distinctUntilChanged(),
) { (problems, saves, nothing), player, (mode, closedForNow) ->
    trayLook(problems, saves, nothing).copy(player = player, mode = mode, closedForNow = closedForNow)
}.distinctUntilChanged()

/**
 * The tray's status for [problems] (the chip's list) and [saveProblems]: "All connected" without a mark while nothing is
 * wrong ("Nothing connected yet" while nothing is set up, [nothingConnected]); otherwise the mark and the top problem
 * as the chip says it (a file that cannot be saved when nothing else is wrong).
 */
suspend fun trayLook(problems: List<ConnectionProblem>, saveProblems: List<SaveProblem>, nothingConnected: Boolean = false): TrayLook {
    val status = when {
        problems.isNotEmpty() -> problems.first().statusLook().let { getString(it.text, *it.args.toTypedArray()) }
        saveProblems.isNotEmpty() -> getString(Res.string.tray_cannot_save, saveProblems.joinToString { it.file })
        nothingConnected -> getString(Res.string.connection_nothing_connected)
        else -> getString(Res.string.connection_all_connected)
    }
    return TrayLook(
        warning = problems.isNotEmpty() || saveProblems.isNotEmpty(),
        tooltip = getString(Res.string.tray_tooltip, status),
        statusLine = status,
    )
}

/** The system tray icon, from the app's point of view. */
interface TrayPort {
    fun show(look: TrayLook)
    fun notify(title: String, text: String)

    /** Takes the icon away for good. */
    fun remove()
}

/** The menu's words, in the app language. */
data class TrayLabels(
    val nothingPlays: String,
    val skip: String,
    val pause: String,
    val play: String,
    val openRequests: String,
    val lastRound: String,
    val closeRequests: String,
    val open: String,
    val quit: String,
)

suspend fun trayLabels() = TrayLabels(
    nothingPlays = getString(Res.string.now_playing_idle_title),
    skip = getString(Res.string.now_playing_skip),
    pause = getString(Res.string.now_playing_pause),
    play = getString(Res.string.now_playing_play),
    openRequests = getString(Res.string.tray_open_requests),
    lastRound = getString(Res.string.requests_last_round),
    closeRequests = getString(Res.string.tray_close_requests),
    open = getString(Res.string.tray_open),
    quit = getString(Res.string.tray_quit),
)

/** The lines of the tray's menu, from top to bottom, with a separator above each one that [startsGroup]. */
enum class TrayItem(val startsGroup: Boolean = false) {
    Status,
    NowPlaying(startsGroup = true),
    Skip,
    PlayPause,
    OpenRequests(startsGroup = true),
    LastRound,
    CloseRequests,
    Open(startsGroup = true),
    Quit,
}

/** A line that is not [enabled] is grey: it only tells something, or makes no sense now. */
data class TrayLine(val label: String, val enabled: Boolean = true)

/**
 * What each line of the menu says for [look]. How requests stand already cannot be chosen again, unless they are only
 * closed for now: closing them then keeps them closed.
 */
fun trayMenu(look: TrayLook, labels: TrayLabels): Map<TrayItem, TrayLine> = TrayItem.entries.associateWith { item ->
    when (item) {
        TrayItem.Status -> TrayLine(look.statusLine, enabled = false)
        TrayItem.NowPlaying -> TrayLine(look.player.title ?: labels.nothingPlays, enabled = false)
        TrayItem.Skip -> TrayLine(labels.skip, look.player.canSkip)
        TrayItem.PlayPause -> TrayLine(if (look.player.isPlaying) labels.pause else labels.play, look.player.canPlay)
        TrayItem.OpenRequests -> TrayLine(labels.openRequests, look.mode != RequestsMode.Open)
        TrayItem.LastRound -> TrayLine(labels.lastRound, look.mode != RequestsMode.LastRound)
        TrayItem.CloseRequests -> TrayLine(labels.closeRequests, look.mode != RequestsMode.Closed || look.closedForNow)
        TrayItem.Open -> TrayLine(labels.open)
        TrayItem.Quit -> TrayLine(labels.quit)
    }
}

/** Calls [set] only for the lines that changed: a menu that is open is left alone for as long as it is right. */
class TrayLines(private val set: (TrayItem, TrayLine) -> Unit) {
    private var shown = emptyMap<TrayItem, TrayLine>()

    fun show(lines: Map<TrayItem, TrayLine>) {
        for ((item, line) in lines) if (shown[item] != line) set(item, line)
        shown = lines
    }
}

/**
 * The AWT tray icon: a single left click opens the window ([onOpen]); a click on one of its notifications calls
 * [onMessageClick]; its menu ([trayMenu]) says what goes on and does the few things that need no window. Windows picks
 * the icon size that suits its scale from all the sizes given.
 *
 * The menu calls back on the AWT thread, which is the app's UI thread: what waits for Spotify ([onSkip],
 * [onTogglePause]) has to go on elsewhere.
 */
class AwtTray(
    private val labels: TrayLabels,
    private val onOpen: () -> Unit,
    onQuit: () -> Unit,
    onMessageClick: () -> Unit,
    onSkip: () -> Unit,
    onTogglePause: () -> Unit,
    onMode: (RequestsMode) -> Unit,
    /** Windows' tray; it refuses an icon that is already in it. */
    private val addIcon: (TrayIcon) -> Unit = { SystemTray.getSystemTray().add(it) },
    private val removeIcon: (TrayIcon) -> Unit = { SystemTray.getSystemTray().remove(it) },
) : TrayPort {
    private val items: Map<TrayItem, MenuItem> = TrayItem.entries.associateWith { item ->
        MenuItem().apply {
            addActionListener {
                when (item) {
                    TrayItem.Status, TrayItem.NowPlaying -> Unit // never enabled
                    TrayItem.Skip -> onSkip()
                    TrayItem.PlayPause -> onTogglePause()
                    TrayItem.OpenRequests -> onMode(RequestsMode.Open)
                    TrayItem.LastRound -> onMode(RequestsMode.LastRound)
                    TrayItem.CloseRequests -> onMode(RequestsMode.Closed)
                    TrayItem.Open -> onOpen()
                    TrayItem.Quit -> onQuit()
                }
            }
        }
    }
    private val lines = TrayLines { item, line ->
        items.getValue(item).apply {
            label = line.label
            isEnabled = line.enabled
        }
    }
    private val icon = TrayIcon(images(warning = false), "Requestify", PopupMenu().apply {
        items.forEach { (item, menuItem) ->
            if (item.startsGroup) addSeparator()
            add(menuItem)
        }
    }).apply {
        isImageAutoSize = true
        // A click on a notification, or a double-click on the icon (Windows sends the same action for both).
        addActionListener { if (clicks.isNoticeClick()) onMessageClick() else onOpen() }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && e.clickCount == 1) onOpen()
            }
        })
    }
    private var added = false

    /** Requestify is ending: a last look (a problem that clears while everything stops) does not bring the icon back. */
    private var removed = false
    private val pending = NoticeQueue()
    private val clicks = NoticeClicks()
    private var warning: Boolean? = null

    /** Called from the main thread at start and from the UI thread after: one at a time, so the icon is added once. */
    @Synchronized
    override fun show(look: TrayLook) {
        if (look.warning != warning) {
            icon.image = images(look.warning)
            warning = look.warning
        }
        if (icon.toolTip != look.tooltip) icon.toolTip = look.tooltip
        lines.show(trayMenu(look, labels))
        if (!added && !removed && SystemTray.isSupported()) {
            try {
                addIcon(icon)
                added = true
                pending.ready(::display)
            } catch (_: AWTException) {
                // no tray right now (Explorer restarting): the next look tries again
            }
        }
    }

    override fun notify(title: String, text: String) = pending.offer(title, text, ::display)

    private fun display(title: String, text: String) {
        clicks.shown()
        icon.displayMessage(title, text, TrayIcon.MessageType.INFO)
    }

    @Synchronized
    override fun remove() {
        if (added) removeIcon(icon)
        added = false
        removed = true
    }

    private fun images(warning: Boolean) =
        BaseMultiResolutionImage(*listOf(16, 20, 24, 32, 40, 48, 64).map { AppIconImages.awt(it, warning) }.toTypedArray())
}

/**
 * The window's close button: the window hides and everything keeps running. The very first time, one notification
 * says so ([Notice.CloseHint]); it is remembered in the settings.
 */
fun closeWindow(settings: SettingsStore, hide: () -> Unit, notify: (Notice) -> Unit) {
    hide()
    if (!settings.settings.value.closeHintShown && settings.tryUpdate { it.copy(closeHintShown = true) }) notify(Notice.CloseHint)
}

/** Notifications sent before the tray icon exists (at start) wait for it, so none is lost. */
class NoticeQueue {
    private val waiting = mutableListOf<Pair<String, String>>()
    private var ready = false

    @Synchronized
    fun offer(title: String, text: String, show: (String, String) -> Unit) {
        if (ready) show(title, text) else waiting += title to text
    }

    /** The icon is there: shows what waited, and everything from now on at once. */
    @Synchronized
    fun ready(show: (String, String) -> Unit) {
        ready = true
        waiting.forEach { (title, text) -> show(title, text) }
        waiting.clear()
    }
}

/**
 * Windows reports a click on a notification and a double-click on the tray icon as the same action: it counts as a
 * notification click only within [windowMs] after one was shown.
 */
class NoticeClicks(private val clock: () -> Long = System::currentTimeMillis, private val windowMs: Long = 30_000) {
    @Volatile
    private var lastShownAt: Long? = null

    fun shown() {
        lastShownAt = clock()
    }

    fun isNoticeClick(): Boolean = lastShownAt?.let { clock() - it <= windowMs } == true
}
