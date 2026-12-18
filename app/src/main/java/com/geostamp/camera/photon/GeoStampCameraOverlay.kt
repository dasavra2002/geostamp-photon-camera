package com.geostamp.camera.photon

import android.app.Activity
import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.location.Location
import android.speech.RecognizerIntent
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geostamp.camera.ai.VisionAnalyzer
import com.geostamp.camera.data.StampPosition
import com.geostamp.camera.data.WatermarkStyle
import com.geostamp.camera.stamp.BarcodeScanner
import com.geostamp.camera.stamp.FrameWatermarkRenderer
import com.geostamp.camera.stamp.PhotoComposer
import com.geostamp.camera.stamp.WatermarkRenderer
import com.hinnka.mycamera.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZonedDateTime
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Everything GeoStamp adds to PhotonCamera's viewfinder:
 * - the live stamp preview, drawn by the renderer used for saving ([previewModifier] turns it
 *   with the phone, like Photon's own overlays);
 * - the GPS pill with the GeoStamp tools menu (QR/text/caption/voice into the note, attendance
 *   punch-in, stamp on/off, settings, reports);
 * - the geofence banner (inside or outside the current site).
 *
 * [grabFrame] hands over the current viewfinder picture (or null), for the scan tools.
 */
@Composable
fun GeoStampCameraOverlay(
    topPadding: Dp,
    previewModifier: Modifier,
    isFrontCamera: Boolean,
    onSwitchCamera: () -> Unit,
    grabFrame: (onFrame: (Bitmap?) -> Unit) -> Unit,
    isVideo: Boolean = false,
    switchingCameras: Boolean = false,
    onShootAllCameras: () -> Unit = {},
) {
    if (!GeoStamp.isReady) return
    if (!isVideo && GeoStamp.cam.documentMode) DocumentGuide(topPadding)
    StampLivePreview(previewModifier, isVideo)
    AttendanceCameraSwitch(isFrontCamera, onSwitchCamera)
    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = topPadding + 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            GpsPillWithTools(grabFrame, isVideo, onShootAllCameras)
            GeofenceBanner()
            if (switchingCameras) {
                InfoPill(stringResource(R.string.geostamp_switching_cameras))
            } else if (!isVideo && GeoStamp.cam.pipMode && !isFrontCamera) {
                InfoPill(stringResource(R.string.geostamp_pip_on))
            }
        }
    }
}

