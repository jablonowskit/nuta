package app.nuta.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun rememberCoverColor(url: String?): Color? {
    val context = LocalPlatformContext.current
    val loadCovers = LocalLoadCovers.current
    val color by produceState<Color?>(null, url, loadCovers) {
        if (url == null || !loadCovers) { value = null; return@produceState }
        // Ten sam ImageLoader co AsyncImage — miniatura zwykle już jest w cache'u.
        val request = ImageRequest.Builder(context).data(url).size(48).build()
        val result = SingletonImageLoader.get(context).execute(request) as? SuccessResult
        value = result?.let {
            withContext(Dispatchers.Default) {
                val bitmap = it.image.toBitmap()
                averageCoverColor(IntArray(bitmap.width * bitmap.height) { i -> bitmap.getColor(i % bitmap.width, i / bitmap.width) })
            }
        }
    }
    return color
}

@Composable
actual fun PlatformRemoteImage(url: String, description: String?, modifier: Modifier, fit: Boolean) {
    AsyncImage(
        model = url,
        contentDescription = description,
        contentScale = if (fit) ContentScale.Fit else ContentScale.Crop,
        modifier = modifier,
    )
}
