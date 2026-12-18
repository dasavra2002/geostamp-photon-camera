package com.geostamp.camera.photon

import android.content.Context
import android.graphics.Bitmap
import android.location.Location
import android.os.SystemClock
import android.util.Log
import com.geostamp.camera.data.FileNameValues
import com.geostamp.camera.data.FileNamer
import com.geostamp.camera.data.GeofenceManager
import com.geostamp.camera.data.StampData
import com.geostamp.camera.data.StampDataRepository
import com.geostamp.camera.data.StampField
import com.geostamp.camera.data.StampSettings
import com.geostamp.camera.data.WatermarkStyle
import com.geostamp.camera.location.BluetoothGpsManager
import com.geostamp.camera.stamp.PhotoComposer
import com.geostamp.camera.stamp.PhotoSaver
import com.geostamp.camera.stamp.ShotParams
import com.geostamp.camera.widget.GeoStampAppWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.roundToInt

/**
 * Connects GeoStamp's geotagging to the PhotonCamera pipeline.
 *
 * - The camera calls [start]/[stop] with its own location updates, so GPS, address, weather,
 *   compass and the map run only while the camera is on screen.
 * - At the shutter, [capture] freezes everything the stamp shows into a [StampSnapshotStore]
 *   entry keyed by Photon's photo id, and [metadataProperties] links the photo to it.
 * - When Photon renders the photo (gallery view or export), [applyStamp] burns the stamp in
 *   after Photon's own frame, and [finishExport] adds GPS EXIF and the signed capture proof.
 */
object GeoStamp {
    /** Key in Photon's per-photo custom properties that points to the photo's stamp snapshot. */
    const val PROPERTY_KEY = "geostamp.id"
    private const val TAG = "GeoStamp"

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var settings: StampSettings
        private set
    lateinit var repo: StampDataRepository
        private set
    val geofences: GeofenceManager by lazy { GeofenceManager(app) }
    val bluetooth: BluetoothGpsManager by lazy { BluetoothGpsManager(app, scope, repo) }
    private val store by lazy { StampSnapshotStore(app) }

    private var started = 0

