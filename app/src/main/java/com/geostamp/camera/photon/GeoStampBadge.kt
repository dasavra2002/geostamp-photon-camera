package com.geostamp.camera.photon

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.LocationOn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hinnka.mycamera.R
import kotlin.math.roundToInt

/**
 * Small GPS pill on the viewfinder: shows whether photos get the location stamp and how good the
 * fix is. Tapping it opens GeoStamp's settings and photo reports.
 */
@Composable
fun GeoStampBadge(modifier: Modifier = Modifier) {
    if (!GeoStamp.isReady) return
    val context = LocalContext.current
    val data by GeoStamp.data.collectAsState()
    val stampOn = GeoStamp.settings.stampPhotos
    val hasFix = data.latitude != null && data.longitude != null
    val accuracy = data.accuracyM

    val label = when {
        !stampOn -> stringResource(R.string.geostamp_stamp_off)
        !hasFix -> stringResource(R.string.geostamp_no_fix)
        accuracy != null -> stringResource(R.string.geostamp_gps_accuracy, accuracy.roundToInt())
        else -> stringResource(R.string.geostamp_stamp_on)
    }
    val tint = when {
        !stampOn -> Color.White.copy(alpha = 0.6f)
        !hasFix || data.isMock == true -> Color(0xFFFF8A65)
        accuracy != null && accuracy > 30f -> Color(0xFFFFD54F)
        else -> Color(0xFF81C784)
    }
    val openSettings = stringResource(R.string.geostamp_open)

    Surface(
        color = Color.Black.copy(alpha = 0.55f),
        shape = RoundedCornerShape(50),
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .clickable(onClickLabel = openSettings) {
                context.startActivity(GeoStampActivity.intent(context))
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (stampOn && hasFix) Icons.Filled.LocationOn else Icons.Filled.LocationOff,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(14.dp),
            )
            Text(text = label, color = Color.White, fontSize = 12.sp)
        }
    }
}
