package com.geostamp.camera.extras.tools

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import com.hinnka.mycamera.R
import com.hinnka.mycamera.gallery.PhotoSavePath
import com.hinnka.mycamera.ui.theme.AccentColor
import com.hinnka.mycamera.ui.theme.PhotonCameraTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Photo tools that work on photos already taken: focus stacking, panorama stitching and
 * dynamic range optimisation. Results are saved as new JPEGs next to the camera's photos,
 * keeping the first source photo's GPS position and date.
 */
class ExtrasToolsActivity : ComponentActivity() {

    enum class Tool { FOCUS_STACK, PANORAMA, DRO }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val tool = runCatching { Tool.valueOf(intent.getStringExtra(EXTRA_TOOL).orEmpty()) }
            .getOrDefault(Tool.DRO)
        setContent {
            PhotonCameraTheme {
                ToolScreen(tool = tool, onBack = { finish() })
            }
        }
    }

    companion object {
        private const val EXTRA_TOOL = "geostamp_extras_tool"

        fun intent(context: Context, tool: Tool): Intent =
            Intent(context, ExtrasToolsActivity::class.java).putExtra(EXTRA_TOOL, tool.name)
    }
}

private const val MAX_PHOTOS = 30

private sealed interface ToolState {
    data object Idle : ToolState
    data class Working(val progress: Float) : ToolState
    data class Done(val preview: ImageBitmap, val savedUri: Uri) : ToolState
    data class Failed(val message: String) : ToolState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolScreen(tool: ExtrasToolsActivity.Tool, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var inputs by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var state by remember { mutableStateOf<ToolState>(ToolState.Idle) }
    var strength by rememberSaveable { mutableFloatStateOf(0.6f) }
    val multi = tool != ExtrasToolsActivity.Tool.DRO

    val pickMany = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS),
    ) { uris ->
        if (uris.isNotEmpty()) {
            inputs = uris
            state = ToolState.Idle
        }
    }
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            inputs = listOf(uri)
            state = ToolState.Idle
        }
    }

    val titleRes = when (tool) {
        ExtrasToolsActivity.Tool.FOCUS_STACK -> R.string.extras_tool_focus_stack
        ExtrasToolsActivity.Tool.PANORAMA -> R.string.extras_tool_panorama
        ExtrasToolsActivity.Tool.DRO -> R.string.extras_tool_dro
    }
    val helpRes = when (tool) {
        ExtrasToolsActivity.Tool.FOCUS_STACK -> R.string.extras_tool_focus_stack_help
        ExtrasToolsActivity.Tool.PANORAMA -> R.string.extras_tool_panorama_help
        ExtrasToolsActivity.Tool.DRO -> R.string.extras_tool_dro_help
    }
    val minInputs = if (multi) 2 else 1
    val working = state is ToolState.Working

    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(titleRes)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.extras_tool_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Black,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                ),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(helpRes), color = Color.White.copy(alpha = 0.7f))

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    enabled = !working,
                    onClick = {
                        val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        if (multi) pickMany.launch(request) else pickOne.launch(request)
                    },
                ) {
                    Text(stringResource(if (multi) R.string.extras_tool_pick_photos else R.string.extras_tool_pick_photo))
                }
                Button(
                    enabled = !working && inputs.size >= minInputs,
                    onClick = {
                        val chosen = inputs
                        state = ToolState.Working(0f)
                        scope.launch {
                            state = try {
                                val result = withContext(Dispatchers.Default) {
                                    runTool(context, tool, chosen, strength) { p ->
                                        state = ToolState.Working(p)
                                    }
                                }
                                result
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: StitchException) {
                                ToolState.Failed(
                                    when (e.reason) {
                                        StitchException.Reason.NO_OVERLAP ->
                                            context.getString(R.string.extras_tool_error_no_overlap, e.photoIndex, e.photoIndex + 1)
                                        StitchException.Reason.TOO_LARGE ->
                                            context.getString(R.string.extras_tool_error_too_large)
                                    },
                                )
                            } catch (e: SizeMismatchException) {
                                ToolState.Failed(context.getString(R.string.extras_tool_error_size, e.photoIndex + 1))
                            } catch (e: OutOfMemoryError) {
                                ToolState.Failed(context.getString(R.string.extras_tool_error_memory))
                            } catch (e: Exception) {
                                ToolState.Failed(context.getString(R.string.extras_tool_error_generic, e.localizedMessage ?: e.javaClass.simpleName))
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.extras_tool_run))
                }
            }

            if (inputs.isNotEmpty()) {
                Text(
                    pluralStringResource(R.plurals.extras_tool_selected, inputs.size, inputs.size),
                    color = Color.White,
                )
            }
            if (multi && inputs.size == 1) {
                Text(stringResource(R.string.extras_tool_need_two), color = AccentColor)
            }

            if (tool == ExtrasToolsActivity.Tool.DRO) {
                Text(stringResource(R.string.extras_tool_dro_strength, (strength * 100).roundToInt()), color = Color.White)
                Slider(value = strength, onValueChange = { strength = it }, valueRange = 0.1f..1f, enabled = !working)
            }

            when (val s = state) {
                ToolState.Idle -> Unit
                is ToolState.Working -> {
                    Text(stringResource(R.string.extras_tool_working), color = Color.White)
                    LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                }
                is ToolState.Done -> {
                    Text(stringResource(R.string.extras_tool_saved), color = AccentColor)
                    Image(
                        bitmap = s.preview,
                        contentDescription = stringResource(R.string.extras_tool_result),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 480.dp)
                            .background(Color.DarkGray),
                    )
                    OutlinedButton(onClick = {
                        val view = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(s.savedUri, "image/jpeg")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        runCatching { context.startActivity(view) }
                    }) {
                        Text(stringResource(R.string.extras_tool_open))
                    }
                }
                is ToolState.Failed -> Text(s.message, color = Color(0xFFFF6B6B))
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Processing
// ---------------------------------------------------------------------------------------------

