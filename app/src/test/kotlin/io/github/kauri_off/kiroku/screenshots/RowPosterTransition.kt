package io.github.kauri_off.kiroku.screenshots

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import io.github.kauri_off.kiroku.design.MotionBounds

internal fun rowPosterTransition(
    start: String,
    content: @Composable (String?) -> Unit,
) = Transition(
    "poster-replaced",
    start,
    MotionBounds.CHANGE,
    at = listOf(0L, FRAME, 2 * FRAME, 4 * FRAME, MotionBounds.CHANGE),
) { changed ->
    var interrupted by remember { mutableStateOf(false) }
    LaunchedEffect(changed) {
        if (changed) {
            repeat(2) { withFrameNanos {} }
            interrupted = true
        }
    }
    content(
        when {
            interrupted -> RemoteImages.UNAVAILABLE
            changed -> RemoteImages.SQUARE
            else -> null
        },
    )
}

private const val FRAME = 16L
