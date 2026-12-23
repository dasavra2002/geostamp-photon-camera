package com.geostamp.camera.extras

import android.Manifest
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hinnka.mycamera.R
import com.hinnka.mycamera.ui.components.SliderSettingItem
import com.hinnka.mycamera.ui.settings.DropdownSettingItem
import com.hinnka.mycamera.ui.settings.NavigationSettingItem
import com.hinnka.mycamera.ui.settings.SettingsSection
import com.hinnka.mycamera.ui.settings.SwitchSettingItem
import kotlin.math.roundToInt

private val INTERVAL_COUNTS = listOf(0, 3, 5, 10, 20, 50, 100, 200, 500, 999)
private val FOCUS_BRACKET_FRAMES = listOf(0, 3, 5, 7, 10, 15, 20, 30)
private val INTERVAL_SECONDS = listOf(1, 2, 3, 5, 10, 15, 30, 60, 120, 300, 600, 1800, 3600)

@Composable
private fun ExtrasDivider() {
    HorizontalDivider(color = Color.White.copy(alpha = 0.1f), modifier = Modifier.padding(vertical = 8.dp))
}

/** Settings > Assist: zebra stripes, frame guides and the ghost overlay. */
@Composable
fun ExtrasViewfinderSettings() {
    val context = LocalContext.current
    val settings = remember(context) { ExtrasSettings.get(context) }
    val zebra by settings.zebraEnabled.flow.collectAsState()
    val zebraThreshold by settings.zebraThresholdPercent.flow.collectAsState()
    val guide by settings.frameGuide.flow.collectAsState()
    val ghost by settings.ghostEnabled.flow.collectAsState()
    val ghostSource by settings.ghostSource.flow.collectAsState()
    val ghostUri by settings.ghostImageUri.flow.collectAsState()
    val ghostOpacity by settings.ghostOpacityPercent.flow.collectAsState()

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            settings.ghostImageUri.value = uri.toString()
            settings.ghostSource.value = GhostSource.PICKED_IMAGE
        }
    }

    Spacer(Modifier.height(16.dp))
    SettingsSection(title = stringResource(R.string.extras_section_viewfinder)) {
        SwitchSettingItem(
            title = stringResource(R.string.extras_zebra),
            description = stringResource(R.string.extras_zebra_description),
            checked = zebra,
            onCheckedChange = { settings.zebraEnabled.value = it },
        )
        if (zebra) {
            SliderSettingItem(
                title = stringResource(R.string.extras_zebra_threshold),
                value = zebraThreshold.toFloat(),
                valueRange = ExtrasSettings.ZEBRA_THRESHOLD_RANGE.first.toFloat()..ExtrasSettings.ZEBRA_THRESHOLD_RANGE.last.toFloat(),
                onValueChange = { settings.zebraThresholdPercent.value = it.roundToInt() },
                valueTextFormatter = { "${it.roundToInt()}%" },
                resetValue = 95f,
                onResetValue = { settings.zebraThresholdPercent.value = it.roundToInt() },
            )
        }

        ExtrasDivider()

        val guideLabels = FrameGuide.entries.associateWith { stringResource(it.labelRes) }
        DropdownSettingItem(
            title = stringResource(R.string.extras_frame_guide),
            description = stringResource(R.string.extras_frame_guide_description),
            value = guideLabels.getValue(guide),
            options = guideLabels.values.toList(),
            isLoading = false,
            onExpanded = {},
            onOptionSelected = { label -> settings.frameGuide.value = guideLabels.entries.first { it.value == label }.key },
        )

        ExtrasDivider()

        SwitchSettingItem(
            title = stringResource(R.string.extras_ghost),
            description = stringResource(R.string.extras_ghost_description),
            checked = ghost,
            onCheckedChange = { settings.ghostEnabled.value = it },
        )
        if (ghost) {
            val sourceLabels = GhostSource.entries.associateWith { stringResource(it.labelRes) }
            DropdownSettingItem(
                title = stringResource(R.string.extras_ghost_source),
                value = sourceLabels.getValue(ghostSource),
                options = sourceLabels.values.toList(),
                isLoading = false,
                onExpanded = {},
                onOptionSelected = { label ->
                    val source = sourceLabels.entries.first { it.value == label }.key
                    if (source == GhostSource.PICKED_IMAGE && ghostUri == null) {
                        pickImage.launch(arrayOf("image/*"))
                    } else {
                        settings.ghostSource.value = source
                    }
                },
            )
            if (ghostSource == GhostSource.PICKED_IMAGE) {
                NavigationSettingItem(
                    title = stringResource(R.string.extras_ghost_pick),
                    description = stringResource(
                        if (ghostUri == null) R.string.extras_ghost_pick_none else R.string.extras_ghost_pick_change
                    ),
                    onClick = { pickImage.launch(arrayOf("image/*")) },
                )
            }
            SliderSettingItem(
                title = stringResource(R.string.extras_ghost_opacity),
                value = ghostOpacity.toFloat(),
                valueRange = ExtrasSettings.GHOST_OPACITY_RANGE.first.toFloat()..ExtrasSettings.GHOST_OPACITY_RANGE.last.toFloat(),
                onValueChange = { settings.ghostOpacityPercent.value = it.roundToInt() },
                valueTextFormatter = { "${it.roundToInt()}%" },
                resetValue = 40f,
                onResetValue = { settings.ghostOpacityPercent.value = it.roundToInt() },
            )
        }
    }
}

