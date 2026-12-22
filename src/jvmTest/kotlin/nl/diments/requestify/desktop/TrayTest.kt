package nl.diments.requestify.desktop

import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.ActionEvent
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.health.ConnectionProblem
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.playback.NowPlaying
import nl.diments.requestify.core.playback.NowPlayingKind
import nl.diments.requestify.core.playback.SpotifyHealth
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.SaveProblem
import nl.diments.requestify.core.storage.deleteTestDir
import nl.diments.requestify.core.storage.inCallerSaveContext
import nl.diments.requestify.core.stream.GateStatus
import nl.diments.requestify.core.stream.RequestsMode
import org.junit.Assume.assumeTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrayTest {
    private lateinit var dir: Path
    private val originalLocale = Locale.getDefault()

    @BeforeTest fun setUp() {
        dir = createTempDirectory("requestify-tray")
        Locale.setDefault(Locale.ENGLISH)
    }

    @AfterTest fun tearDown() {
        Locale.setDefault(originalLocale)
        dir.deleteTestDir()
    }

    private val labels = TrayLabels(
        nothingPlays = "Nothing playing", skip = "Skip", pause = "Pause", play = "Play",
        openRequests = "Open requests", lastRound = "Last round", closeRequests = "Close requests", open = "Open", quit = "Quit",
    )

    private val song = NowPlaying(
        Track("t1", "spotify:track:t1", "Mr. Brightside", listOf("The Killers"), 222_000, false, null),
        progressMs = 1_000, isPlaying = true, request = null, sampledAtEpochMs = 0,
    )

    /** The menu as a streamer reads it: a grey line in brackets, a rule where a new group starts. */
    private fun menu(look: TrayLook): List<String> = trayMenu(look, labels).flatMap { (item, line) ->
        listOfNotNull("---".takeIf { item.startsGroup }, if (line.enabled) line.label else "(${line.label})")
    }

    private fun look(player: TrayPlayer = TrayPlayer(), mode: RequestsMode = RequestsMode.Closed) =
        TrayLook(warning = false, tooltip = "Requestify — All connected", statusLine = "All connected", player = player, mode = mode)

    @Test
    fun theMenuSaysWhatPlaysAndGreysOutWhatMakesNoSense() {
        assertEquals(
            listOf(
                "(All connected)",
                "---", "(Mr. Brightside – The Killers)", "Skip", "Pause",
                "---", "(Open requests)", "Last round", "Close requests",
                "---", "Open", "Quit",
            ),
            menu(look(trayPlayer(song, SpotifyHealth.Ok), RequestsMode.Open)),
        )
        assertEquals(
            listOf(
                "(All connected)",
                "---", "(Nothing playing)", "(Skip)", "(Play)",
                "---", "Open requests", "Last round", "(Close requests)",
                "---", "Open", "Quit",
            ),
            menu(look()),
        )
        assertTrue("(Last round)" in menu(look(mode = RequestsMode.LastRound)))
    }

    /** In a drop, or before Twitch answered after a start: who wants no more requests then need not wait for the stream. */
    @Test
    fun requestsThatAreOnlyClosedForNowCanStillBeClosed() {
        assertEquals(listOf("Open requests", "Last round", "Close requests"), menu(look().copy(closedForNow = true)).slice(6..8))
    }

    @Test
    fun aPausedSongCanPlayOnAndTheLastPlayedOneAgain() {
        val paused = trayPlayer(song.copy(isPlaying = false), SpotifyHealth.Ok)
        assertEquals(listOf("(Mr. Brightside – The Killers)", "Skip", "Play"), menu(look(paused)).slice(2..4))
        val lastPlayed = trayPlayer(song.copy(isPlaying = false, kind = NowPlayingKind.LastPlayed), SpotifyHealth.NothingPlaying)
        assertEquals(listOf("(Nothing playing)", "(Skip)", "Play"), menu(look(lastPlayed)).slice(2..4))
        for (health in listOf(SpotifyHealth.LoggedOut, SpotifyHealth.LoginNeeded)) {
            assertEquals(listOf("(Skip)", "(Play)"), menu(look(trayPlayer(song.copy(isPlaying = false), health))).slice(3..4), "$health")
        }
    }

    @Test
    fun aLongSongIsCutOff() {
        fun title(name: String, artist: String = "") = trayPlayer(song.copy(track = song.track.copy(name = name, artists = listOf(artist))), SpotifyHealth.Ok).title
        assertEquals("a".repeat(50), title("a".repeat(50)))
        assertEquals("a".repeat(49) + "…", title("a".repeat(51)))
        assertEquals("a".repeat(48) + "…", title("a".repeat(48) + "🎵 and more"), "never half an emoji")
        assertEquals("a".repeat(46) + "…", title("a".repeat(46), "An artist").let { it?.replace(" –…", "…") })
    }

    /** Spotify is polled every few seconds, and each answer has another position. */
    @Test
    fun onlyAChangeInWhatTheTrayShowsIsANewLook() = runTest {
        val nowPlaying = MutableStateFlow<NowPlaying?>(song)
        val health = MutableStateFlow<SpotifyHealth>(SpotifyHealth.Ok)
        val gate = MutableStateFlow(GateStatus(open = true, twitch = true, live = true, manual = false, clearAtEpochMs = null, clearPostponed = false))
        val problems = MutableStateFlow<List<ConnectionProblem>>(emptyList())
        val looks = mutableListOf<TrayLook>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            trayLooks(problems, flowOf(emptyList()), flowOf(false), nowPlaying, health, gate).collect { looks += it }
        }
        runCurrent()
        assertEquals(1, looks.size)
        repeat(5) { poll -> nowPlaying.value = song.copy(progressMs = 3_000L * poll, sampledAtEpochMs = 3_000L * poll) }
        health.value = SpotifyHealth.Unreachable("a hiccup")
        gate.value = gate.value.copy(manual = true)
        runCurrent()
        assertEquals(1, looks.size, "nothing the tray shows changed")

        nowPlaying.value = song.copy(isPlaying = false)
        runCurrent()
        assertEquals(false, looks.last().player.isPlaying)
        gate.value = gate.value.copy(open = false, lastRound = true)
        runCurrent()
        assertEquals(RequestsMode.LastRound, looks.last().mode)
        gate.value = gate.value.copy(lastRound = false, closedForNow = true)
        runCurrent()
        assertTrue(looks.last().closedForNow)
        gate.value = gate.value.copy(closedForNow = false)
        runCurrent()
        assertFalse(looks.last().closedForNow, "closed by hand since")
        problems.value = listOf(ConnectionProblem.TwitchLoginNeeded)
        runCurrent()
        assertTrue(looks.last().warning)
        assertEquals(6, looks.size)
    }

    @Test
    fun onlyTheLinesThatChangedAreTouched() {
        val touched = mutableListOf<TrayItem>()
        val lines = TrayLines { item, _ -> touched += item }
        lines.show(trayMenu(look(trayPlayer(song, SpotifyHealth.Ok)), labels))
        assertEquals(TrayItem.entries.toList(), touched)
        touched.clear()
        lines.show(trayMenu(look(trayPlayer(song, SpotifyHealth.Ok)).copy(tooltip = "another"), labels))
        assertEquals(emptyList(), touched)
        lines.show(trayMenu(look(trayPlayer(song.copy(isPlaying = false), SpotifyHealth.Ok), RequestsMode.LastRound), labels))
        assertEquals(listOf(TrayItem.PlayPause, TrayItem.LastRound, TrayItem.CloseRequests), touched)
    }

    @Test
    fun theMenuSpeaksDutchToo() = runBlocking {
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        assertEquals(
            TrayLabels("Er speelt niets", "Overslaan", "Pauzeren", "Afspelen", "Verzoeken openen", "Laatste ronde", "Verzoeken sluiten", "Openen", "Afsluiten"),
            trayLabels(),
        )
    }

    /** Needs a display: AWT makes no menu without one. */
    @Test
    fun aClickInTheMenuDoesWhatItSays() {
        assumeTrue("AWT makes no tray icon without a tray", SystemTray.isSupported())
        val done = mutableListOf<String>()
        var icon: TrayIcon? = null
        val tray = AwtTray(
            labels,
            onOpen = { done += "open" },
            onQuit = { done += "quit" },
            onMessageClick = {},
            onSkip = { done += "skip" },
            onTogglePause = { done += "pause" },
            onMode = { done += it.name },
            addIcon = { icon = it },
            removeIcon = {},
        )
        tray.show(look(trayPlayer(song, SpotifyHealth.Ok), RequestsMode.Open))
        val menu = icon!!.popupMenu
        for (i in 0 until menu.itemCount) {
            menu.getItem(i).actionListeners.forEach { it.actionPerformed(ActionEvent(menu, ActionEvent.ACTION_PERFORMED, "")) }
        }
        assertEquals(listOf("skip", "pause", "Open", "LastRound", "Closed", "open", "quit"), done)
        assertEquals("Mr. Brightside – The Killers", menu.getItem(2).label)
    }

    @Test
    fun nothingWrongIsAllConnectedWithoutAMark() = runBlocking {
        val look = trayLook(emptyList(), emptyList())
        assertFalse(look.warning)
        assertEquals("All connected", look.statusLine)
        assertEquals("Requestify — All connected", look.tooltip)
    }

    @Test
    fun aProblemShowsTheMarkAndItsText() = runBlocking {
        val look = trayLook(listOf(ConnectionProblem.TwitchLoginNeeded, ConnectionProblem.TwitchDisconnected), emptyList())
        assertTrue(look.warning)
        assertTrue(look.statusLine.isNotBlank() && look.statusLine != "All connected", look.statusLine)
        assertEquals("Requestify — ${look.statusLine}", look.tooltip, "the top problem, as the chip says it")
    }

    @Test
    fun aSaveProblemAloneShowsTheMark() = runBlocking {
        val look = trayLook(emptyList(), listOf(SaveProblem("settings.json", "disk full", 0)))
        assertTrue(look.warning)
        assertEquals("Can’t save settings.json", look.statusLine)
    }

    @Test
    fun aNoticeBeforeTheIconExistsWaitsForIt() {
        val shown = mutableListOf<String>()
        val queue = NoticeQueue()
        queue.offer("Requestify is herstart", "…") { title, _ -> shown += title } // sent at start, before the icon
        assertEquals(emptyList(), shown)
        queue.ready { title, _ -> shown += title }
        assertEquals(listOf("Requestify is herstart"), shown, "shown once the icon is there, not lost")
        queue.offer("Later", "…") { title, _ -> shown += title }
        assertEquals(listOf("Requestify is herstart", "Later"), shown)
    }

    @Test
    fun onlyAClickSoonAfterANotificationCountsAsOne() {
        var now = 0L
        val clicks = NoticeClicks(clock = { now })
        assertFalse(clicks.isNoticeClick(), "a double-click on the icon, no notification shown: just open")
        clicks.shown()
        now += 10_000
        assertTrue(clicks.isNoticeClick())
        now += 60_000
        assertFalse(clicks.isNoticeClick(), "long after: a double-click on the icon again")
    }

    @Test
    fun showingTheIconFromTwoThreadsAtOnceAddsItOnce() {
        // At start, Main shows the icon itself while the problem collector does the same on the UI thread.
        val adds = AtomicInteger()
        val insideAdd = CountDownLatch(1)
        val tray = AwtTray(
            labels,
            onOpen = {},
            onQuit = {},
            onMessageClick = {},
            onSkip = {},
            onTogglePause = {},
            onMode = {},
            addIcon = {
                // Like Windows' tray: an icon that is already in it is refused.
                if (adds.incrementAndGet() > 1) throw IllegalArgumentException("adding TrayIcon that is already added")
                insideAdd.countDown()
                Thread.sleep(300) // the real add is a native call that takes a while
            },
            removeIcon = {},
        )
        val look = TrayLook(warning = false, tooltip = "Requestify — All connected", statusLine = "All connected")
        val failures = ConcurrentLinkedQueue<Throwable>()
        val first = thread { runCatching { tray.show(look) }.onFailure { failures += it } }
        assertTrue(insideAdd.await(5, TimeUnit.SECONDS))
        val second = thread { runCatching { tray.show(look) }.onFailure { failures += it } }
        first.join()
        second.join()
        assertEquals(emptyList(), failures.map { it.toString() }, "the second show must not crash the app")
        assertEquals(1, adds.get(), "the icon is added once")
    }

    @Test
    fun aRemovedIconIsNotAddedAgain() {
        assumeTrue("AWT makes no tray icon without a tray", SystemTray.isSupported())
        val steps = mutableListOf<String>()
        val tray = AwtTray(
            labels,
            onOpen = {},
            onQuit = {},
            onMessageClick = {},
            onSkip = {},
            onTogglePause = {},
            onMode = {},
            addIcon = { steps += "add" },
            removeIcon = { steps += "remove" },
        )
        val look = TrayLook(warning = false, tooltip = "Requestify — All connected", statusLine = "All connected")
        tray.show(look)
        tray.remove()
        tray.show(look) // a problem that clears while Requestify stops
        assertEquals(listOf("add", "remove"), steps, "a stopped Requestify does not come back in the tray")
    }

    @Test
    fun theCloseHintIsShownOnceEver() {
        val settings = SettingsStore(JsonFileStore(dir.resolve("settings.json"), Settings.serializer()) { Settings() }, inCallerSaveContext())
        val sent = mutableListOf<Notice>()
        var hidden = 0
        closeWindow(settings, hide = { hidden++ }, notify = { sent += it })
        closeWindow(settings, hide = { hidden++ }, notify = { sent += it })
        assertEquals(2, hidden, "the window hides every time")
        assertEquals(listOf<Notice>(Notice.CloseHint), sent, "the hint only the first time ever")
        assertTrue(settings.settings.value.closeHintShown)
    }

    @Test
    fun nothingConnectedIsNoWarning() = runBlocking {
        val look = trayLook(emptyList(), emptyList(), nothingConnected = true)
        assertFalse(look.warning)
        assertEquals("Nothing connected yet", look.statusLine)
    }
}
