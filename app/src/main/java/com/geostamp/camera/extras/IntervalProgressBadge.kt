package com.geostamp.camera.extras

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.R

/** "Interval 3 / 10" pill on the viewfinder; tapping it stops the run. */
@Composable
fun IntervalProgressBadge(
    progress: IntervalProgress,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    @StringRes textRes: Int = R.string.extras_interval_progress,
) {
    Surface(
        color = Color.Black.copy(alpha = 0.7f),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onStop),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Stop,
                contentDescription = stringResource(R.string.extras_interval_stop),
                tint = Color(0xFFFF5252),
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(textRes, progress.taken, progress.total),
                color = Color.White,
                fontSize = 13.sp,
            )
        }
    }
}

/** "Time-lapse 2 s" pill shown in video mode while time-lapse is on. */
@Composable
fun TimeLapseBadge(modifier: Modifier = Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val settings = androidx.compose.runtime.remember(context) { ExtrasSettings.get(context) }
    val intervalMs by settings.timeLapseIntervalMs.flow.collectAsState()
    val slowMotionFps by settings.slowMotionFps.flow.collectAsState()
    val loweredFps by LowLightFrameRate.loweredFps.collectAsState()
    val hdrRange by VideoHdr.activeRange.collectAsState()
    val text = when {
        slowMotionFps > 0 -> stringResource(R.string.extras_slow_motion_badge, slowMotionFps)
        intervalMs > 0 -> {
            val seconds = intervalMs / 1000f
            val label = if (seconds % 1f == 0f) "${seconds.toInt()} s" else String.format(java.util.Locale.ROOT, "%.1f s", seconds)
            stringResource(R.string.extras_time_lapse_badge, label)
        }
        hdrRange != VideoDynamicRange.SDR && loweredFps > 0 ->
            stringResource(hdrRange.labelRes) + " · " + stringResource(R.string.extras_low_light_fps_badge, loweredFps)
        hdrRange != VideoDynamicRange.SDR -> stringResource(hdrRange.labelRes)
        loweredFps > 0 -> stringResource(R.string.extras_low_light_fps_badge, loweredFps)
        else -> return
    }
    Surface(
        color = Color.Black.copy(alpha = 0.7f),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier,
    ) {
        Text(
            text = text,
            color = Color(0xFFFFC107),
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}
