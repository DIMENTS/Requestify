package nl.diments.requestify.core.donations.streamelements

import nl.diments.requestify.core.settings.SettingsStore

/**
 * Saves the currency [channelId] takes tips in now: the one the minimum is in. No currency in the answer clears a saved
 * one; a failed lookup keeps it.
 */
suspend fun StreamElementsApi.refreshCurrency(channelId: String, settings: SettingsStore) {
    val found = (channelCurrency(channelId) as? SeResult.Ok ?: return).value
    if (found == settings.settings.value.donations.streamElementsCurrency) return
    settings.tryUpdate { it.copy(donations = it.donations.copy(streamElementsCurrency = found)) }
}
