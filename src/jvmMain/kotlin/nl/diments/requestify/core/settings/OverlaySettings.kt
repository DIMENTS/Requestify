package nl.diments.requestify.core.settings

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * How the OBS overlay looks. Saved (and sent to the page) under these names: never change them. The page is drawn for a
 * browser source of [width] by [height], and scales with any other size.
 */
@Serializable
enum class OverlayLayout(val width: Int, val height: Int) {
    @SerialName("compact") Compact(480, 120),
    @SerialName("large") Large(440, 640),
}

/** When the OBS overlay shows. Saved (and sent to the page) under these names: never change them. */
@Serializable
enum class OverlayVisibility {
    /** While a song plays. */
    @SerialName("always") Always,

    /** The first seconds of every new song. */
    @SerialName("per_song") PerSong,
}

/** The overlay for OBS: a local page with the song that plays. Off until the streamer wants it. */
@Serializable
data class OverlaySettings(
    val enabled: Boolean = false,
    val layout: OverlayLayout = OverlayLayout.Compact,
    val visibility: OverlayVisibility = OverlayVisibility.Always,
    /** The next requests show too. */
    val showNext: Boolean = false,
    /** Requests from a donation (DonoLink, StreamElements) show no name: donors type it themselves. */
    val hideDonorNames: Boolean = false,
)