@Composable
private fun InfoPill(text: String) {
    Text(
        text = text,
        color = Color.White,
        fontSize = 12.sp,
        modifier = Modifier
            .padding(top = 6.dp)
            .clip(RoundedCornerShape(50))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

/** Document mode: a frame to line the page up with, as in the old app. */
@Composable
private fun DocumentGuide(topPadding: Dp) {
    val green = Color(0xFF81C784)
    Box(
        Modifier
            .fillMaxSize()
            .padding(start = 28.dp, end = 28.dp, top = topPadding + 72.dp, bottom = 28.dp)
            .border(2.dp, green, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Text(
            text = stringResource(R.string.geostamp_document_guide),
            color = Color.White,
            fontSize = 12.sp,
            modifier = Modifier
                .padding(bottom = 8.dp)
                .clip(RoundedCornerShape(50))
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

// ---- Live stamp preview ---------------------------------------------------------------------

/** In video mode the classic badge is shown whatever the photo style, as that is what gets recorded. */
@Composable
private fun StampLivePreview(modifier: Modifier, isVideo: Boolean) {
    val settings = GeoStamp.settings
    if (!settings.stampPhotos) return
    val data by GeoStamp.data.collectAsState()
    // Reading the settings here recomposes the preview whenever a stamp option changes.
    val config = settings.snapshot()
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            tick++
        }
    }
    BoxWithConstraints(modifier) {
        val wPx = constraints.maxWidth
        val hPx = constraints.maxHeight
        if (wPx <= 0 || hPx <= 0 || wPx == Int.MAX_VALUE || hPx == Int.MAX_VALUE) return@BoxWithConstraints
        // The photo has the viewfinder's shape; draw the stamp for a 1080 px short side.
        val longShort = max(wPx, hPx).toFloat() / min(wPx, hPx)
        val frameW = if (wPx >= hPx) (1080 * longShort).roundToInt() else 1080
        val frameH = if (wPx >= hPx) 1080 else (1080 * longShort).roundToInt()
        var overlay by remember { mutableStateOf<Bitmap?>(null) }
        val frameStyle = !isVideo && config.watermarkStyle != WatermarkStyle.CLASSIC_GEO_BADGE
        LaunchedEffect(config, data, frameW, frameH, tick, isVideo) {
            overlay = withContext(Dispatchers.Default) {
                runCatching {
                    if (frameStyle) {
                        FrameWatermarkRenderer.renderPreview(frameW, frameH, config, data, ZonedDateTime.now(), null, null)
                    } else {
                        WatermarkRenderer.render(
                            PhotoComposer.stampWidthFor(frameW, frameH, config.size),
                            // In video mode this is what gets burned in, so no placeholder hints.
                            config, data, ZonedDateTime.now(), null, preview = !isVideo,
                        )
                    }
                }.getOrNull()
            }
        }
        val bmp = overlay ?: return@BoxWithConstraints
        val description = stringResource(R.string.geostamp_stamp_preview)
        if (frameStyle) {
            // Frame styles cover the whole photo; not clickable, so taps still focus the camera.
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = description,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            // Same proportions as PhotoComposer.compose: centred, 2 % margin. Tap to move it.
            val frac = (bmp.width.toFloat() / frameW).coerceIn(0.1f, 1f)
            val margin = maxWidth * 0.02f
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = description,
                contentScale = ContentScale.FillWidth,
                modifier = Modifier
                    .align(
                        when (config.position) {
                            StampPosition.BOTTOM -> Alignment.BottomCenter
                            StampPosition.TOP -> Alignment.TopCenter
                            StampPosition.CENTER -> Alignment.Center
                        }
                    )
                    .padding(vertical = margin)
                    .fillMaxWidth(frac)
                    .clickable {
                        val positions = StampPosition.entries
                        settings.position = positions[(config.position.ordinal + 1) % positions.size]
                    },
            )
        }
    }
}

// ---- Attendance punch-in ----------------------------------------------------------------------

/** Switches to the selfie camera when punch mode turns on, and back when it turns off. */
@Composable
private fun AttendanceCameraSwitch(isFrontCamera: Boolean, onSwitchCamera: () -> Unit) {
    val front by rememberUpdatedState(isFrontCamera)
    val switchCamera by rememberUpdatedState(onSwitchCamera)
    val attendance = GeoStamp.cam.attendanceMode
    var lastAttendance by remember { mutableStateOf(attendance) }
    LaunchedEffect(attendance) {
        if (attendance != lastAttendance) {
            lastAttendance = attendance
            if (attendance != front) switchCamera()
        }
    }
    val punchPending by GeoStamp.punchInPending.collectAsState()
    LaunchedEffect(punchPending) {
        if (!punchPending) return@LaunchedEffect
        GeoStamp.consumePunchIn()
        lastAttendance = true
        if (!front) switchCamera()
    }
}

// ---- GPS pill and tools menu --------------------------------------------------------------------

@Composable
private fun GpsPillWithTools(
    grabFrame: (onFrame: (Bitmap?) -> Unit) -> Unit,
    isVideo: Boolean,
    onShootAllCameras: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val data by GeoStamp.data.collectAsState()
    val settings = GeoStamp.settings
    val stampOn = settings.stampPhotos
    val cam = GeoStamp.cam
    val attendance = cam.attendanceMode
    val pip = cam.pipMode
    val document = cam.documentMode
    val hasFix = data.latitude != null && data.longitude != null
    val accuracy = data.accuracyM
    var menuOpen by remember { mutableStateOf(false) }

    val label = when {
        !hasFix -> stringResource(R.string.geostamp_no_fix)
        accuracy != null -> stringResource(R.string.geostamp_gps_accuracy, accuracy.roundToInt())
        else -> stringResource(if (stampOn) R.string.geostamp_stamp_on else R.string.geostamp_stamp_off)
    }
    val tint = when {
        !hasFix || data.isMock == true -> Color(0xFFFF8A65)
        accuracy != null && accuracy > 30f -> Color(0xFFFFD54F)
        else -> Color(0xFF81C784)
    }

    val textWorking = stringResource(R.string.geostamp_working)
    val textNoFrame = stringResource(R.string.geostamp_no_frame)
    val textNoCode = stringResource(R.string.geostamp_no_code)
    val textNoText = stringResource(R.string.geostamp_no_text)
    val textNoCaption = stringResource(R.string.geostamp_no_caption)
    val textVoicePrompt = stringResource(R.string.geostamp_voice_prompt)
    val textVoiceUnavailable = stringResource(R.string.geostamp_voice_unavailable)
    val noteFormat = stringResource(R.string.geostamp_scanned)

    fun setNote(text: String) {
        GeoStamp.setNote(text)
        GeoStamp.toast(String.format(noteFormat, text))
    }

    /** Reads the viewfinder with [analyze]; a non-blank result becomes the stamp note. */
    fun analyzeFrame(notFound: String, analyze: suspend (Bitmap) -> String?) {
        GeoStamp.toast(textWorking)
        grabFrame { frame ->
            if (frame == null) {
                GeoStamp.toast(textNoFrame)
                return@grabFrame
            }
            scope.launch {
                val result = withContext(Dispatchers.Default) {
                    try {
                        runCatching { analyze(frame) }.getOrNull()
                    } finally {
                        frame.recycle()
                    }
                }
                if (result.isNullOrBlank()) GeoStamp.toast(notFound) else setNote(result)
            }
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) setNote(text)
        }
    }

    Box {
        Surface(
            color = Color.Black.copy(alpha = 0.55f),
            shape = RoundedCornerShape(50),
            modifier = Modifier.clip(RoundedCornerShape(50)),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier
                        .clickable { context.startActivity(GeoStampActivity.intent(context)) }
                        .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = if (hasFix) Icons.Filled.LocationOn else Icons.Filled.LocationOff,
                        contentDescription = stringResource(R.string.geostamp_open),
                        tint = tint,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(text = label, color = Color.White, fontSize = 12.sp)
                    if (!stampOn) {
                        Text(
                            text = "· " + stringResource(R.string.geostamp_stamp_off),
                            color = Color.White.copy(alpha = 0.6f),
                            fontSize = 12.sp,
                        )
                    }
                }
                Icon(
                    imageVector = Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.geostamp_tools),
                    tint = Color.White,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { menuOpen = true }
                        .padding(4.dp)
                        .size(16.dp),
                )
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.geostamp_tool_scan_code)) },
                onClick = {
                    menuOpen = false
                    analyzeFrame(textNoCode) { BarcodeScanner.scan(it) }
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.geostamp_tool_read_text)) },
                onClick = {
                    menuOpen = false
                    analyzeFrame(textNoText) { bmp ->
                        VisionAnalyzer.recognizeText(bmp)
                            ?.lines()?.firstOrNull { it.isNotBlank() }?.take(80)
                    }
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.geostamp_tool_caption)) },
                onClick = {
                    menuOpen = false
                    analyzeFrame(textNoCaption) { VisionAnalyzer.autoCaption(it) }
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.geostamp_tool_voice)) },
                onClick = {
                    menuOpen = false
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, textVoicePrompt)
                    }
                    try {
                        voiceLauncher.launch(intent)
                    } catch (_: ActivityNotFoundException) {
                        GeoStamp.toast(textVoiceUnavailable)
                    }
                },
            )
            DropdownMenuItem(
                text = {
                    Text(stringResource(if (attendance) R.string.geostamp_tool_punch_off else R.string.geostamp_tool_punch_on))
                },
                onClick = {
                    menuOpen = false
                    GeoStamp.setAttendanceMode(!attendance)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(if (stampOn) R.string.geostamp_tool_stamp_off else R.string.geostamp_tool_stamp_on)) },
                onClick = {
                    menuOpen = false
                    settings.stampPhotos = !stampOn
                },
            )
            if (!isVideo) {
                DropdownMenuItem(
                    text = { Text(stringResource(if (pip) R.string.geostamp_tool_pip_off else R.string.geostamp_tool_pip_on)) },
                    onClick = {
                        menuOpen = false
                        cam.pipMode = !pip
                    },
                )
                DropdownMenuItem(
                    text = {
                        Text(stringResource(if (document) R.string.geostamp_tool_document_off else R.string.geostamp_tool_document_on))
                    },
                    onClick = {
                        menuOpen = false
                        cam.documentMode = !document
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.geostamp_tool_all_cameras)) },
                    onClick = {
                        menuOpen = false
                        onShootAllCameras()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.geostamp_open)) },
                onClick = {
                    menuOpen = false
                    context.startActivity(GeoStampActivity.intent(context))
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.geostamp_tab_reports)) },
                onClick = {
                    menuOpen = false
                    context.startActivity(GeoStampActivity.intent(context, GeoStampActivity.Screen.GALLERY))
                },
            )
        }
    }
}

