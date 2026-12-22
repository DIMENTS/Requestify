package nl.diments.requestify.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.toArgb
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import com.materialkolor.hct.Hct
import com.materialkolor.ktx.themeColorOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Best colours below this HCT chroma are effectively grey and give no useful seed. */
const val MIN_SEED_CHROMA = 15.0

/** Album art is scaled down to this many pixels per side before its seed colour is picked. */
private const val SEED_ART_SIZE_PX = 128

/** Pure function on pixels: safe off the UI thread. Null when the art has no usable colour. */
fun albumSeedFrom(image: ImageBitmap): Color? {
    val best = image.themeColorOrNull(filter = true, maxColors = 128) ?: return null
    return best.takeIf { Hct.fromInt(it.toArgb()).chroma >= MIN_SEED_CHROMA }
}

/**
 * The seed of the album art at [url], loaded through the app's image cache and picked off the caller's thread. Needs no
 * window. Null when the art cannot be loaded or has no usable colour.
 */
suspend fun albumSeedOf(url: String, context: PlatformContext = PlatformContext.INSTANCE): Color? {
    val request = ImageRequest.Builder(context).data(url).size(SEED_ART_SIZE_PX).build()
    val image = (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image ?: return null
    return withContext(Dispatchers.Default) { albumSeedFrom(image.toBitmap().asComposeImageBitmap()) }
}

/**
 * The seed [pick] finds for new album art; when picking fails (e.g. art that cannot be decoded), [previous] stays,
 * so a bad image never takes the window down.
 */
suspend fun albumSeedOrPrevious(previous: Color?, pick: suspend () -> Color?): Color? = try {
    pick()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    previous
}

