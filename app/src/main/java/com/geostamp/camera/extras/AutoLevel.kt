package com.geostamp.camera.extras

import android.content.Context
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Log
import com.hinnka.mycamera.gallery.MediaMetadata
import com.hinnka.mycamera.gallery.PostEditGeometry
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Auto-level: straightens each photo by the camera's tilt at the shutter.
 *
 * The tilt is read from the gravity sensor while the camera is on screen. At the shutter
 * [record] notes the straightening angle for the photo; when Photon builds the photo's metadata,
 * [applyTo] turns it into Photon's own non-destructive "straighten + crop" edit. Photon then
 * rotates and crops the photo before its frame and the GeoStamp stamp are drawn, in every
 * render path (gallery, export, HDR), and the user can undo or change it in Photon's editor.
 */
object AutoLevel {
    private const val TAG = "AutoLevel"

    /** Phone held closer to flat than this (degrees from face-up) has no meaningful horizon. */
    private const val MIN_UPRIGHT_DEGREES = 40.0

    /** Pending angles older than this belong to shots that never produced metadata. */
    private const val PENDING_TTL_MS = 10 * 60_000L

    private const val ACCEL_FILTER_TIME_CONSTANT_NS = 150_000_000.0

    private data class Pending(val straightenDegrees: Float, val recordedAtMs: Long, val applied: Boolean = false)

    private val pending = ConcurrentHashMap<String, Pending>()

    private val gravity = FloatArray(3)
    @Volatile private var hasGravity = false
    private var lastAccelTimestampNs = 0L
    private var sensorManager: SensorManager? = null
    private var users = 0

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val v = event.values
            if (v.size < 3 || !v[0].isFinite() || !v[1].isFinite() || !v[2].isFinite()) return
            synchronized(gravity) {
                if (event.sensor.type == Sensor.TYPE_ACCELEROMETER && hasGravity && lastAccelTimestampNs != 0L) {
                    // Low-pass the accelerometer into a gravity estimate.
                    val dt = (event.timestamp - lastAccelTimestampNs).coerceAtLeast(0L)
                    val w = (1.0 - exp(-dt / ACCEL_FILTER_TIME_CONSTANT_NS)).toFloat()
                    for (i in 0..2) gravity[i] += w * (v[i] - gravity[i])
                } else {
                    v.copyInto(gravity, endIndex = 3)
                }
                lastAccelTimestampNs = event.timestamp
                hasGravity = true
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /** The camera is on screen. Calls nest with [stop]. */
    @Synchronized
    fun start(context: Context) {
        users++
        if (users > 1) return
        val manager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        sensorManager = manager
        hasGravity = false
        lastAccelTimestampNs = 0L
        val sensor = manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sensor == null || !manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)) {
            Log.w(TAG, "No gravity or accelerometer sensor; auto-level is unavailable")
        }
    }

    @Synchronized
    fun stop() {
        if (users == 0) return
        users--
        if (users > 0) return
        sensorManager?.unregisterListener(listener)
        sensorManager = null
        hasGravity = false
    }

    /**
     * Notes the straightening for photo [photoId] at the shutter, if auto-level is on.
     * [frontUnmirrored] is true for a front-camera photo that is saved without mirroring, whose
     * tilt runs the other way.
     */
    fun record(context: Context, photoId: String, frontUnmirrored: Boolean) {
        if (!ExtrasSettings.get(context).autoLevel.value) return
        val roll = currentRollResidualDegrees() ?: return
        // The scene leans the way the phone leans, so the photo turns back the other way.
        val straighten = if (frontUnmirrored) roll else -roll
        val now = SystemClock.elapsedRealtime()
        pending.entries.removeIf { now - it.value.recordedAtMs > PENDING_TTL_MS }
        if (abs(straighten) < 0.05f) return
        pending[photoId] = Pending(straighten, now)
    }

    /**
     * Returns [metadata] with the straighten edit noted for [photoId] at the shutter, plus the
     * largest crop of the photo's own aspect ratio that has no empty corners. Called for every
     * metadata save. While the photo is still being processed ([stillProcessing]) the edit is
     * applied to each save, since Photon's processing may save copies made before the first one.
     * Once processing is over the note is dropped, so later saves keep what the user set in the
     * editor.
     */
    fun applyTo(metadata: MediaMetadata, photoId: String?, stillProcessing: Boolean): MediaMetadata {
        if (photoId == null) return metadata
        val note = pending[photoId] ?: return metadata
        if (note.applied && !stillProcessing) {
            pending.remove(photoId)
            return metadata
        }
        pending[photoId] = note.copy(applied = true)
        if (metadata.postStraightenDegrees != 0f || metadata.postCropRegion != null) return metadata
        val width = metadata.width
        val height = metadata.height
        if (width <= 0 || height <= 0) return metadata
        val straighten = PostEditGeometry.normalizeStraightenDegrees(note.straightenDegrees)
        if (straighten == 0f) return metadata
        val (editedWidth, editedHeight) = PostEditGeometry.editedDimensions(width, height, 0, straighten)
        val bounds = PostEditGeometry.straightenSafeCropRectForAspect(
            width = width,
            height = height,
            straightenDegrees = straighten,
            pixelAspect = width.toFloat() / height,
        )
        val crop = Rect(
            (bounds.left * editedWidth).roundToInt(),
            (bounds.top * editedHeight).roundToInt(),
            (bounds.right * editedWidth).roundToInt(),
            (bounds.bottom * editedHeight).roundToInt(),
        )
        if (crop.width() <= 0 || crop.height() <= 0) return metadata
        return metadata.copy(postStraightenDegrees = straighten, postCropRegion = crop)
    }

    /**
     * The phone's roll away from the nearest upright or sideways position, in degrees
     * (-45..45], positive when the phone is turned anticlockwise as seen from its screen.
     * Null when there is no reading or the phone is held too close to flat.
     */
    private fun currentRollResidualDegrees(): Float? {
        if (!hasGravity) return null
        val x: Double
        val y: Double
        val z: Double
        synchronized(gravity) {
            x = gravity[0].toDouble()
            y = gravity[1].toDouble()
            z = gravity[2].toDouble()
        }
        val planar = hypot(x, y)
        if (planar < 0.001) return null
        val uprightDegrees = Math.toDegrees(atan2(planar, abs(z)))
        if (uprightDegrees < MIN_UPRIGHT_DEGREES) return null
        // Same convention as Photon's level indicator: 0 upright, +90 turned anticlockwise.
        val angle = Math.toDegrees(atan2(x, y))
        var residual = angle - 90.0 * Math.round(angle / 90.0)
        if (residual <= -45.0) residual += 90.0
        return residual.toFloat()
    }
}
