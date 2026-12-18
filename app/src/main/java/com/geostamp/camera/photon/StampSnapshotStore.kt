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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File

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
)

/**
 * Keeps one [StampSnapshot] per photo in app storage: `geostamp/<photoId>.json`, plus the map
 * and logo as PNG files next to it (Gson can't hold bitmaps).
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
    }

    private fun savePng(bitmap: Bitmap, file: File) {
        val source = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
        file.outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (source !== bitmap) source.recycle()
    }

    private fun loadPng(file: File): Bitmap? =
        if (file.exists()) runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() else null

    private companion object {
        const val TAG = "GeoStampStore"
    }
}
