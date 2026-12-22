package com.geostamp.camera.photon

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.location.Location
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.geostamp.camera.data.CameraSettings
import com.geostamp.camera.data.FileNameValues
import com.geostamp.camera.data.FileNamer
import com.geostamp.camera.data.GeofenceManager
import com.geostamp.camera.data.StampData
import com.geostamp.camera.data.StampDataRepository
import com.geostamp.camera.data.StampField
import com.geostamp.camera.data.StampSettings
import com.geostamp.camera.data.StampTemplate
import com.geostamp.camera.data.WatermarkStyle
import com.geostamp.camera.location.BluetoothGpsManager
import com.geostamp.camera.location.FixCheck
import com.geostamp.camera.location.FixIssue
import com.geostamp.camera.stamp.PhotoComposer
import com.geostamp.camera.stamp.PhotoSaver
import com.geostamp.camera.stamp.ShotParams
import com.geostamp.camera.widget.GeoStampAppWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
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
 * - At the shutter, [capture] freezes the location data and stamp settings into a
 *   [StampSnapshotStore] entry keyed by Photon's photo id, and [metadataProperties] links the
 *   photo to it. Every photo gets one, so file names, GPS EXIF and the signed proof work with
 *   the visible stamp turned off too.
 * - When Photon renders the photo (gallery view or export), [applyStamp] burns the stamp in
 *   after Photon's own frame (unless the stamp was off at the shutter), and [finishExport] adds
 *   GPS EXIF and the signed capture proof to exported JPEGs.
 */
object GeoStamp {
    /** Key in Photon's per-photo custom properties that points to the photo's stamp snapshot. */
    const val PROPERTY_KEY = "geostamp.id"

    /** Marks an export of the clean (unstamped) photo, made when "Keep unstamped original" is on. */
    const val ORIGINAL_KEY = "geostamp.original"
    const val ORIGINAL_SUFFIX = "original"

    /** Intent action for MainActivity, sent by the widget's Punch button. */
    const val ACTION_PUNCH_IN = "com.geostamp.photon.ACTION_PUNCH_IN"

    private const val TAG = "GeoStamp"
    private const val DRIVE_PACKAGE = "com.google.android.apps.docs"

    /** How long an export waits for a picture-in-picture selfie that is still being taken. */
    private const val INSET_WAIT_MS = 15_000L

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    lateinit var settings: StampSettings
        private set
    lateinit var repo: StampDataRepository
        private set

    /** Photo options carried over from the old camera screen (originals, Drive, attendance). */
    val cam: CameraSettings by lazy { CameraSettings(app) }
    val geofences: GeofenceManager by lazy { GeofenceManager(app) }
    val bluetooth: BluetoothGpsManager by lazy { BluetoothGpsManager(app, scope, repo) }
    private val store by lazy { StampSnapshotStore(app) }

    private var started = 0

    private val _punchInPending = MutableStateFlow(false)

    /** True while a punch-in asked for by the home screen widget waits for the camera screen. */
    val punchInPending: StateFlow<Boolean> = _punchInPending.asStateFlow()

    val data: StateFlow<StampData> get() = repo.data

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        settings = StampSettings(app)
        repo = StampDataRepository(app, scope)
        repo.setMapType(settings.mapType)
        repo.setSoundEnabled(settings.isEnabled(StampField.SOUND_LEVEL))
        // Entering a saved site switches the project fields to it, as the old camera screen did.
        scope.launch {
            repo.data
                .map { it.latitude to it.longitude }
                .distinctUntilChanged()
                .collect { (lat, lon) -> autoSwitchSite(lat, lon) }
        }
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

    /** Whether new photos get the visible stamp. */
    val stampingOn get() = isReady && settings.stampPhotos

    /** Whether back-camera photos get a selfie from the front camera in a corner (picture-in-picture). */
    val selfieInsetOn get() = isReady && cam.pipMode

    /** An "All cameras" run is switching lenses; its photos get no selfie inset. */
    @Volatile
    var multiShotRunning = false

    /** The selfie for photo [photoId] is being taken: exports of it wait for [finishSelfieInset]. */
    fun beginSelfieInset(photoId: String) {
        if (isReady) store.beginInset(photoId)
    }

    /** Saves the selfie for photo [photoId] (null: none could be taken). Call off the main thread. */
    fun finishSelfieInset(photoId: String, selfie: Bitmap?) {
        if (isReady) store.finishInset(photoId, selfie)
    }

