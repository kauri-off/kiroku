package io.github.kauri_off.kiroku.design.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import coil3.Extras
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.AsyncImage
import coil3.compose.AsyncImageModelEqualityDelegate
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalAsyncImageModelEqualityDelegate
import coil3.compose.LocalPlatformContext
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import io.github.kauri_off.kiroku.design.theme.Sizes

internal val LocalRouteImages = staticCompositionLocalOf<ImageLoader?> { null }
internal val LocalAwaitingImageSession = compositionLocalOf { false }

@Composable
internal fun routeImages(loader: ImageLoader?): ProvidedValue<ImageLoader?> {
    val current = remember { mutableStateOf<ImageLoader?>(null) }
    val initial = remember { LocalRouteImages providesComputed { current.value } }
    val binding =
        remember(loader) {
            val previous = Snapshot.withoutReadObservation { current.value }
            if (previous == null) initial else LocalRouteImages provides loader
        }
    current.value = loader
    return binding
}

@Composable
internal fun routeImageLoader(): ImageLoader? {
    if (LocalAwaitingImageSession.current) return null
    return LocalRouteImages.current ?: SingletonImageLoader.get(LocalPlatformContext.current)
}

enum class PosterSize(
    val width: Dp,
    val height: Dp,
) {
    Row(Sizes.posterRow, Sizes.posterRowHeight),
    Strip(Sizes.posterStrip, Sizes.posterStrip * 3 / 2),
    Header(Sizes.posterHeader, Sizes.posterHeader * 3 / 2),
    Hero(Sizes.posterHero, Sizes.posterHero * 3 / 2),
}

// A strip poster grows with the font scale, as its card does; a row poster shrinks with it, to leave its text room.
@Composable
internal fun PosterSize.scale(): Float {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    return when (this) {
        PosterSize.Strip -> fontScale
        PosterSize.Row -> (1f / fontScale).coerceAtLeast(Sizes.posterRowNarrowest / width)
        PosterSize.Header, PosterSize.Hero -> 1f
    }
}

@Composable
internal fun PosterSize.scaledWidth(): Dp = width * scale()

// An image cropped to its size on a surface-coloured placeholder; for [large], [url]'s picture stands in or falls back.
@Composable
fun Poster(
    url: String?,
    size: PosterSize,
    modifier: Modifier = Modifier,
    large: String? = null,
    retryKey: Any? = null,
    rowKey: Long? = null,
) {
    val scale = size.scale()
    val surface = MaterialTheme.colorScheme.surfaceContainerHighest
    val drawn =
        modifier
            .size(size.width * scale, size.height * scale)
            .clip(MaterialTheme.shapes.medium)
            .background(surface)
    val loader = routeImageLoader() ?: return Spacer(drawn)
    val row = rowKey.takeIf { url != null && large == null }
    key(loader, row ?: url, large) {
        val retry = if (retryKey != null && (url != null || large != null)) remember(url) { PosterRetry(retryKey) } else null
        if (retry != null) SideEffect { retry.refresh(retryKey) }
        if (large == null) {
            MediumPoster(url, drawn, loader, retry, keepPrevious = row != null)
        } else {
            LargePoster(url, large, drawn, loader, retry)
        }
    }
}

private class PosterRetry(
    private var refreshKey: Any?,
) {
    var generation by mutableIntStateOf(0)
        private set
    private var preferredFailed: Boolean? = null
    private var pending = false

    fun refresh(next: Any?) {
        if (next == refreshKey) return
        refreshKey = next
        pending = preferredFailed != false
        retryFailed()
    }

    fun started() {
        preferredFailed = null
    }

    fun finished(preferredFailed: Boolean) {
        this.preferredFailed = preferredFailed
        if (!preferredFailed) pending = false
        retryFailed()
    }

    private fun retryFailed() {
        if (!pending || preferredFailed != true) return
        pending = false
        preferredFailed = null
        Snapshot.withMutableSnapshot { generation++ }
    }
}

@Composable
private fun MediumPoster(
    url: String?,
    modifier: Modifier,
    loader: ImageLoader,
    retry: PosterRetry?,
    keepPrevious: Boolean,
) {
    val surface = MaterialTheme.colorScheme.surfaceContainerHighest
    val scope = rememberCoroutineScope()
    val motionScheme = MaterialTheme.motionScheme
    val fade = remember(surface, motionScheme, scope) { PosterFade(ColorPainter(surface), motionScheme, scope, row = keepPrevious) }
    key(url, retry?.generation) {
        AsyncImage(
            url,
            null,
            loader,
            modifier,
            transform = fade,
            onState =
                retry?.let { attempt ->
                    { state ->
                        when (state) {
                            is AsyncImagePainter.State.Loading -> attempt.started()
                            is AsyncImagePainter.State.Success -> attempt.finished(preferredFailed = false)
                            is AsyncImagePainter.State.Error -> attempt.finished(preferredFailed = true)
                            AsyncImagePainter.State.Empty -> Unit
                        }
                    }
                },
            contentScale = ContentScale.Crop,
        )
    }
}

@OptIn(ExperimentalCoilApi::class)
@Composable
private fun LargePoster(
    url: String?,
    large: String,
    modifier: Modifier,
    loader: ImageLoader,
    retry: PosterRetry?,
) {
    val context = LocalPlatformContext.current
    val scope = rememberCoroutineScope()
    val motionScheme = MaterialTheme.motionScheme
    val generation = retry?.generation ?: 0
    val fallback = remember(generation) { mutableStateOf(false) }
    val useMedium = fallback.value
    val model =
        remember(context, loader, url, large, generation, useMedium) {
            if (useMedium) {
                url
            } else {
                ImageRequest
                    .Builder(context)
                    .data(large)
                    .placeholderMemoryCacheKey(url)
                    .error { url?.let { loader.memoryCache?.get(MemoryCache.Key(it))?.image } }
                    .apply { extras[posterRequestAttempt] = generation }
                    .build()
            }
        }
    val fade = remember(motionScheme, scope, retry) { PosterFade(null, motionScheme, scope) { (retry?.generation ?: 0) > 0 } }
    // Coil's default equality ignores the request extra that distinguishes retry attempts.
    val equality = if (retry != null) AsyncImageModelEqualityDelegate.AllProperties else AsyncImageModelEqualityDelegate.Default
    CompositionLocalProvider(LocalAsyncImageModelEqualityDelegate provides equality) {
        AsyncImage(
            model,
            null,
            loader,
            modifier,
            transform = fade,
            onState = { state ->
                when (state) {
                    is AsyncImagePainter.State.Loading -> retry?.started()
                    is AsyncImagePainter.State.Success -> retry?.finished(preferredFailed = useMedium)
                    is AsyncImagePainter.State.Error ->
                        if (!useMedium && state.painter == null && url != null) {
                            Snapshot.withMutableSnapshot { fallback.value = true }
                        } else {
                            retry?.finished(preferredFailed = true)
                        }
                    AsyncImagePainter.State.Empty -> Unit
                }
            },
            contentScale = ContentScale.Crop,
        )
    }
}

private val posterRequestAttempt = Extras.Key(0)