// ---- Geofence banner ------------------------------------------------------------------------------

/** Whether the phone is inside a saved site, or the pinned site, like the old camera screen. */
@Composable
private fun GeofenceBanner() {
    val data by GeoStamp.data.collectAsState()
    val lat = data.latitude ?: return
    val lon = data.longitude ?: return
    val geofences = GeoStamp.geofences
    val settings = GeoStamp.settings
    val siteCount = geofences.sites.size
    val active = remember(lat, lon, siteCount) { geofences.findActiveSite(lat, lon) }
    val nearest = remember(lat, lon, siteCount) { geofences.findNearestSite(lat, lon) }
    val pinLat = settings.siteLat
    val pinLon = settings.siteLon
    val pinRadius = settings.siteRadiusM
    val pinName = settings.siteName.ifBlank { null } ?: stringResource(R.string.geostamp_site_pin)

    val (inside, text) = when {
        active != null -> true to stringResource(
            R.string.geostamp_geofence_inside, active.first.name, active.second.roundToInt(),
        )
        nearest != null -> false to stringResource(
            R.string.geostamp_geofence_outside, nearest.first.name, nearest.second.roundToInt(),
            nearest.first.radiusMeters.roundToInt(),
        )
        pinLat != null && pinLon != null -> {
            val result = FloatArray(1)
            Location.distanceBetween(lat, lon, pinLat, pinLon, result)
            val distance = result[0].roundToInt()
            if (result[0] <= pinRadius) {
                true to stringResource(R.string.geostamp_geofence_inside, pinName, distance)
            } else {
                false to stringResource(R.string.geostamp_geofence_outside, pinName, distance, pinRadius.roundToInt())
            }
        }
        else -> return
    }
    Row(
        modifier = Modifier
            .padding(top = 6.dp)
            .clip(RoundedCornerShape(50))
            .background(if (inside) Color(0xCC1B5E20) else Color(0xCCB71C1C))
            .padding(horizontal = 10.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = if (inside) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(12.dp),
        )
        Text(text = text, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
