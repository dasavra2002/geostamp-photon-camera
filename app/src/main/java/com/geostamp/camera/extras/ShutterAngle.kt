package com.geostamp.camera.extras

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.util.Locale
import kotlin.math.abs

/**
 * Shutter angle for video: the manual shutter is shown and picked as an angle (180° = half of
 * each frame's time) instead of a speed. Exposure = angle / 360 / fps, so the same angle gives
 * the same motion blur at any frame rate.
 *
 * [activeFps] is the video frame rate while angle mode applies (video mode with the setting on),
 * or 0 otherwise. It is Compose state, so shutter labels and scales redraw when it changes.
 */
object ShutterAngle {
    val ANGLES = listOf(11.25f, 22.5f, 45f, 90f, 144f, 172.8f, 180f, 216f, 270f, 360f)

    var activeFps by mutableIntStateOf(0)

    fun exposureNs(angle: Float, fps: Int): Long =
        (angle / 360.0 / fps.coerceAtLeast(1) * 1_000_000_000.0).toLong()

    fun angleOf(exposureNs: Long, fps: Int): Float =
        (exposureNs.toDouble() * fps * 360.0 / 1_000_000_000.0).toFloat()

    /** The label for [exposureNs] in angle mode, or null when angle mode is off. */
    fun formatOrNull(exposureNs: Long): String? {
        val fps = activeFps
        if (fps <= 0 || exposureNs <= 0L) return null
        val angle = angleOf(exposureNs, fps)
        val snapped = ANGLES.minBy { abs(it - angle) }.takeIf { abs(it - angle) < 0.5f } ?: angle
        return String.format(Locale.ROOT, "%.2f", snapped).trimEnd('0').trimEnd('.') + "°"
    }

    /** Ruler stops in angle mode as exposure times within [minNs]..[maxNs], or null when off. */
    fun scaleOrNull(minNs: Float, maxNs: Float): List<Float>? {
        val fps = activeFps
        if (fps <= 0) return null
        val stops = ANGLES.map { exposureNs(it, fps).toFloat() }.filter { it in minNs..maxNs }
        return stops.ifEmpty { null }
    }
}