/** Settings > Photo mode: interval shooting and auto-level. */
@Composable
fun ExtrasCaptureSettings() {
    val context = LocalContext.current
    val settings = remember(context) { ExtrasSettings.get(context) }
    val count by settings.intervalCount.flow.collectAsState()
    val seconds by settings.intervalSeconds.flow.collectAsState()
    val autoLevel by settings.autoLevel.flow.collectAsState()

    Spacer(Modifier.height(16.dp))
    SettingsSection(title = stringResource(R.string.extras_section_capture)) {
        val off = stringResource(R.string.extras_off)
        val countLabels = INTERVAL_COUNTS.associateWith { n ->
            if (n == 0) off else pluralStringResource(R.plurals.extras_interval_photos, n, n)
        }
        val currentCount = INTERVAL_COUNTS.minBy { kotlin.math.abs(it - count) }
        DropdownSettingItem(
            title = stringResource(R.string.extras_interval),
            description = stringResource(R.string.extras_interval_description),
            value = countLabels.getValue(currentCount),
            options = countLabels.values.toList(),
            isLoading = false,
            onExpanded = {},
            onOptionSelected = { label -> settings.intervalCount.value = countLabels.entries.first { it.value == label }.key },
        )
        if (count > 1) {
            val secondLabels = INTERVAL_SECONDS.associateWith { formatSeconds(it) }
            val currentSeconds = INTERVAL_SECONDS.minBy { kotlin.math.abs(it - seconds) }
            DropdownSettingItem(
                title = stringResource(R.string.extras_interval_every),
                value = secondLabels.getValue(currentSeconds),
                options = secondLabels.values.toList(),
                isLoading = false,
                onExpanded = {},
                onOptionSelected = { label ->
                    settings.intervalSeconds.value = secondLabels.entries.first { it.value == label }.key
                },
            )
        }

        ExtrasDivider()

        val bracketFrames by settings.focusBracketFrames.flow.collectAsState()
        val bracketRange by settings.focusBracketRange.flow.collectAsState()
        val frameLabels = FOCUS_BRACKET_FRAMES.associateWith { n ->
            if (n == 0) off else pluralStringResource(R.plurals.extras_interval_photos, n, n)
        }
        DropdownSettingItem(
            title = stringResource(R.string.extras_focus_bracket),
            description = stringResource(R.string.extras_focus_bracket_description),
            value = frameLabels.getValue(FOCUS_BRACKET_FRAMES.minBy { kotlin.math.abs(it - bracketFrames) }),
            options = frameLabels.values.toList(),
            isLoading = false,
            onExpanded = {},
            onOptionSelected = { label -> settings.focusBracketFrames.value = frameLabels.entries.first { it.value == label }.key },
        )
        if (bracketFrames > 1) {
            val rangeLabels = FocusBracketRange.entries.associateWith { stringResource(it.labelRes) }
            DropdownSettingItem(
                title = stringResource(R.string.extras_focus_bracket_range),
                value = rangeLabels.getValue(bracketRange),
                options = rangeLabels.values.toList(),
                isLoading = false,
                onExpanded = {},
                onOptionSelected = { label -> settings.focusBracketRange.value = rangeLabels.entries.first { it.value == label }.key },
            )
        }

        ExtrasDivider()

        SwitchSettingItem(
            title = stringResource(R.string.extras_auto_level),
            description = stringResource(R.string.extras_auto_level_description),
            checked = autoLevel,
            onCheckedChange = { settings.autoLevel.value = it },
        )
    }
}

