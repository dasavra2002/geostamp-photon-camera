package com.geostamp.camera.extras

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.util.Range
import android.util.Size
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.video.VideoCapabilitySnapshot
import com.hinnka.mycamera.video.VideoInputMode
import kotlin.math.abs

/**
 * Slow motion: video mode switches to a constrained high-speed camera session at 120 or 240 fps
 * and the recorder stretches time so the clip plays back at its normal frame rate.
 *
 * [adjust] picks the high-speed stream size closest to the chosen resolution and replaces the
 * preview and recording input sizes with it (a high-speed session needs every output at one
 * of the sizes the camera lists for that frame rate). When the camera can't do it, the
 * snapshot is left unchanged and normal video is recorded.
 */
class SlowMotion(context: Context) {
    private val settings = ExtrasSettings.get(context)

    /** Frame rate of the configured high-speed stream, or 0 when slow motion is not set up. */
    @Volatile
    var activeFps: Int = 0
        private set

    @Volatile
    var activeSize: Size? = null
        private set

    /** True when [activeFps] needs a constrained high-speed session (120/240 fps); 60 fps runs in a normal one. */
    @Volatile
    var highSpeed: Boolean = false
        private set

    fun adjust(snapshot: VideoCapabilitySnapshot, characteristics: CameraCharacteristics): VideoCapabilitySnapshot {
        activeFps = 0
        activeSize = null
        highSpeed = false
        val fps = settings.slowMotionFps.value
        if (fps <= 0) return snapshot
        if (snapshot.config.effectiveInputMode != VideoInputMode.OES) {
            PLog.w(TAG, "Slow motion needs the OES video input; recording normal video")
            return snapshot
        }
        if (fps <= REGULAR_SESSION_MAX_FPS) return adjustRegular(snapshot, characteristics, fps)
        val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        if (capabilities?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) != true) {
            PLog.w(TAG, "Camera has no constrained high-speed video; recording normal video")
            return snapshot
        }
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return snapshot
        val wanted = snapshot.capabilities.cameraInputSizesByResolution[snapshot.config.resolution]
            ?: snapshot.recordingSize
        val candidates = runCatching { map.highSpeedVideoSizes.toList() }.getOrDefault(emptyList())
            .filter { size ->
                runCatching { map.getHighSpeedVideoFpsRangesFor(size).toList() }.getOrDefault(emptyList())
                    .any { it == Range(fps, fps) }
            }
        val size = pickSize(candidates, wanted) ?: run {
            PLog.w(TAG, "No high-speed size supports $fps fps; recording normal video")
            return snapshot
        }
        activeFps = fps
        activeSize = size
        highSpeed = true
        PLog.i(TAG, "Slow motion: ${size.width}x${size.height} @ $fps fps (wanted $wanted)")
        val resolution = snapshot.config.resolution
        return snapshot.copy(
            capabilities = snapshot.capabilities.copy(
                cameraInputSizesByResolution = snapshot.capabilities.cameraInputSizesByResolution + (resolution to size),
                recordingSizesByResolution = snapshot.capabilities.recordingSizesByResolution + (resolution to size),
            ),
            previewSize = size,
            recordingSize = size,
        )
    }

    /**
     * 2x slow motion (60 fps) runs in a normal session: it only needs the camera to list a fixed
     * [fps, fps] range and to stream the preview size that fast. Sizes are left unchanged.
     */
    private fun adjustRegular(
        snapshot: VideoCapabilitySnapshot,
        characteristics: CameraCharacteristics,
        fps: Int,
    ): VideoCapabilitySnapshot {
        val ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        if (ranges.none { it.lower == fps && it.upper == fps }) {
            PLog.w(TAG, "Camera lists no fixed $fps fps range; recording normal video")
            return snapshot
        }
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return snapshot
        val size = snapshot.previewSize
        val minFrameNs = runCatching {
            map.getOutputMinFrameDuration(android.graphics.SurfaceTexture::class.java, size)
        }.getOrDefault(0L)
        if (minFrameNs > 1_000_000_000L / fps) {
            PLog.w(TAG, "${size.width}x${size.height} can't stream at $fps fps; recording normal video")
            return snapshot
        }
        activeFps = fps
        activeSize = size
        PLog.i(TAG, "Slow motion: ${size.width}x${size.height} @ $fps fps (regular session)")
        return snapshot
    }

    companion object {
        private const val TAG = "GeoStampSlowMotion"

        /** Highest slow-motion rate recorded in a normal camera session. */
        const val REGULAR_SESSION_MAX_FPS = 60

        /** Slow-motion clips always play back at this rate, so 60/120/240 fps are 2x/4x/8x slower. */
        const val PLAYBACK_FPS = 30

        /** Same aspect ratio first, then the size nearest in pixel count without going over much. */
        internal fun pickSize(candidates: List<Size>, wanted: Size): Size? {
            if (candidates.isEmpty()) return null
            val wantedAspect = maxOf(wanted.width, wanted.height).toFloat() / minOf(wanted.width, wanted.height)
            val wantedPixels = wanted.width.toLong() * wanted.height
            return candidates.minWith(
                compareBy<Size> {
                    val aspect = maxOf(it.width, it.height).toFloat() / minOf(it.width, it.height)
                    if (abs(aspect - wantedAspect) < 0.02f) 0 else 1
                }.thenBy { abs(it.width.toLong() * it.height - wantedPixels) },
            )
        }
    }
}

/**
 * Stretches recording time for slow motion: frames captured at [captureFps] get presentation
 * times spaced for [outputFps], so playback is captureFps / outputFps times slower.
 */
class SlowMotionClock(captureFps: Int, outputFps: Int) {
    private val factor = captureFps.toDouble() / outputFps.coerceAtLeast(1)
    private var baseNs = Long.MIN_VALUE

    fun map(captureNs: Long): Long {
        if (captureNs <= 0L) return 0L
        if (baseNs == Long.MIN_VALUE) baseNs = captureNs
        return baseNs + ((captureNs - baseNs) * factor).toLong()
    }
}
