package com.geostamp.camera.photon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import com.geostamp.camera.data.StampConfig
import com.geostamp.camera.data.StampData
import com.google.gson.ExclusionStrategy
import com.google.gson.FieldAttributes
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Everything a photo's stamp shows, frozen at the shutter. Photon renders photos later (when
 * the gallery opens them or when they are exported), so the stamp must not read live values.
 */
data class StampSnapshot(
    val config: StampConfig,
    val data: StampData,
    val timeEpochMs: Long,
    val zoneId: String,
    val lensLabel: String?,
    /** How old the GPS fix was when the shutter fired, or null if unknown. */
    val fixAgeAtShutterMs: Long?,
    /** The visible stamp was off at the shutter: the photo keeps only its location data. */
    val noStamp: Boolean = false,
    /** Document mode was on: the photo gets the old app's contrast boost for paper and text. */
    val documentMode: Boolean = false,
)

/**
 * Keeps one [StampSnapshot] per photo in app storage: `geostamp/<photoId>.json`, plus the map
 * and logo as PNG files next to it (Gson can't hold bitmaps), and the picture-in-picture selfie
 * as `<photoId>.inset.jpg` when one was taken.
 */
class StampSnapshotStore(context: Context) {
    private val dir = File(context.filesDir, "geostamp").apply { mkdirs() }
    private val cache = LruCache<String, StampSnapshot>(16)

    private val gson: Gson = GsonBuilder()
        .setExclusionStrategies(object : ExclusionStrategy {
            override fun shouldSkipField(f: FieldAttributes) = Bitmap::class.java.isAssignableFrom(f.declaredClass)
            override fun shouldSkipClass(clazz: Class<*>) = Bitmap::class.java.isAssignableFrom(clazz)
        })
        .create()

    private fun safeId(id: String): String? = id.takeIf { it.isNotEmpty() && it.length <= 64 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }

    private fun jsonFile(id: String) = File(dir, "$id.json")
    private fun mapFile(id: String) = File(dir, "$id.map.png")
    private fun logoFile(id: String) = File(dir, "$id.logo.png")
    private fun insetFile(id: String) = File(dir, "$id.inset.jpg")

    /** Selfie insets being taken right now; exports of those photos wait for them. */
    private val pendingInsets = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    fun exists(id: String): Boolean {
        val safe = safeId(id) ?: return false
        return cache.get(safe) != null || jsonFile(safe).exists()
    }

    /** Caches [snapshot] now and writes it to storage on [scope]. */
    fun put(id: String, snapshot: StampSnapshot, scope: CoroutineScope): Boolean {
        val safe = safeId(id) ?: return false
        cache.put(safe, snapshot)
        scope.launch { write(safe, snapshot) }
        return true
    }

    @Synchronized
    fun write(id: String, snapshot: StampSnapshot): Boolean {
        val safe = safeId(id) ?: return false
        return try {
            snapshot.data.mapBitmap?.takeIf { !it.isRecycled }?.let { savePng(it, mapFile(safe)) }
            snapshot.config.logo?.takeIf { !it.isRecycled }?.let { savePng(it, logoFile(safe)) }
            val tmp = File(dir, "$safe.json.tmp")
            tmp.writeText(gson.toJson(snapshot))
            if (!tmp.renameTo(jsonFile(safe))) {
                jsonFile(safe).writeText(tmp.readText())
                tmp.delete()
            }
            cache.put(safe, snapshot)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Could not save stamp for $id", e)
            false
        }
    }

    @Synchronized
    fun read(id: String): StampSnapshot? {
        val safe = safeId(id) ?: return null
        cache.get(safe)?.let { return it }
        val file = jsonFile(safe)
        if (!file.exists()) return null
        return try {
            val raw = gson.fromJson(file.readText(), StampSnapshot::class.java) ?: return null
            val map = loadPng(mapFile(safe))
            val logo = loadPng(logoFile(safe))
            raw.copy(
                config = raw.config.copy(logo = logo),
                data = raw.data.copy(mapBitmap = map),
            ).also { cache.put(safe, it) }
        } catch (e: Exception) {
            Log.e(TAG, "Could not read stamp for $id", e)
            null
        }
    }

    @Synchronized
    fun delete(id: String) {
        val safe = safeId(id) ?: return
        cache.remove(safe)
        jsonFile(safe).delete()
        mapFile(safe).delete()
        logoFile(safe).delete()
        insetFile(safe).delete()
    }

    // ---- Picture-in-picture selfie ---------------------------------------------------------------

    /** The selfie for photo [id] is being taken; [awaitInset] waits for it. */
    fun beginInset(id: String) {
        val safe = safeId(id) ?: return
        pendingInsets[safe] = CompletableDeferred()
    }

    /** Saves the selfie for photo [id], or ends the wait without one when [bitmap] is null. */
    fun finishInset(id: String, bitmap: Bitmap?) {
        val safe = safeId(id) ?: return
        try {
            if (bitmap != null && !bitmap.isRecycled) {
                val tmp = File(dir, "$safe.inset.tmp")
                tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                if (!tmp.renameTo(insetFile(safe))) {
                    tmp.copyTo(insetFile(safe), overwrite = true)
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not save the selfie for $id", e)
        } finally {
            pendingInsets.remove(safe)?.complete(Unit)
        }
    }

    /** Photo [id] has a selfie, or one is being taken. */
    fun hasInset(id: String): Boolean {
        val safe = safeId(id) ?: return false
        return pendingInsets.containsKey(safe) || insetFile(safe).exists()
    }

    /** The selfie for photo [id], waiting up to [timeoutMs] while it is still being taken. */
    suspend fun awaitInset(id: String, timeoutMs: Long): Bitmap? {
        val safe = safeId(id) ?: return null
        pendingInsets[safe]?.let { pending -> withTimeoutOrNull(timeoutMs) { pending.await() } }
        return loadBitmap(insetFile(safe))
    }

    private fun savePng(bitmap: Bitmap, file: File) {
        val source = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
        file.outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (source !== bitmap) source.recycle()
    }

    private fun loadPng(file: File): Bitmap? = loadBitmap(file)

    private fun loadBitmap(file: File): Bitmap? =
        if (file.exists()) runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() else null

    private companion object {
        const val TAG = "GeoStampStore"
    }
}