/** Longest side used per tool, to keep memory use within a large heap. */
private const val STACK_MAX_SIDE = 4000
private const val PANORAMA_MAX_HEIGHT = 1800
private const val DRO_MAX_SIDE = 5000
private const val DEFAULT_FOCAL_35MM = 26f

private suspend fun runTool(
    context: Context,
    tool: ExtrasToolsActivity.Tool,
    inputs: List<Uri>,
    strength: Float,
    progress: (Float) -> Unit,
): ToolState {
    val result: Rgb = when (tool) {
        ExtrasToolsActivity.Tool.FOCUS_STACK -> {
            focusStack(
                count = inputs.size,
                load = { decode(context, inputs[it], STACK_MAX_SIDE) },
                progress = { progress(0.9f * it) },
            )
        }
        ExtrasToolsActivity.Tool.PANORAMA -> {
            val frames = inputs.mapIndexed { i, uri ->
                decodeToHeight(context, uri, PANORAMA_MAX_HEIGHT).also { progress(0.2f * (i + 1) / inputs.size) }
            }
            val focal35 = readFocal35mm(context, inputs.first()) ?: DEFAULT_FOCAL_35MM
            val focalPx = focalPxFrom35mm(focal35, frames[0].width, frames[0].height)
            stitchPanorama(frames, focalPx) { progress(0.2f + 0.7f * it) }
        }
        ExtrasToolsActivity.Tool.DRO -> {
            val img = decode(context, inputs.first(), DRO_MAX_SIDE)
            progress(0.1f)
            dynamicRangeOptimise(img, strength) { progress(0.1f + 0.8f * it) }
        }
    }
    val bitmap = Bitmap.createBitmap(result.pixels, result.width, result.height, Bitmap.Config.ARGB_8888)
    val uri = saveJpeg(context, bitmap, inputs.first(), tool)
    progress(1f)
    val previewScale = max(1, max(bitmap.width, bitmap.height) / 1600)
    val preview = if (previewScale > 1) {
        Bitmap.createScaledBitmap(bitmap, bitmap.width / previewScale, bitmap.height / previewScale, true)
    } else {
        bitmap
    }
    return ToolState.Done(preview.asImageBitmap(), uri)
}

