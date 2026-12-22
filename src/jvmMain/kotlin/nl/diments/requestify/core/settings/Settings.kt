package nl.diments.requestify.core.settings

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import nl.diments.requestify.core.rules.Rules
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.PersistedState
import nl.diments.requestify.core.storage.SaveContext
import nl.diments.requestify.core.storage.SaveProblem

@Serializable
data class Settings(
    val spotifyClientId: String? = null,
    val themeMode: ThemeMode = ThemeMode.Album,
    val darkMode: DarkMode = DarkMode.System,
    val language: AppLanguage = AppLanguage.System,
    val paidPriority: Boolean = true,
    val rules: Rules = Rules(),
    val twitch: TwitchSettings = TwitchSettings(),
    val donations: DonationSettings = DonationSettings(),
    /** The DonoLink expiry step last notified, so a restart does not notify it again. */
    val keyExpiryNotified: KeyExpiryNotice? = null,
    /** Start with Windows, as the streamer chose; null: never chosen (the installed app then turns it on once). */
    val startWithWindows: Boolean? = null,
    /** The hint "Requestify keeps running in the system tray" was shown (the first time the window was closed). */
    val closeHintShown: Boolean = false,
    /** The version whose "Bijgewerkt" card the streamer closed: it never shows again for that version. */
    val lastUpdateCardVersion: String? = null,
    /** The welcome wizard was finished or skipped (or was not needed: Requestify was set up before it existed). */
    val welcomeDone: Boolean = false,
    /** The wizard's card when the window closed halfway: it resumes there. Null: not started, or done. */
    val welcomeStep: WizardStep? = null,
    /** The overlay for OBS. */
    val overlay: OverlaySettings = OverlaySettings(),
    /** The colour (ARGB) of the last [ThemeMode.Custom], kept while the album art sets the colours. Null: none yet. */
    val lastCustomSeed: Int? = null,
)

/** The welcome wizard's cards, in order. Names are stable (kept in settings.json). */
@Serializable
enum class WizardStep {
    @SerialName("welcome") Welcome,
    @SerialName("spotify") Spotify,
    @SerialName("twitch") Twitch,
    @SerialName("donations") Donations,
    @SerialName("done") Done,
}

/** A DonoLink key that expires at [expiresAtEpochMs] was notified at [stage]: 7 (within a week) or 1 (its last day). */
@Serializable
data class KeyExpiryNotice(val expiresAtEpochMs: Long, val stage: Int)

/** Saved in settings.json under the stable names below: never change them, or saved settings are lost. */
@Serializable
sealed interface ThemeMode {
    @Serializable
    @SerialName("album")
    data object Album : ThemeMode

    @Serializable
    @SerialName("custom")
    data class Custom(val seedArgb: Int) : ThemeMode
}

@Serializable
enum class DarkMode { System, Light, Dark }

@Serializable
enum class AppLanguage { System, English, Dutch }

/**
 * The app's settings ([PersistedState]): a change applies at once and is saved in the background. When the saved file
 * cannot be read at start (e.g. another program holds it), the app runs on the defaults and [loadFailed] is true; the
 * file is read again in the background, and the defaults are never written over it.
 */
class SettingsStore(file: JsonFileStore<Settings>, context: SaveContext) {
    private val state = PersistedState(file, context) { Settings() }

    val settings: StateFlow<Settings> get() = state.value

    /** True while the saved settings could not be read and the defaults are used instead. */
    val loadFailed: StateFlow<Boolean> get() = state.loadFailed

    /** Set while settings.json cannot be saved. */
    val saveProblem: StateFlow<SaveProblem?> get() = state.saveProblem

    /**
     * Applies [f] at once (saved in the background). False, with nothing changed, while the saved settings could not be
     * read yet: every caller handles that (nothing throws).
     */
    fun tryUpdate(f: (Settings) -> Settings): Boolean = state.change(f)

    /** Returns once every change made before this call is on disk. */
    suspend fun awaitSaved() = state.awaitSaved()

    /** [awaitSaved] with a deadline: true when everything was saved in time. */
    suspend fun flush(timeoutMs: Long): Boolean = state.flush(timeoutMs)
}