@Composable
private fun formatSeconds(seconds: Int): String = when {
    seconds < 60 -> pluralStringResource(R.plurals.extras_seconds, seconds, seconds)
    seconds % 60 == 0 -> pluralStringResource(R.plurals.extras_minutes, seconds / 60, seconds / 60)
    else -> pluralStringResource(R.plurals.extras_seconds, seconds, seconds)
}

/** Settings > System & controls: clap, voice and remote shutter. */
@Composable
fun ExtrasShutterSettings() {
    val context = LocalContext.current
    val settings = remember(context) { ExtrasSettings.get(context) }
    val clap by settings.clapShutter.flow.collectAsState()
    val sensitivity by settings.clapSensitivityPercent.flow.collectAsState()
    val voice by settings.voiceShutter.flow.collectAsState()
    val remote by settings.remoteButtons.flow.collectAsState()

    // Turning on a microphone trigger asks for the microphone first.
    val pendingMicSetting = remember { mutableStateOf<ExtrasSettings.BoolSetting?>(null) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pendingMicSetting.value?.value = true
        pendingMicSetting.value = null
    }
    fun enableWithMic(setting: ExtrasSettings.BoolSetting, on: Boolean) {
        if (!on || hasMicPermission(context)) {
            setting.value = on
        } else {
            pendingMicSetting.value = setting
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    Spacer(Modifier.height(16.dp))
    SettingsSection(title = stringResource(R.string.extras_section_shutter)) {
        SwitchSettingItem(
            title = stringResource(R.string.extras_clap_shutter),
            description = stringResource(R.string.extras_clap_shutter_description),
            checked = clap,
            onCheckedChange = { enableWithMic(settings.clapShutter, it) },
        )
        if (clap) {
            SliderSettingItem(
                title = stringResource(R.string.extras_clap_sensitivity),
                value = sensitivity.toFloat(),
                valueRange = ExtrasSettings.CLAP_SENSITIVITY_RANGE.first.toFloat()..ExtrasSettings.CLAP_SENSITIVITY_RANGE.last.toFloat(),
                onValueChange = { settings.clapSensitivityPercent.value = it.roundToInt() },
                valueTextFormatter = { "${it.roundToInt()}%" },
                resetValue = 60f,
                onResetValue = { settings.clapSensitivityPercent.value = it.roundToInt() },
            )
        }

        ExtrasDivider()

        SwitchSettingItem(
            title = stringResource(R.string.extras_voice_shutter),
            description = stringResource(R.string.extras_voice_shutter_description),
            checked = voice,
            onCheckedChange = { enableWithMic(settings.voiceShutter, it) },
        )

        ExtrasDivider()

        SwitchSettingItem(
            title = stringResource(R.string.extras_remote_buttons),
            description = stringResource(R.string.extras_remote_buttons_description),
            checked = remote,
            onCheckedChange = { settings.remoteButtons.value = it },
        )
    }
}

private val TIME_LAPSE_INTERVALS_MS = listOf(0, 500, 1000, 2000, 3000, 5000, 10_000, 30_000, 60_000)

/** Settings > Video: GPS in video files and time-lapse. */
@Composable
fun ExtrasVideoSettings() {
    val context = LocalContext.current
    val settings = remember(context) { ExtrasSettings.get(context) }
    val location by settings.videoLocation.flow.collectAsState()
    val timeLapse by settings.timeLapseIntervalMs.flow.collectAsState()

    Spacer(Modifier.height(16.dp))
    SettingsSection(title = stringResource(R.string.extras_section_video)) {
        SwitchSettingItem(
            title = stringResource(R.string.extras_video_location),
            description = stringResource(R.string.extras_video_location_description),
            checked = location,
            onCheckedChange = { settings.videoLocation.value = it },
        )

        ExtrasDivider()

        val off = stringResource(R.string.extras_off)
        val labels = TIME_LAPSE_INTERVALS_MS.associateWith { ms ->
            when {
                ms == 0 -> off
                ms < 1000 -> stringResource(R.string.extras_time_lapse_fraction, ms / 1000f)
                else -> stringResource(R.string.extras_time_lapse_every, formatSeconds(ms / 1000))
            }
        }
        val current = TIME_LAPSE_INTERVALS_MS.minBy { kotlin.math.abs(it - timeLapse) }
        DropdownSettingItem(
            title = stringResource(R.string.extras_time_lapse),
            description = stringResource(R.string.extras_time_lapse_description),
            value = labels.getValue(current),
            options = labels.values.toList(),
            isLoading = false,
            onExpanded = {},
            onOptionSelected = { label -> settings.timeLapseIntervalMs.value = labels.entries.first { it.value == label }.key },
        )

        ExtrasDivider()

        val dynamicRange by settings.videoDynamicRange.flow.collectAsState()
        val rangeLabels = VideoDynamicRange.entries.associateWith { stringResource(it.labelRes) }
        DropdownSettingItem(
            title = stringResource(R.string.extras_video_dynamic_range),
            description = stringResource(R.string.extras_video_dynamic_range_description),
            value = rangeLabels.getValue(dynamicRange),
            options = rangeLabels.values.toList(),
            isLoading = false,
            onExpanded = {},
            onOptionSelected = { label -> settings.videoDynamicRange.value = rangeLabels.entries.first { it.value == label }.key },
        )

        ExtrasDivider()

        val lowLight by settings.lowLightFrameRate.flow.collectAsState()
        SwitchSettingItem(
            title = stringResource(R.string.extras_low_light_frame_rate),
            description = stringResource(R.string.extras_low_light_frame_rate_description),
            checked = lowLight,
            onCheckedChange = { settings.lowLightFrameRate.value = it },
        )

        ExtrasDivider()

        val shutterAngle by settings.shutterAngle.flow.collectAsState()
        SwitchSettingItem(
            title = stringResource(R.string.extras_shutter_angle),
            description = stringResource(R.string.extras_shutter_angle_description),
            checked = shutterAngle,
            onCheckedChange = { settings.shutterAngle.value = it },
        )

        ExtrasDivider()

        val slowMotion by settings.slowMotionFps.flow.collectAsState()
        val slowLabels = SLOW_MOTION_FPS.associateWith { fps ->
            if (fps == 0) off else stringResource(R.string.extras_slow_motion_option, fps, fps / SlowMotion.PLAYBACK_FPS)
        }
        val currentSlow = SLOW_MOTION_FPS.minBy { kotlin.math.abs(it - slowMotion) }
        DropdownSettingItem(
            title = stringResource(R.string.extras_slow_motion),
            description = stringResource(R.string.extras_slow_motion_description),
            value = slowLabels.getValue(currentSlow),
            options = slowLabels.values.toList(),
            isLoading = false,
            onExpanded = {},
            onOptionSelected = { label -> settings.slowMotionFps.value = slowLabels.entries.first { it.value == label }.key },
        )
    }
}

private val SLOW_MOTION_FPS = listOf(0, 60, 120, 240)
