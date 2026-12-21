package nl.diments.requestify.core.donations

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nl.diments.requestify.core.settings.DonationSourceKind
import nl.diments.requestify.core.settings.SettingsStore

/**
 * Runs exactly the donation source the settings name, for the app's whole life (with or without Twitch). Switching
 * stops the old source before the new one starts. [health] is the chosen source's health; [DonationHealth]'s default
 * while none is chosen.
 */
class DonationSources(
    private val settings: SettingsStore,
    private val donoLink: () -> DonationSource,
    private val streamElements: () -> DonationSource,
    private val scope: CoroutineScope,
    /** True while the saved keys could not be read yet: a source then finds none and stops. */
    private val keysUnread: StateFlow<Boolean> = MutableStateFlow(false),
) {
    private val lock = Any()
    private val built = HashMap<DonationSourceKind, DonationSource>()
    private val _health = MutableStateFlow(DonationHealth())
    val health: StateFlow<DonationHealth> = _health.asStateFlow()

    // Guarded by [lock].
    private var follower: Job? = null
    private var current: DonationSource? = null
    private var healthJob: Job? = null

    fun start() {
        synchronized(lock) {
            if (follower?.isActive == true) return
            follower = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (keysUnread.value) launch(start = CoroutineStart.UNDISPATCHED) { startAgainOnceKeysAreRead() }
                settings.settings.map { it.donations.source }.distinctUntilChanged().collect(::switchTo)
            }
        }
    }

    /**
     * The app closes: no source runs any more. [health] stays what it was, so nobody (the Log) takes this for a
     * connection that came back or for a source the streamer switched off.
     */
    fun stop() {
        synchronized(lock) {
            follower?.cancel()
            follower = null
            stopCurrent()
        }
    }

    /**
     * A new key or token was saved: the running source starts again with it (a refused or missing key stopped it). Its
     * cursor is kept: the source was on, so what came in meanwhile is caught up.
     */
    fun restartCurrent() {
        synchronized(lock) {
            val source = current ?: return
            source.stop()
            source.start()
        }
    }

    /** Only a source that found no key: a working one keeps its connection. */
    private suspend fun startAgainOnceKeysAreRead() {
        keysUnread.first { !it }
        // It may have looked just before, and say so only now.
        val settled = health.first { it.status != DonationStatus.Connecting }
        if (settled.status == DonationStatus.NoKey) restartCurrent()
    }

    private fun switchTo(kind: DonationSourceKind) {
        synchronized(lock) {
            stopCurrent()
            _health.value = DonationHealth()
            if (kind == DonationSourceKind.None) return
            val source = built.getOrPut(kind) { if (kind == DonationSourceKind.DonoLink) donoLink() else streamElements() }
            current = source
            healthJob = scope.launch(start = CoroutineStart.UNDISPATCHED) { source.health.collect { _health.value = it } }
            source.start()
        }
    }

    /** Caller holds [lock]. */
    private fun stopCurrent() {
        healthJob?.cancel()
        healthJob = null
        current?.stop()
        current = null
    }
}