    val data: StateFlow<StampData> get() = repo.data

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        settings = StampSettings(app)
        repo = StampDataRepository(app, scope)
        repo.setMapType(settings.mapType)
        repo.setSoundEnabled(settings.isEnabled(StampField.SOUND_LEVEL))
    }

    val isReady get() = ::app.isInitialized

    /** The camera (or a GeoStamp screen) is showing: run GPS and sensors. Calls nest. */
    fun start() {
        if (!isReady) return
        started++
        if (started == 1) {
            repo.setMapType(settings.mapType)
            repo.setSoundEnabled(settings.isEnabled(StampField.SOUND_LEVEL))
            repo.start()
            repo.startLocation()
            GeoStampAppWidgetProvider.updateAllWidgets(app)
        }
    }

    fun stop() {
        if (!isReady || started == 0) return
        started--
        if (started == 0) repo.stop()
    }

    /** Call after the location permission is granted. */
    fun onLocationPermissionGranted() {
        if (isReady) repo.startLocation()
    }

    /** Best current position for Photon's own EXIF location, or null. */
    fun currentLocation(): Location? = if (isReady) repo.lastLocation else null

    /** Whether new photos get a stamp. */
    val stampingOn get() = isReady && settings.stampPhotos

    /**
     * Freezes the stamp for photo [photoId] at the moment the shutter fires. Does nothing when
     * stamping is off. Returns true when a snapshot was written.
     */
    fun capture(photoId: String, lensLabel: String?, isFrontCamera: Boolean): Boolean {
        if (!stampingOn) return false
        val config = settings.snapshot()
        val d0 = repo.data.value
        // The front camera looks the other way, so its heading is turned round.
        val data = if (isFrontCamera) d0.copy(azimuthDeg = d0.azimuthDeg?.let { (it + 180f) % 360f }) else d0
        val fixAgeMs = data.fixElapsedMs?.let { SystemClock.elapsedRealtime() - it }
        settings.nextNumber = settings.nextNumber + 1
        // Kept in memory at once; written to storage off the shutter path.
        return store.put(
            photoId,
            StampSnapshot(
                config = config,
                data = data,
                timeEpochMs = System.currentTimeMillis(),
                zoneId = ZoneId.systemDefault().id,
                lensLabel = lensLabel,
                fixAgeAtShutterMs = fixAgeMs,
            ),
            ioScope,
        )
    }

    /** Properties to add to the new photo's Photon metadata. */
    fun metadataProperties(photoId: String): Map<String, String> =
        if (isReady && store.exists(photoId)) mapOf(PROPERTY_KEY to photoId) else emptyMap()

    /** [properties] plus the link to photo [photoId]'s stamp, if it has one. */
    fun tagProperties(properties: Map<String, String>, photoId: String): Map<String, String> =
        properties + metadataProperties(photoId)

    /** Photon's own properties, without GeoStamp's link (so frame text fallbacks still work). */
    fun withoutStamp(properties: Map<String, String>): Map<String, String> =
        if (PROPERTY_KEY in properties) properties - PROPERTY_KEY else properties

    fun isStamped(properties: Map<String, String>?): Boolean {
        val id = properties?.get(PROPERTY_KEY) ?: return false
        return isReady && store.exists(id)
    }

    /**
     * Burns the photo's stamp into [input] and returns the stamped copy; [input] is left as it is.
     * Returns [input] when the photo has no stamp.
     */
    fun applyStamp(input: Bitmap, properties: Map<String, String>?, shot: ShotParams?): Bitmap {
        val id = properties?.get(PROPERTY_KEY) ?: return input
        if (!isReady) return input
        val snap = store.read(id) ?: return input
        return try {
            if (snap.config.watermarkStyle != WatermarkStyle.CLASSIC_GEO_BADGE) {
                // Frame styles draw the photo onto a new, larger bitmap and leave [input] alone.
                PhotoComposer.compose(input, snap.config, snap.data, snap.time(), snap.lensLabel, shot)
            } else {
                // The badge is drawn in place, so work on a copy.
                val config = input.config?.takeIf { it != Bitmap.Config.HARDWARE } ?: Bitmap.Config.ARGB_8888
                val base = input.copy(config, true) ?: return input
                PhotoComposer.compose(base, snap.config, snap.data, snap.time(), snap.lensLabel, shot)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not stamp photo $id", e)
            input
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Not enough memory to stamp photo $id", e)
            input
        }
    }

    /** File name (without extension) for an exported stamped photo, from the user's naming settings. */
    fun exportBaseName(properties: Map<String, String>?): String? {
        val id = properties?.get(PROPERTY_KEY) ?: return null
        if (!isReady) return null
        val snap = store.read(id) ?: return null
        val values = FileNameValues.from(snap.data, snap.config, snap.time(), snap.config.number)
        return FileNamer.baseName(snap.config.fileNaming, values)
    }

    /**
     * Adds GPS/time EXIF and the signed capture proof to an exported JPEG. Run it after the JPEG
     * and Photon's EXIF are written and before the file is copied to the photo library.
     */
    fun finishExport(jpeg: File, properties: Map<String, String>?) {
        val id = properties?.get(PROPERTY_KEY) ?: return
        if (!isReady) return
        val snap = store.read(id) ?: return
        // The proof records how old the fix was at the shutter, not at export time.
        val data = snap.data.copy(
            fixElapsedMs = snap.fixAgeAtShutterMs?.let { SystemClock.elapsedRealtime() - it },
        )
        PhotoSaver.tagAndSign(
            file = jpeg,
            data = data,
            time = snap.time(),
            number = snap.config.number,
            locationSource = data.locationSource ?: "none",
            cameraExif = emptyMap(),
            orientation = null,
        )
    }

    /**
     * Shooting parameters for the frame styles, from Photon's metadata strings
     * ("1/120", "2\"", "26mm", "f/1.8").
     */
    fun shotParams(iso: Int?, shutterSpeed: String?, focalLength: String?, aperture: String?, model: String?): ShotParams =
        ShotParams(
            focalMm = focalLength?.let { NUMBER.find(it)?.value?.toFloatOrNull()?.roundToInt() }?.takeIf { it > 0 },
            aperture = aperture?.let { NUMBER.find(it.substringAfter("/"))?.value?.toFloatOrNull() }?.takeIf { it > 0f },
            shutterNs = shutterSpeed?.let(::parseShutterNs),
            iso = iso?.takeIf { it > 0 },
            model = model,
        )

    private val NUMBER = Regex("""\d+(\.\d+)?""")

    private fun parseShutterNs(text: String): Long? {
        val clean = text.trim().removeSuffix("s").removeSuffix("\"").trim()
        val seconds = if ("/" in clean) {
            val num = clean.substringBefore("/").trim().toDoubleOrNull() ?: return null
            val den = clean.substringAfter("/").trim().toDoubleOrNull()?.takeIf { it > 0 } ?: return null
            num / den
        } else {
            clean.toDoubleOrNull() ?: return null
        }
        return (seconds * 1_000_000_000L).toLong().takeIf { it > 0 }
    }

    internal fun StampSnapshot.time(): ZonedDateTime =
        ZonedDateTime.ofInstant(Instant.ofEpochMilli(timeEpochMs), runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault()))
}
