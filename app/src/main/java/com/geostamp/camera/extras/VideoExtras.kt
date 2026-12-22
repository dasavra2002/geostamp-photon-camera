package com.geostamp.camera.extras

import android.content.Context
import android.media.MediaMuxer
import android.util.Log
import android.util.Range
import com.geostamp.camera.photon.GeoStamp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/** GeoStamp additions to Photon's video recorder: GPS location tag and time-lapse timing. */
object VideoExtras {
    private const val TAG = "VideoExtras"

    /**
     * Writes the current GPS position into the MP4 being recorded (the location tag that
     * galleries and photo apps read). Call before the muxer starts.
     */
    fun applyLocation(context: Context, muxer: MediaMuxer) {
        if (!ExtrasSettings.get(context).videoLocation.value) return
        val location = GeoStamp.currentLocation() ?: return
        try {
            muxer.setLocation(location.latitude.toFloat(), location.longitude.toFloat())
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Could not tag video with location", e)
        }
    }

    /** Time-lapse interval for a recording starting now, in nanoseconds; 0 for normal video. */
    fun timeLapseIntervalNs(context: Context): Long =
        ExtrasSettings.get(context).timeLapseIntervalMs.value.toLong() * 1_000_000L
}

/**
 * Turns real-time camera frames into a time-lapse: keeps one frame per [intervalNs] and gives the
 * kept frames evenly spaced presentation times at [outputFps], so the file plays back sped up.
 */
class TimeLapseClock(private val intervalNs: Long, outputFps: Int) {
    private val frameDurationNs = 1_000_000_000L / outputFps.coerceAtLeast(1)
    private var baseNs = Long.MIN_VALUE
    private var nextCaptureNs = Long.MIN_VALUE
    private var frameIndex = 0L

    /**
     * Returns the presentation time for a frame captured at [captureNs], or 0 to drop it.
     * Called from one thread, in capture order.
     */
    fun map(captureNs: Long): Long {
        if (captureNs <= 0L) return 0L
        if (baseNs == Long.MIN_VALUE) {
            baseNs = captureNs
            nextCaptureNs = captureNs
        }
        if (captureNs < nextCaptureNs) return 0L
        // Step the schedule by whole intervals so it doesn't drift with frame jitter.
        while (nextCaptureNs <= captureNs) nextCaptureNs += intervalNs
        return baseNs + frameDurationNs * frameIndex++
    }
}

/**
 * Low-light frame rate: instead of locking video to a fixed rate such as [30, 30], the camera
 * gets a range such as [15, 30] so auto exposure can lengthen each frame in the dark. The
 * recorder already uses each frame's own timestamp, so the file plays at the right speed.
 *
 * [loweredFps] reports the measured rate while it is below the requested one, for the badge.
 */
object LowLightFrameRate {
    /** Never ask for less than this; below it motion becomes too choppy. */
    private const val MIN_FPS = 15
    private const val WINDOW_NS = 1_000_000_000L

    private val lowered = MutableStateFlow(0)
    val loweredFps: StateFlow<Int> = lowered.asStateFlow()

    private var windowStartNs = 0L
    private var frames = 0

    /** True when the setting is on and this recording is plain video (no time-lapse or slow motion). */
    fun isWanted(context: Context, slowMotion: Boolean): Boolean =
        !slowMotion &&
            ExtrasSettings.get(context).lowLightFrameRate.value &&
            VideoExtras.timeLapseIntervalNs(context) == 0L

    /**
     * The advertised range that tops out at [targetFps] and reaches lowest, but not below
     * max(15, targetFps / 2). Null when the camera lists none, so the fixed rate is kept.
     */
    fun pickRange(available: Array<Range<Int>>, targetFps: Int): Range<Int>? {
        val floor = maxOf(MIN_FPS, targetFps / 2)
        return available
            .filter { it.upper == targetFps && it.lower < targetFps && it.lower >= floor }
            .minByOrNull { it.lower }
    }

    /** Call for every video preview/recording frame; [active] false resets the badge. */
    fun onFrame(sensorTimestampNs: Long, targetFps: Int, active: Boolean) {
        if (!active || sensorTimestampNs <= 0L || targetFps <= 0) {
            reset()
            return
        }
        if (windowStartNs == 0L || sensorTimestampNs < windowStartNs) {
            windowStartNs = sensorTimestampNs
            frames = 0
            return
        }
        frames++
        val elapsed = sensorTimestampNs - windowStartNs
        if (elapsed < WINDOW_NS) return
        val fps = (frames * 1_000_000_000.0 / elapsed).roundToInt()
        lowered.value = if (fps < targetFps * 0.9) fps else 0
        windowStartNs = sensorTimestampNs
        frames = 0
    }

    fun reset() {
        windowStartNs = 0L
        frames = 0
        lowered.value = 0
    }
}
