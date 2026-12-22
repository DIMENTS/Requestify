package nl.diments.requestify.core.donations

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import nl.diments.requestify.core.settings.DonationSourceKind
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.PersistedState
import nl.diments.requestify.core.storage.SaveContext
import nl.diments.requestify.core.storage.SaveProblem

/**
 * How far a donation source has read: everything recorded before [since] (ISO-8601 UTC) is handled, and so are the
 * items recorded exactly at [since] whose ids are in [seenAtSince] (the platform's `since` is inclusive, so only
 * those can come back).
 */
@Serializable
data class DonationCursor(val since: String, val seenAtSince: Set<String> = emptySet())

/** Saved in donations.json; new fields need defaults. */
@Serializable
data class DonationCursors(val donoLink: DonationCursor? = null, val streamElements: DonationCursor? = null)

/** Each donation source's [DonationCursor], kept across restarts. */
class DonationCursorStore(file: JsonFileStore<DonationCursors>, context: SaveContext) {
    private val state = PersistedState(file, context) { DonationCursors() }

    /**
     * What [resetToNow] asked for while the file could not be read: newer than whatever the file turns out to hold, so
     * the next [get] after that saves it. Guarded by this.
     */
    private val resets = HashMap<DonationSourceKind, DonationCursor>()

    /**
     * True while donations.json could not be read (yet): [get] then finds nothing, which does not mean that nothing was
     * saved. The saved cursors are in place before this turns false.
     */
    val loadFailed: StateFlow<Boolean> get() = state.loadFailed

    /** Set while the file cannot be saved (the change stays and is retried). */
    val saveProblem: StateFlow<SaveProblem?> get() = state.saveProblem

    /** Returns once every change made before this call is on disk. */
    suspend fun awaitSaved() = state.awaitSaved()

    /** [awaitSaved] with a deadline: true when everything was saved in time. */
    suspend fun flush(timeoutMs: Long): Boolean = state.flush(timeoutMs)

    @Synchronized
    fun get(kind: DonationSourceKind): DonationCursor? {
        resets[kind]?.let { save(kind, it) }
        return when (kind) {
            DonationSourceKind.DonoLink -> state.value.value.donoLink
            DonationSourceKind.StreamElements -> state.value.value.streamElements
            DonationSourceKind.None -> null
        }
    }

    /**
     * False, with nothing kept, only while donations.json could not be read yet ([loadFailed]). A source must look at
     * the saved cursor first once it can be: what it has itself by then may skip what came in while the app was off.
     */
    @Synchronized
    fun save(kind: DonationSourceKind, cursor: DonationCursor): Boolean = state.change { all ->
        when (kind) {
            DonationSourceKind.DonoLink -> all.copy(donoLink = cursor)
            DonationSourceKind.StreamElements -> all.copy(streamElements = cursor)
            DonationSourceKind.None -> all
        }
    }.also { saved -> if (saved) resets.remove(kind) }

    /**
     * The streamer switched [kind] on: it starts at [nowIso], and nothing from while it was off is picked up. False
     * while donations.json could not be read yet; it is then applied as soon as it can be.
     */
    @Synchronized
    fun resetToNow(kind: DonationSourceKind, nowIso: String): Boolean {
        val now = DonationCursor(nowIso)
        return save(kind, now).also { saved -> if (!saved) resets[kind] = now }
    }
}
