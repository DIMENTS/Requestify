package nl.diments.requestify.ui

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import java.nio.file.Path
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import nl.diments.requestify.AppGraph
import nl.diments.requestify.core.secrets.InMemorySecretStore
import nl.diments.requestify.core.settings.DarkMode
import nl.diments.requestify.core.storage.AppPaths

/**
 * Offscreen renders for the user to look at before a UI task is reviewed. They run only when the environment
 * variable `REQUESTIFY_RENDERS` names a folder; the PNGs go there. Never part of a normal test run.
 */
@OptIn(ExperimentalTestApi::class)
class Renders {
    private val out: Path? = System.getenv("REQUESTIFY_RENDERS")?.takeIf { it.isNotBlank() }?.let { Path.of(it).createDirectories() }

    /** Writes the whole window as [name].png. */
    private fun ComposeUiTest.capture(name: String) {
        val dir = out ?: return
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", dir.resolve("$name.png").toFile())
    }

    private fun dutch(block: () -> Unit) {
        val saved = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("nl-NL"))
        try { block() } finally { Locale.setDefault(saved) }
    }

    /** The tray icon at the sizes Windows uses (and the window's 256), with and without the warning mark, 8× larger. */
    @Test
    fun trayIcons() {
        val dir = out ?: return
        for (size in listOf(16, 20, 24, 32)) for (warning in listOf(false, true)) {
            val small = nl.diments.requestify.desktop.AppIconImages.awt(size, warning)
            val big = java.awt.image.BufferedImage(size * 8, size * 8, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            big.createGraphics().apply {
                setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
                drawImage(small, 0, 0, size * 8, size * 8, null)
                dispose()
            }
            ImageIO.write(big, "png", dir.resolve("tray-$size${if (warning) "-warning" else ""}.png").toFile())
        }
    }

    /** The title bar with its glyph under two album colours and a custom colour, dark and light. */
    @Test
    fun titleBarGlyph() {
        if (out == null) return
        val seeds = mapOf(
            "album-green" to androidx.compose.ui.graphics.Color(0xFF1DB954),
            "album-pink" to androidx.compose.ui.graphics.Color(0xFFE91E63),
            "custom-blue" to androidx.compose.ui.graphics.Color(0xFF3F51B5),
        )
        dutch {
            for ((name, seed) in seeds) for (dark in listOf(true, false)) {
                runDesktopComposeUiTest(width = 520, height = 56) {
                    setContent {
                        nl.diments.requestify.ui.theme.RequestifyTheme(seed, dark) {
                            androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.surface) {
                                nl.diments.requestify.ui.window.TitleBar(problems = emptyList())
                            }
                        }
                    }
                    waitForIdle()
                    capture("titlebar-$name-${if (dark) "dark" else "light"}")
                }
            }
        }
    }

    /** The button that opens and closes requests in each state, and its menu, in the smallest window; dark and light. */
    @Test
    fun requestsButton() {
        if (out == null) return
        dutch {
            for (mode in nl.diments.requestify.core.stream.RequestsMode.entries) for (dark in listOf(true, false)) {
                val status = nl.diments.requestify.core.stream.GateStatus(
                    open = mode == nl.diments.requestify.core.stream.RequestsMode.Open, twitch = true, live = true, manual = true,
                    clearAtEpochMs = null, clearPostponed = false, lastRound = mode == nl.diments.requestify.core.stream.RequestsMode.LastRound,
                )
                runDesktopComposeUiTest(width = nl.diments.requestify.MinimumWindowSize.width.value.toInt(), height = 280) {
                    setContent {
                        nl.diments.requestify.ui.theme.RequestifyTheme(nl.diments.requestify.ui.theme.BrandSeed, dark) {
                            androidx.compose.material3.Surface(
                                color = androidx.compose.material3.MaterialTheme.colorScheme.surface,
                                modifier = androidx.compose.ui.Modifier.fillMaxSize(),
                            ) {
                                androidx.compose.foundation.layout.Column {
                                    nl.diments.requestify.ui.window.TitleBar(
                                        problems = emptyList(),
                                        captionInset = 141.dp,
                                        requestsSwitch = { nl.diments.requestify.ui.window.RequestsToggle(status, onToggle = {}) },
                                    )
                                }
                            }
                        }
                    }
                    onNodeWithContentDescription("Verzoeken: open, laatste ronde of dicht").performClick()
                    waitForIdle()
                    val shot = onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage()
                    ImageIO.write(shot, "png", out.resolve("requests-button-$mode-${if (dark) "dark" else "light"}.png").toFile())
                }
            }
        }
    }

    /** Settings with Start with Windows: on, not installed, switched off in Task Manager; dark and light. */
    @Test
    fun settingsStartup() {
        if (out == null) return
        dutch {
            for (state in listOf(
                nl.diments.requestify.desktop.AutostartState.On,
                nl.diments.requestify.desktop.AutostartState.Unavailable,
                nl.diments.requestify.desktop.AutostartState.DisabledInTaskManager,
            )) for (dark in listOf(true, false)) {
                val dir = createTempDirectory("requestify-render")
                val settings = nl.diments.requestify.core.settings.SettingsStore(
                    nl.diments.requestify.core.storage.JsonFileStore(dir.resolve("settings.json"), nl.diments.requestify.core.settings.Settings.serializer()) {
                        nl.diments.requestify.core.settings.Settings()
                    },
                    nl.diments.requestify.core.storage.inCallerSaveContext(),
                )
                val autostart = object : nl.diments.requestify.desktop.Autostart {
                    override fun state() = state
                    override fun enable() = true
                    override fun disable() = true
                    override fun repairPath() {}
                }
                runDesktopComposeUiTest(width = 900, height = 900) {
                    setContent {
                        nl.diments.requestify.ui.theme.RequestifyTheme(nl.diments.requestify.ui.theme.BrandSeed, dark) {
                            androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.surface) {
                                nl.diments.requestify.ui.settings.SettingsScreen(settings, autostart)
                            }
                        }
                    }
                    Thread.sleep(300)
                    waitForIdle()
                    capture("settings-startup-${state.name}-${if (dark) "dark" else "light"}")
                }
            }
        }
    }

    /** Settings → Overlay voor OBS: off, on, and with its port taken; Dutch, dark and light. */
    @Test
    fun settingsOverlay() {
        if (out == null) return
        val states = mapOf(
            "off" to nl.diments.requestify.core.overlay.OverlayStatus.Off,
            "on" to nl.diments.requestify.core.overlay.OverlayStatus.Running(43822),
            "port-taken" to nl.diments.requestify.core.overlay.OverlayStatus.PortTaken(43822),
        )
        dutch {
            for ((name, status) in states) for (dark in listOf(true, false)) {
                val dir = createTempDirectory("requestify-render")
                val store = nl.diments.requestify.core.settings.SettingsStore(
                    nl.diments.requestify.core.storage.JsonFileStore(dir.resolve("settings.json"), nl.diments.requestify.core.settings.Settings.serializer()) {
                        nl.diments.requestify.core.settings.Settings()
                    },
                    nl.diments.requestify.core.storage.inCallerSaveContext(),
                )
                store.tryUpdate { it.copy(overlay = nl.diments.requestify.core.settings.OverlaySettings(enabled = name != "off")) }
                val vm = nl.diments.requestify.ui.settings.OverlaySetupViewModel(store, kotlinx.coroutines.flow.MutableStateFlow(status), retry = {}, openUrl = {})
                runDesktopComposeUiTest(width = 780, height = if (name == "off") 260 else 1220) {
                    setContent {
                        nl.diments.requestify.ui.theme.RequestifyTheme(nl.diments.requestify.ui.theme.BrandSeed, dark) {
                            androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.surface) {
                                nl.diments.requestify.ui.settings.OverlayCard(vm)
                            }
                        }
                    }
                    waitForIdle()
                    capture("settings-overlay-$name-${if (dark) "dark" else "light"}")
                }
            }
        }
    }

    /** The title-bar chip with a DonoLink key that expires in 6 days. */
    @Test
    fun keyExpiringChip() {
        if (out == null) return
        dutch {
            val problem = nl.diments.requestify.core.health.ConnectionProblem.Donation(
                nl.diments.requestify.core.settings.DonationSourceKind.DonoLink,
                nl.diments.requestify.core.health.DonationProblem.KeyExpiring,
                System.currentTimeMillis() + 6 * 24 * 3_600_000L + 3_600_000L,
            )
            runDesktopComposeUiTest(width = 620, height = 56) {
                setContent {
                    nl.diments.requestify.ui.theme.RequestifyTheme(nl.diments.requestify.ui.theme.BrandSeed, true) {
                        androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.surface) {
                            nl.diments.requestify.ui.window.TitleBar(problems = listOf(problem))
                        }
                    }
                }
                waitForIdle()
                capture("chip-key-expiring")
            }
        }
    }

    @Test
    fun narrowBanners() {
        if (out == null) return
        dutch {
            for (dark in listOf(true, false)) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val dataDir = createTempDirectory("requestify-render").resolve("blocker").createFile()
                try {
                    runDesktopComposeUiTest(width = 720, height = 640) {
                        val graph = AppGraph(AppPaths(dataDir), InMemorySecretStore(), MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }, scope)
                        graph.settings.tryUpdate { it.copy(darkMode = if (dark) DarkMode.Dark else DarkMode.Light) }
                        setContent { AppScaffold(graph) }
                        waitUntil(timeoutMillis = 5_000) { graph.saveHealth.problems.value.isNotEmpty() }
                        waitForIdle()
                        capture("narrow-banner-${if (dark) "dark" else "light"}")
                    }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun saveBanner() {
        if (out == null) return
        dutch {
            for (dark in listOf(true, false)) for ((width, height) in listOf(1180 to 760, 720 to 640)) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                // A file where the data folder should be: every save fails.
                val dataDir = createTempDirectory("requestify-render").resolve("blocker").createFile()
                try {
                    runDesktopComposeUiTest(width = width, height = height) {
                        val graph = AppGraph(AppPaths(dataDir), InMemorySecretStore(), MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }, scope)
                        graph.settings.tryUpdate { it.copy(darkMode = if (dark) DarkMode.Dark else DarkMode.Light) }
                        setContent { AppScaffold(graph) }
                        waitUntil(timeoutMillis = 5_000) { graph.saveHealth.problems.value.isNotEmpty() }
                        waitForIdle()
                        capture("save-banner-${if (dark) "dark" else "light"}-$width")
                    }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    /** Settings → Over Requestify in each update state, Dutch, dark and light. */
    @Test
    fun aboutStates() {
        if (out == null) return
        val page = "https://github.com/DIMENTS/Requestify/releases/tag/v0.2.1"
        val v021 = nl.diments.requestify.core.update.AppVersion(0, 2, 1)
        val states = listOf(
            "uptodate" to (nl.diments.requestify.core.update.UpdateState.UpToDate(0) to true),
            "ready" to (nl.diments.requestify.core.update.UpdateState.Ready(v021, "notes", page) to true),
            "ready-live" to (nl.diments.requestify.core.update.UpdateState.Ready(v021, "notes", page) to false),
            "failed" to (nl.diments.requestify.core.update.UpdateState.InstallFailed(v021, page) to true),
            "checkfailed" to (nl.diments.requestify.core.update.UpdateState.CheckFailed(manual = true) to true),
        )
        dutch {
            for ((name, value) in states) for (dark in listOf(true, false)) {
                runDesktopComposeUiTest(width = 900, height = 520) {
                    setContent {
                        nl.diments.requestify.ui.theme.RequestifyTheme(nl.diments.requestify.ui.theme.BrandSeed, dark) {
                            androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.surface) {
                                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.padding(nl.diments.requestify.ui.theme.Spacing.xl)) {
                                    nl.diments.requestify.ui.settings.AboutCard("0.2.0", value.first, value.second, hasWizard = true, actions = nl.diments.requestify.ui.settings.AboutActions())
                                }
                            }
                        }
                    }
                    waitForIdle()
                    capture("about-$name-${if (dark) "dark" else "light"}")
                }
            }
        }
    }

    /** Home after an update, with its card, and the rail's dot while the next one waits; Dutch, dark and light. */
    @Test
    fun updatedCardAndDot() {
        if (out == null) return
        dutch {
            for (dark in listOf(true, false)) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val dir = createTempDirectory("requestify-render")
                val store = nl.diments.requestify.core.update.UpdateStore(dir.resolve("updates"))
                store.saveJustUpdated(nl.diments.requestify.core.update.JustUpdated("0.2.0", "0.2.1", "## Nieuw\n- Een **welkomstwizard**\n- Requestify werkt zichzelf bij"))
                store.savePending(nl.diments.requestify.core.update.PendingUpdate("0.2.2", "Requestify-0.2.2.msi", "ab", "", ""))
                try {
                    runDesktopComposeUiTest(width = 1180, height = 760) {
                        val graph = AppGraph(
                            AppPaths(dir, updatesDir = dir.resolve("updates")), InMemorySecretStore(),
                            MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }, scope,
                            runningVersion = nl.diments.requestify.core.update.AppVersion(0, 2, 1),
                        )
                        graph.settings.tryUpdate {
                            it.copy(darkMode = if (dark) DarkMode.Dark else DarkMode.Light, spotifyClientId = "0123456789abcdef0123456789abcdef")
                        }
                        setContent { AppScaffold(graph, openOn = nl.diments.requestify.ui.Destination.Home) }
                        Thread.sleep(500)
                        waitForIdle()
                        capture("updated-card-${if (dark) "dark" else "light"}")
                    }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    /** Connections with the platform logos; Dutch, dark and light. */
    @Test
    fun connections() {
        if (out == null) return
        dutch {
            for (dark in listOf(true, false)) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val dir = createTempDirectory("requestify-render")
                try {
                    runDesktopComposeUiTest(width = 1180, height = 1500) {
                        val graph = AppGraph(AppPaths(dir), InMemorySecretStore(), MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }, scope)
                        graph.settings.tryUpdate { it.copy(darkMode = if (dark) DarkMode.Dark else DarkMode.Light) }
                        setContent { AppScaffold(graph, openOn = nl.diments.requestify.ui.Destination.Connections) }
                        Thread.sleep(300)
                        waitForIdle()
                        capture("connections-${if (dark) "dark" else "light"}")
                    }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    /** Every welcome-wizard card, Dutch, dark and light, at the default and the minimum window size. */
    @Test
    fun wizardCards() {
        if (out == null) return
        dutch {
            for (dark in listOf(true, false)) for ((width, height) in listOf(1180 to 760, 720 to 640)) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val dir = createTempDirectory("requestify-render")
                try {
                    runDesktopComposeUiTest(width = width, height = height) {
                        val graph = AppGraph(
                            AppPaths(dir, updatesDir = dir.resolve("updates")), InMemorySecretStore(),
                            MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }, scope, welcomeWizard = true,
                        )
                        graph.settings.tryUpdate { it.copy(darkMode = if (dark) DarkMode.Dark else DarkMode.Light) }
                        setContent { AppScaffold(graph) }
                        val suffix = "${if (dark) "dark" else "light"}-$width"
                        fun shot(name: String) {
                            Thread.sleep(400)
                            waitForIdle()
                            capture("wizard-$name-$suffix")
                        }
                        shot("1-welcome")
                        graph.welcome.begin()
                        shot("2-spotify")
                        graph.welcome.later()
                        shot("3-twitch")
                        graph.welcome.later()
                        shot("4-donations")
                        graph.welcome.later()
                        shot("5-done")
                    }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    /** Moments of the wizard's motion on a paused clock: a card coming in, the confetti, the logo landing, Klaar. */
    @Test
    fun wizardMotionFrames() {
        if (out == null) return
        dutch {
            for (dark in listOf(true, false)) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val dir = createTempDirectory("requestify-render")
                val spotify = kotlinx.coroutines.flow.MutableStateFlow(false)
                val twitch = kotlinx.coroutines.flow.MutableStateFlow(false)
                val donations = kotlinx.coroutines.flow.MutableStateFlow(false)
                try {
                    runDesktopComposeUiTest(width = 1180, height = 760) {
                        val graph = AppGraph(AppPaths(dir, updatesDir = dir.resolve("updates")), InMemorySecretStore(), MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }, scope)
                        graph.settings.tryUpdate { it.copy(darkMode = if (dark) DarkMode.Dark else DarkMode.Light) }
                        val vm = nl.diments.requestify.ui.welcome.WelcomeWizardViewModel(graph.settings, spotify, twitch, donations, scope)
                        mainClock.autoAdvance = false
                        setContent {
                            nl.diments.requestify.ui.theme.RequestifyTheme(nl.diments.requestify.ui.theme.BrandSeed, dark) {
                                androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.surface) {
                                    nl.diments.requestify.ui.welcome.WelcomeWizard(vm, graph.spotifySetup, graph.twitchSetup, graph.donationsSetup)
                                }
                            }
                        }
                        val suffix = if (dark) "dark" else "light"
                        fun at(ms: Long, name: String) {
                            mainClock.advanceTimeBy(ms)
                            capture("motion-$name-$suffix")
                        }
                        at(1_500, "1-welcome")
                        vm.begin()
                        at(120, "2-card-coming-in")
                        at(1_000, "3-spotify")
                        spotify.value = true
                        at(350, "4-confetti")
                        at(500, "5-logo-landing")
                        at(2_000, "6-twitch")
                        twitch.value = true
                        at(2_200, "7-donations")
                        vm.later()
                        at(600, "8-done")
                    }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    /** The bot section of the Twitch card in each of its states, and the chat extras switched on; Dutch, dark. */
    @Test
    fun botSection() {
        if (out == null) return
        val streamer = nl.diments.requestify.core.settings.TwitchAccount("42", "diments", "DIMENTS", "affiliate")
        val bot = nl.diments.requestify.core.settings.TwitchAccount("7", "mijnbot", "MijnBot")
        fun shot(
            name: String,
            botAccount: nl.diments.requestify.core.settings.TwitchAccount?,
            botLoggedIn: Boolean = botAccount != null,
            ready: (nl.diments.requestify.ui.setup.TwitchSetupParts) -> Boolean = { true },
            setup: (nl.diments.requestify.ui.setup.TwitchSetupParts) -> Unit = {},
        ) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val dir = createTempDirectory("requestify-render")
            try {
                runDesktopComposeUiTest(width = 900, height = 1100) {
                    val p = nl.diments.requestify.ui.setup.TwitchSetupParts(
                        dir,
                        scope,
                        nl.diments.requestify.core.twitch.FakeTwitch(),
                        loggedIn = true,
                        account = streamer,
                        botAccount = botAccount,
                        botLoggedIn = botLoggedIn,
                    )
                    setup(p)
                    setContent {
                        nl.diments.requestify.ui.theme.RequestifyTheme(nl.diments.requestify.ui.theme.BrandSeed, dark = true) {
                            nl.diments.requestify.ui.setup.TwitchCard(p.vm, p.botVm)
                        }
                    }
                    waitUntil(timeoutMillis = 15_000) { ready(p) }
                    Thread.sleep(300)
                    waitForIdle()
                    capture("bot-$name")
                }
            } finally {
                scope.cancel()
            }
        }
        dutch {
            shot("not-connected", null)
            shot("chat-extras-on", null) {
                it.vm.onSongStartPing(true)
                it.vm.onVoteSkipEnabled(true)
            }
            shot("code", null, ready = { it.botVm.login.value is nl.diments.requestify.ui.setup.TwitchLoginState.ShowingCode }) {
                it.twitch.pendingPolls = Int.MAX_VALUE
                it.botVm.onConnect()
            }
            // The browser was logged in as the streamer: Twitch answers with the streamer's own account.
            shot("own-account", null, ready = { it.botVm.login.value == nl.diments.requestify.ui.setup.TwitchLoginState.OwnAccount }) {
                it.twitch.pendingPolls = 0
                it.botVm.onConnect()
            }
            shot("connected-tip", bot) {
                kotlinx.coroutines.runBlocking { it.bot.checkModerator() }
                it.bot.onDropped(nl.diments.requestify.core.twitch.DropReason("followers_only_mode", "Alleen volgers mogen chatten"))
            }
            shot("connected-moderator", bot) {
                it.twitch.moderatedChannels += "42"
                kotlinx.coroutines.runBlocking { it.bot.checkModerator() }
            }
            shot("dead-login", bot, botLoggedIn = false)
        }
    }
}
