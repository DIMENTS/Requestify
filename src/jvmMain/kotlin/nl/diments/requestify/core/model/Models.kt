package nl.diments.requestify.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class Track(
    val id: String,
    val uri: String,
    val name: String,
    val artists: List<String>,
    val durationMs: Long,
    val explicit: Boolean,
    val albumArtUrl: String?,
    /** Spotify's artist ids, parallel to [artists]; empty for tracks saved before they were kept. */
    val artistIds: List<String> = emptyList(),
    /** Whether Spotify says the track can be played in the streamer's market. Not saved: true when read back. */
    @Transient val isPlayable: Boolean = true,
)

@Serializable
enum class RequestSource { MANUAL, CHAT, CHANNEL_POINTS, BITS, STREAMELEMENTS, DONOLINK }

/** Saved in queue.json under the stable names below: never change them, or saved paid requests are lost. */
@Serializable
sealed interface Payment {
    @Serializable
    @SerialName("bits")
    data class Bits(val count: Int) : Payment

    @Serializable
    @SerialName("money")
    data class Money(val amountCents: Long, val currency: String) : Payment
}

@Serializable
data class Requester(val displayName: String, val login: String? = null, val twitchUserId: String? = null)

@Serializable
data class Request(
    val id: String,
    val track: Track,
    val requester: Requester,
    val source: RequestSource,
    val payment: Payment?,
    val createdAtEpochMs: Long,
    val sourceRef: String? = null,
    /** "Add anyway": the streamer let it in past the rules. */
    val rulesWaived: Boolean = false,
    /** The id it came in under, for a request that was put back in the queue under a new [id]. */
    val originId: String? = null,
) {
    val isPaid: Boolean get() = payment != null

    /** The id it came in under. However often it is put back, it stays one request, with one row in the Log and one payment. */
    val origin: String get() = originId ?: id

    /** Whether this is the request with [id], or that one put back. */
    fun hasId(id: String): Boolean = id == this.id || id == originId
}

/** A request the rules apply to: not the streamer's own add, and not one let in anyway. */
val Request.isViewerRequest: Boolean get() = source != RequestSource.MANUAL && !rulesWaived

/** A viewer's request that was not paid for: from chat or with Channel Points. */
val Request.isFreeViewerRequest: Boolean
    get() = payment == null && (source == RequestSource.CHAT || source == RequestSource.CHANNEL_POINTS)
