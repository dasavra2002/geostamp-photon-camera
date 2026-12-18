package com.geostamp.camera.extras

import android.content.Context
import android.media.MediaMuxer
import android.util.Log
import com.geostamp.camera.photon.GeoStamp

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