    /**
     * Freezes the location data and stamp for photo [photoId] at the moment the shutter fires,
     * and warns when the GPS fix is missing, old, inaccurate or mocked.
     * Returns true when a snapshot was kept.
     */
    fun capture(photoId: String, lensLabel: String?, isFrontCamera: Boolean): Boolean {
        if (!isReady) return false
        val config = settings.snapshot()
        val d0 = repo.data.value
        // The front camera looks the other way, so its heading is turned round.
        val data = if (isFrontCamera) d0.copy(azimuthDeg = d0.azimuthDeg?.let { (it + 180f) % 360f }) else d0
        val fixAgeMs = data.fixElapsedMs?.let { SystemClock.elapsedRealtime() - it }
        val stampOn = settings.stampPhotos
        settings.nextNumber = settings.nextNumber + 1
        if (stampOn) warnAboutFix(data, fixAgeMs)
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
                noStamp = !stampOn,
                documentMode = cam.documentMode,
            ),
            ioScope,
        )
    }

    private fun warnAboutFix(data: StampData, fixAgeMs: Long?) {
        val issues = FixCheck.issues(data.latitude != null && data.longitude != null, fixAgeMs, data.accuracyM, data.isMock)
        val text = FixCheck.warning(issues, fixAgeMs, data.accuracyM) ?: return
        val length = if (FixIssue.NO_FIX in issues) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
        toast(text, length)
    }

    /** Properties to add to the new photo's Photon metadata. */
    fun metadataProperties(photoId: String): Map<String, String> =
        if (isReady && store.exists(photoId)) mapOf(PROPERTY_KEY to photoId) else emptyMap()

    /** [properties] plus the link to photo [photoId]'s snapshot, if it has one. */
    fun tagProperties(properties: Map<String, String>, photoId: String): Map<String, String> =
        properties + metadataProperties(photoId)

    /** Photon's own properties, without GeoStamp's keys (so frame text fallbacks still work). */
    fun withoutStamp(properties: Map<String, String>): Map<String, String> =
        if (PROPERTY_KEY in properties || ORIGINAL_KEY in properties) properties - PROPERTY_KEY - ORIGINAL_KEY else properties

    /** Properties for exporting the clean original of a stamped photo. */
    fun originalProperties(properties: Map<String, String>): Map<String, String> =
        properties + (ORIGINAL_KEY to "1")

    private fun snapshotFor(properties: Map<String, String>?): StampSnapshot? {
        val id = properties?.get(PROPERTY_KEY) ?: return null
        if (!isReady) return null
        return store.read(id)
    }

    /** The photo has GeoStamp location data (file name, GPS EXIF, proof). */
    fun isGeotagged(properties: Map<String, String>?): Boolean {
        val id = properties?.get(PROPERTY_KEY) ?: return false
        return isReady && store.exists(id)
    }

    /** The photo shows the visible stamp. */
    fun isStamped(properties: Map<String, String>?): Boolean {
        if (properties?.get(ORIGINAL_KEY) != null) return false
        if (!isGeotagged(properties)) return false
        return snapshotFor(properties)?.noStamp == false
    }

    /**
     * GeoStamp changes the photo's pixels: the stamp, the selfie inset or document mode. Such
     * photos are saved as plain JPEGs (no HDR gain map, HEIC or motion photo), so the edited
     * picture and its signed proof stay together.
     */
    fun altersPixels(properties: Map<String, String>?): Boolean {
        if (properties?.get(ORIGINAL_KEY) != null) return false
        val id = properties?.get(PROPERTY_KEY) ?: return false
        if (!isReady) return false
        val snap = store.read(id) ?: return false
        return !snap.noStamp || snap.documentMode || store.hasInset(id)
    }

    /** Whether a clean copy should also be exported next to this edited photo. */
    fun wantsOriginalCopy(properties: Map<String, String>?): Boolean =
        isReady && cam.keepOriginal && altersPixels(properties)

    /**
     * Changes made to the photo itself, before Photon's frame and the stamp: the picture-in-picture
     * selfie, then document mode. Returns [input] when there is nothing to do; [input] is never
     * changed. Waits a few seconds if the selfie is still being taken.
     */
    suspend fun prepare(input: Bitmap, properties: Map<String, String>?): Bitmap {
        if (properties?.get(ORIGINAL_KEY) != null) return input
        val id = properties?.get(PROPERTY_KEY) ?: return input
        if (!isReady) return input
        val snap = store.read(id) ?: return input
        val inset = if (store.hasInset(id)) store.awaitInset(id, INSET_WAIT_MS) else null
        if (inset == null && !snap.documentMode) return input
        var out = input
        try {
            if (inset != null) {
                val config = input.config?.takeIf { it != Bitmap.Config.HARDWARE } ?: Bitmap.Config.ARGB_8888
                val base = input.copy(config, true)
                if (base != null) {
                    // The inset is drawn 3:4, so crop the selfie to that shape instead of squashing it.
                    val selfie = cropToPortrait(inset)
                    out = PhotoComposer.compositePip(base, selfie)
                    if (selfie !== inset) selfie.recycle()
                    if (out !== base) base.recycle()
                }
            }
            if (snap.documentMode) {
                val enhanced = PhotoComposer.applyDocumentEnhancement(out)
                if (out !== input) out.recycle()
                out = enhanced
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not add the selfie / document filter", e)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Not enough memory for the selfie / document filter", e)
        } finally {
            inset?.recycle()
        }
        return out
    }

    private fun cropToPortrait(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val targetW = (h * 3f / 4f).toInt()
        return if (targetW in 1 until w) {
            Bitmap.createBitmap(bitmap, (w - targetW) / 2, 0, targetW, h)
        } else {
            val targetH = (w * 4f / 3f).toInt()
            if (targetH in 1 until h) Bitmap.createBitmap(bitmap, 0, (h - targetH) / 2, w, targetH) else bitmap
        }
    }

    /**
     * Burns the photo's stamp into [input] and returns the stamped copy; [input] is left as it is.
     * Returns [input] when the photo has no stamp.
     */
    fun applyStamp(input: Bitmap, properties: Map<String, String>?, shot: ShotParams?): Bitmap {
        if (!isStamped(properties)) return input
        val snap = snapshotFor(properties) ?: return input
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
            Log.e(TAG, "Could not stamp photo", e)
            input
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Not enough memory to stamp photo", e)
            input
        }
    }

    /** File name (without extension) for an exported photo, from the user's naming settings. */
    fun exportBaseName(properties: Map<String, String>?): String? {
        val snap = snapshotFor(properties) ?: return null
        val values = FileNameValues.from(snap.data, snap.config, snap.time(), snap.config.number)
        val name = FileNamer.baseName(snap.config.fileNaming, values)
        return if (properties?.get(ORIGINAL_KEY) != null) "${name}_$ORIGINAL_SUFFIX" else name
    }

    /**
     * File name (without extension) for a video that starts recording at [timeMs], from the
     * user's naming settings and the live location data. Videos don't use up a photo number,
     * so the photo number field is left out.
     */
    fun videoBaseName(timeMs: Long): String? {
        if (!isReady) return null
        val config = settings.snapshot()
        val time = ZonedDateTime.ofInstant(Instant.ofEpochMilli(timeMs), ZoneId.systemDefault())
        val values = FileNameValues.from(repo.data.value, config, time, config.number).copy(number = null)
        return FileNamer.baseName(config.fileNaming, values)
    }

    /**
     * Adds GPS/time EXIF and the signed capture proof to an exported plain JPEG. Run it after the
     * JPEG and Photon's EXIF are written and before the file is copied to the photo library.
     */
    fun finishExport(jpeg: File, properties: Map<String, String>?) {
        val snap = snapshotFor(properties) ?: return
        // The proof records how old the fix was at the shutter, not at export time.
        val data = snap.data.copy(
            fixElapsedMs = snap.fixAgeAtShutterMs?.let { SystemClock.elapsedRealtime() - it },
        )
        try {
            PhotoSaver.tagAndSign(
                file = jpeg,
                data = data,
                time = snap.time(),
                number = snap.config.number,
                locationSource = data.locationSource ?: "none",
                cameraExif = emptyMap(),
                orientation = null,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not add GPS EXIF / proof", e)
        }
    }

    /** After a stamped photo is saved: offer the Google Drive upload when that option is on. */
    fun onExported(uri: Uri, properties: Map<String, String>?) {
        if (!isReady || !cam.autoDriveUpload || !isStamped(properties)) return
        mainHandler.post { uploadToDrive(uri, "image/jpeg") }
    }

    private fun uploadToDrive(uri: Uri, mime: String) {
        val drive = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            setPackage(DRIVE_PACKAGE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            app.startActivity(drive)
        } catch (_: Exception) {
            val chooser = Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                null,
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { app.startActivity(chooser) }
        }
    }

    // ---- Geofences -----------------------------------------------------------------------------

    private fun autoSwitchSite(lat: Double?, lon: Double?) {
        if (lat == null || lon == null || !geofences.autoSwitchEnabled.value) return
        val site = geofences.findActiveSite(lat, lon)?.first ?: return
        if (settings.siteName != site.name) {
            settings.siteName = site.name
            if (site.contractor.isNotBlank()) settings.custom1Value = site.contractor
            if (site.client.isNotBlank()) settings.custom2Value = site.client
            if (site.note.isNotBlank()) settings.note = site.note
        }
    }

    // ---- Attendance punch-in -------------------------------------------------------------------

    /** The widget's Punch button: the camera screen picks this up and turns punch mode on. */
    fun requestPunchIn() {
        _punchInPending.value = true
    }

    /** The camera screen took the pending punch-in: punch mode is turned on. */
    fun consumePunchIn() {
        if (!_punchInPending.value) return
        _punchInPending.value = false
        setAttendanceMode(true)
    }

    /**
     * Turns attendance punch mode on or off: the attendance stamp template, its note and the QR
     * code. The camera screen switches to the selfie camera (and back) itself.
     */
    fun setAttendanceMode(on: Boolean) {
        if (!isReady) return
        cam.attendanceMode = on
        if (on) {
            settings.applyTemplate(StampTemplate.ATTENDANCE)
            settings.note = "ATTENDANCE VERIFIED"
            settings.setEnabled(StampField.QR_CODE, true)
            settings.stampPhotos = true
        } else {
            settings.applyTemplate(StampTemplate.STANDARD)
            settings.note = "Captured by GeoStamp Camera"
        }
    }

    // ---- Note helpers (QR scan, sign text, scene caption, voice) --------------------------------

    fun setNote(text: String) {
        if (isReady) settings.note = text
    }

    fun toast(text: String, length: Int = Toast.LENGTH_SHORT) {
        if (!isReady) return
        mainHandler.post { Toast.makeText(app, text, length).show() }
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