private fun decodeBitmap(context: Context, uri: Uri, targetSize: (Int, Int) -> Pair<Int, Int>?): Bitmap {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_DEFAULT
        targetSize(info.size.width, info.size.height)?.let { (w, h) -> decoder.setTargetSize(w, h) }
    }.let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false) }
}

private fun Bitmap.toRgb(): Rgb {
    val out = Rgb(width, height)
    getPixels(out.pixels, 0, width, 0, 0, width, height)
    // Opaque pixels only: stitching treats a 0 pixel as empty.
    for (i in out.pixels.indices) out.pixels[i] = out.pixels[i] or (0xFF shl 24)
    recycle()
    return out
}

private fun decode(context: Context, uri: Uri, maxSide: Int): Rgb =
    decodeBitmap(context, uri) { w, h ->
        val longest = max(w, h)
        if (longest <= maxSide) null else (w * maxSide / longest) to (h * maxSide / longest)
    }.toRgb()

private fun decodeToHeight(context: Context, uri: Uri, maxHeight: Int): Rgb =
    decodeBitmap(context, uri) { w, h ->
        if (h <= maxHeight) null else (w * maxHeight / h) to maxHeight
    }.toRgb()

private fun readFocal35mm(context: Context, uri: Uri): Float? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { stream ->
        val exif = ExifInterface(stream)
        exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0).takeIf { it > 0 }?.toFloat()
    }
}.getOrNull()

/** EXIF tags carried over from the first source photo. */
private val COPIED_TAGS = listOf(
    ExifInterface.TAG_DATETIME,
    ExifInterface.TAG_DATETIME_ORIGINAL,
    ExifInterface.TAG_DATETIME_DIGITIZED,
    ExifInterface.TAG_OFFSET_TIME,
    ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
    ExifInterface.TAG_MAKE,
    ExifInterface.TAG_MODEL,
    ExifInterface.TAG_GPS_LATITUDE,
    ExifInterface.TAG_GPS_LATITUDE_REF,
    ExifInterface.TAG_GPS_LONGITUDE,
    ExifInterface.TAG_GPS_LONGITUDE_REF,
    ExifInterface.TAG_GPS_ALTITUDE,
    ExifInterface.TAG_GPS_ALTITUDE_REF,
    ExifInterface.TAG_GPS_TIMESTAMP,
    ExifInterface.TAG_GPS_DATESTAMP,
    ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
    ExifInterface.TAG_GPS_PROCESSING_METHOD,
    ExifInterface.TAG_GPS_IMG_DIRECTION,
    ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
    ExifInterface.TAG_IMAGE_DESCRIPTION,
)

private fun saveJpeg(context: Context, bitmap: Bitmap, source: Uri, tool: ExtrasToolsActivity.Tool): Uri {
    val temp = File.createTempFile("extras_tool", ".jpg", context.cacheDir)
    try {
        temp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val sourceExif = runCatching {
            context.contentResolver.openInputStream(source)?.use { ExifInterface(it) }
        }.getOrNull()
        val exif = ExifInterface(temp)
        if (sourceExif != null) {
            for (tag in COPIED_TAGS) sourceExif.getAttribute(tag)?.let { exif.setAttribute(tag, it) }
        }
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, context.getString(R.string.app_name))
        exif.saveAttributes()

        val suffix = when (tool) {
            ExtrasToolsActivity.Tool.FOCUS_STACK -> "STACK"
            ExtrasToolsActivity.Tool.PANORAMA -> "PANO"
            ExtrasToolsActivity.Tool.DRO -> "DRO"
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "IMG_${stamp}_$suffix.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, PhotoSavePath.DCIM_PHOTON.relativePath)
            put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException(context.getString(R.string.extras_tool_error_save))
        try {
            resolver.openOutputStream(uri)?.use { out -> temp.inputStream().use { it.copyTo(out) } }
                ?: throw IllegalStateException(context.getString(R.string.extras_tool_error_save))
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    } finally {
        temp.delete()
    }
}
