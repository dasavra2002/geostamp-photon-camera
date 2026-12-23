package com.geostamp.camera.extras

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geostamp.camera.photon.GeoStamp
import com.hinnka.mycamera.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Video bookmarks: a Tag button while filming marks moments with the time and GPS fix. The tags
 * become chapter marks in the MP4 ([Mp4Chapters]) and go into the Reports CSV/KML exports. When the
 * recording is saved, the tags go to `Documents/GeoStamp/VideoTags/<video name>.tags.json`
 * (Android doesn't let apps put non-media files in the camera folder).
 */
object VideoBookmarks {
    private const val TAG = "VideoBookmarks"
    private val RELATIVE_DIR = Environment.DIRECTORY_DOCUMENTS + "/GeoStamp/VideoTags/"

    private data class Mark(
        val recordedMs: Long,
        val videoMs: Long,
        val wallClockMs: Long,
        val latitude: Double?,
        val longitude: Double?,
        val accuracyM: Float?,
        val altitudeM: Double?,
        val site: String,
    )

    private val marks = mutableListOf<Mark>()
    private var speedFactor = 1.0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val countState = MutableStateFlow(0)
    /** Tags in the recording that is running now. */
    val count: StateFlow<Int> = countState.asStateFlow()

    /**
     * A recording started. [speedFactor] converts recording time into playback time:
     * 2.0 for 2x slow motion, 1/60 for a time-lapse that keeps one frame every 2 s at 30 fps.
     */
    @Synchronized
    fun start(speedFactor: Double) {
        marks.clear()
        this.speedFactor = speedFactor
        countState.value = 0
    }

    /** Marks the moment [recordedMs] into the running recording. */
    @Synchronized
    fun add(recordedMs: Long) {
        val location = GeoStamp.currentLocation()
        val site = if (GeoStamp.isReady) runCatching { GeoStamp.settings.snapshot().siteName }.getOrDefault("") else ""
        marks += Mark(
            recordedMs = recordedMs,
            videoMs = (recordedMs * speedFactor).toLong(),
            wallClockMs = System.currentTimeMillis(),
            latitude = location?.latitude,
            longitude = location?.longitude,
            accuracyM = location?.takeIf { it.hasAccuracy() }?.accuracy,
            altitudeM = location?.takeIf { it.hasAltitude() }?.altitude,
            site = site,
        )
        countState.value = marks.size
    }

    /** The recording was saved as [videoUri] (null if it failed); writes its tags file. */
    fun finish(context: Context, videoUri: Uri?) {
        val taken: List<Mark>
        synchronized(this) {
            taken = marks.toList()
            marks.clear()
            countState.value = 0
        }
        if (videoUri == null || taken.isEmpty()) return
        val app = context.applicationContext
        scope.launch {
            try {
                val videoName = displayName(app, videoUri) ?: "video_${System.currentTimeMillis()}.mp4"
                val json = toJson(videoName, videoUri, taken)
                // App-private copy for the Reports exports (CSV/KML) and the MP4 chapters.
                File(privateDir(app).apply { mkdirs() }, videoName.substringBeforeLast('.') + ".tags.json").writeText(json)
                Mp4Chapters.addTo(app, videoUri, taken.mapIndexed { i, m -> m.videoMs to "Tag ${i + 1}" })
                write(app, videoName, json)
            } catch (e: Exception) {
                Log.w(TAG, "Could not save video tags", e)
            }
        }
    }

    private fun toJson(videoName: String, videoUri: Uri, marks: List<Mark>): String {
        val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val tags = JSONArray()
        marks.forEachIndexed { i, m ->
            tags.put(JSONObject().apply {
                put("index", i + 1)
                put("videoTimeMs", m.videoMs)
                put("videoTime", formatTime(m.videoMs))
                put("recordedMs", m.recordedMs)
                put("time", iso.format(Instant.ofEpochMilli(m.wallClockMs).atZone(ZoneId.systemDefault())))
                m.latitude?.let { put("latitude", it) }
                m.longitude?.let { put("longitude", it) }
                m.accuracyM?.let { put("accuracyM", it.toDouble()) }
                m.altitudeM?.let { put("altitudeM", it) }
                if (m.site.isNotBlank()) put("site", m.site)
            })
        }
        return JSONObject().apply {
            put("video", videoName)
            put("videoUri", videoUri.toString())
            put("speedFactor", speedFactor)
            put("tags", tags)
        }.toString(2)
    }

    /** One saved tag, for reports. */
    data class SavedTag(
        val video: String,
        val index: Int,
        val videoTime: String,
        val time: String,
        val latitude: Double?,
        val longitude: Double?,
        val altitudeM: Double?,
        val site: String?,
    )

    private fun privateDir(context: Context) = File(context.filesDir, "geostamp/video_tags")

    /** Every tag saved by this app, oldest video first. Call off the main thread. */
    fun loadAll(context: Context): List<SavedTag> {
        val files = privateDir(context).listFiles { f -> f.name.endsWith(".tags.json") }?.sortedBy { it.lastModified() }
            ?: return emptyList()
        return files.flatMap { file ->
            runCatching {
                val root = JSONObject(file.readText())
                val video = root.optString("video", file.name.removeSuffix(".tags.json"))
                val tags = root.optJSONArray("tags") ?: JSONArray()
                (0 until tags.length()).map { i ->
                    val t = tags.getJSONObject(i)
                    SavedTag(
                        video = video,
                        index = t.optInt("index", i + 1),
                        videoTime = t.optString("videoTime"),
                        time = t.optString("time"),
                        latitude = t.optDouble("latitude").takeUnless { it.isNaN() },
                        longitude = t.optDouble("longitude").takeUnless { it.isNaN() },
                        altitudeM = t.optDouble("altitudeM").takeUnless { it.isNaN() },
                        site = t.optString("site").takeIf { it.isNotBlank() },
                    )
                }
            }.getOrElse {
                Log.w(TAG, "Unreadable tags file ${file.name}", it)
                emptyList()
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms / 1000
        return String.format(java.util.Locale.ROOT, "%02d:%02d:%02d.%03d",
            totalSeconds / 3600, (totalSeconds / 60) % 60, totalSeconds % 60, ms % 1000)
    }

    private fun displayName(context: Context, uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun write(context: Context, videoName: String, json: String) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, videoName.substringBeforeLast('.') + ".tags.json")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DIR)
        }
        val resolver = context.contentResolver
        val target = resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: error("MediaStore refused the tags file")
        resolver.openOutputStream(target)?.use { it.write(json.toByteArray()) }
            ?: error("Could not open the tags file")
        Log.i(TAG, "Saved ${RELATIVE_DIR}${videoName}.tags.json")
    }
}

/** The Tag button shown while a video records; shows how many tags this recording has. */
@Composable
fun VideoTagButton(onTag: () -> Unit, modifier: Modifier = Modifier) {
    val count by VideoBookmarks.count.collectAsState()
    Surface(
        onClick = onTag,
        color = Color.Black.copy(alpha = 0.6f),
        contentColor = Color.White,
        shape = RoundedCornerShape(20.dp),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Icon(Icons.Filled.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (count > 0) stringResource(R.string.extras_video_tag_count, count)
                else stringResource(R.string.extras_video_tag),
                fontSize = 13.sp,
            )
        }
    }
}
