package io.github.kauri_off.kiroku.design.component

import androidx.compose.animation.core.Animatable
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.RememberObserver
import androidx.compose.ui.Alignment
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isUnspecified
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.times
import androidx.compose.ui.unit.toIntSize
import coil3.compose.AsyncImagePainter.State
import coil3.decode.DataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class PosterFade(
    private val placeholder: Painter?,
    private val motionScheme: MotionScheme,
    private val scope: CoroutineScope,
    private val row: Boolean = false,
    private val keepPrevious: () -> Boolean = { row },
) : (State) -> State {
    private var shown: Painter? = null

    override fun invoke(state: State): State {
        val result =
            when (state) {
                is State.Loading -> retained()?.let { state.copy(painter = it) } ?: state
                is State.Error -> retained()?.let { state.copy(painter = it) } ?: state
                is State.Success -> success(state)
                is State.Empty -> state
            }
        shown = if (!row && state is State.Success) state.painter else result.painter
        return result
    }

    private fun success(state: State.Success): State.Success {
        val active = shown as? FadingIn
        if (!fades(state)) {
            active?.stop()
            return state
        }
        val under = if (active == null) shown else active.visible()
        return state.copy(painter = FadingIn(under, state.painter, motionScheme, scope, row))
    }

    private fun retained(): Painter? = shown.takeIf { keepPrevious() } ?: placeholder

    private fun fades(state: State.Success): Boolean =
        state.result.dataSource in fetched && scope.coroutineContext[MotionDurationScale]?.scaleFactor != 0f

    private companion object {
        val fetched = setOf(DataSource.NETWORK, DataSource.DISK)
    }
}

private class FadingIn(
    private var under: Painter?,
    private val over: Painter,
    private val motionScheme: MotionScheme,
    private val scope: CoroutineScope,
    private val row: Boolean,
) : Painter(),
    RememberObserver {
    private val shown = Animatable(0f)
    private var running: Job? = null

    override val intrinsicSize get() = if (row) Size.Unspecified else over.intrinsicSize

    fun visible(): Painter? =
        when (shown.value) {
            0f -> under.also { running?.cancel() }
            1f -> over
            else -> this
        }

    fun stop() {
        running?.cancel()
        (under as? FadingIn)?.stop()
    }

    override fun DrawScope.onDraw() {
        val fraction = shown.value
        if (fraction < 1f) under?.let { drawCropped(it) }
        if (row) drawCropped(over, fraction) else with(over) { draw(size, alpha = fraction) }
    }

    private fun DrawScope.drawCropped(
        painter: Painter,
        alpha: Float = 1f,
    ) {
        val source = painter.intrinsicSize
        if (source.isUnspecified) return with(painter) { draw(size, alpha) }
        val scaled = source * ContentScale.Crop.computeScaleFactor(source, size)
        val offset = Alignment.Center.align(scaled.toIntSize(), size.toIntSize(), layoutDirection)
        translate(offset.x.toFloat(), offset.y.toFloat()) { with(painter) { draw(scaled, alpha) } }
    }

    override fun onRemembered() {
        if (running != null || shown.value == 1f) return
        running =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                shown.animateTo(1f, motionScheme.fastEffectsSpec())
                under = null
            }
    }

    override fun onForgotten() {
        // The row scope outlives each URL request, so overlapping springs finish and release their own underlayers.
        if (row) return
        running?.cancel()
        running = null
    }

    override fun onAbandoned() = onForgotten()
}
