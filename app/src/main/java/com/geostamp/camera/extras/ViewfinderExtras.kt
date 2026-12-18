package com.geostamp.camera.extras

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

private const val TAG = "ViewfinderExtras"
private const val GHOST_MAX_EDGE = 1920

/**
 * Viewfinder aids drawn over Photon's preview: the ghost image and the frame guide.
 *
 * [previewAspectRatio] is the preview's width / height on screen, as for Photon's grid.
 * [latestPhotoUri] and [latestPhotoThumbnailUri] are the newest gallery photo, used when the
 * ghost source is the last photo.
 */
@Composable
fun ViewfinderExtrasOverlay(
    previewAspectRatio: Float,
    latestPhotoUri: Uri?,
    latestPhotoThumbnailUri: Uri?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val settings = ExtrasSettings.get(context)
    val ghostEnabled by settings.ghostEnabled.flow.collectAsState()
    val ghostSource by settings.ghostSource.flow.collectAsState()
    val pickedUri by settings.ghostImageUri.flow.collectAsState()
    val ghostOpacity by settings.ghostOpacityPercent.flow.collectAsState()
    val frameGuide by settings.frameGuide.flow.collectAsState()

    val ghostUri: Uri? = when {
        !ghostEnabled -> null
        ghostSource == GhostSource.PICKED_IMAGE -> pickedUri?.let(Uri::parse)
        else -> latestPhotoUri
    }
    val ghostFallbackUri = if (ghostEnabled && ghostSource == GhostSource.LAST_PHOTO) latestPhotoThumbnailUri else null
    val ghost by produceState<ImageBitmap?>(null, ghostUri, ghostFallbackUri) {
        value = withContext(Dispatchers.IO) {
            (ghostUri?.let { decodeGhost(context, it) } ?: ghostFallbackUri?.let { decodeGhost(context, it) })
                ?.asImageBitmap()
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        ghost?.let { image ->
            val density = LocalDensity.current
            val rect = with(density) {
                previewRect(Size(maxWidth.toPx(), maxHeight.toPx()), previewAspectRatio)
            }
            Image(
                bitmap = image,
                contentDescription = null,
                modifier = Modifier
                    .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
                    .size(with(density) { rect.width.toDp() }, with(density) { rect.height.toDp() }),
                alpha = ghostOpacity / 100f,
                contentScale = ContentScale.Crop,
            )
        }
        if (frameGuide != FrameGuide.OFF) {
            FrameGuideOverlay(previewAspectRatio, frameGuide)
        }
    }
}

/** Shades everything outside [guide]'s crop of the preview and outlines the crop. */
@Composable
private fun FrameGuideOverlay(previewAspectRatio: Float, guide: FrameGuide) {
    Box(
        modifier = Modifier.fillMaxSize().drawWithCache {
            val preview = previewRect(size, previewAspectRatio)
            val guideRect = guideRect(preview, guide.ratio)
            val shade = Color.Black.copy(alpha = 0.45f)
            val outline = Color.White.copy(alpha = 0.8f)
            onDrawBehind {
                if (guideRect == null) return@onDrawBehind
                // Top/bottom (or left/right) bars outside the guide, inside the preview.
                drawRect(shade, preview.topLeft, Size(preview.width, guideRect.top - preview.top))
                drawRect(
                    shade,
                    Offset(preview.left, guideRect.bottom),
                    Size(preview.width, preview.bottom - guideRect.bottom)
                )
                drawRect(
                    shade,
                    Offset(preview.left, guideRect.top),
                    Size(guideRect.left - preview.left, guideRect.height)
                )
                drawRect(
                    shade,
                    Offset(guideRect.right, guideRect.top),
                    Size(preview.right - guideRect.right, guideRect.height)
                )
                drawRect(outline, guideRect.topLeft, guideRect.size, style = Stroke(2f * density))
            }
        }
    )
}

/** The preview's rectangle inside [size], fitted like Photon's grid overlay. */
internal fun previewRect(size: Size, aspectRatio: Float): androidx.compose.ui.geometry.Rect {
    if (size.width <= 0f || size.height <= 0f || !aspectRatio.isFinite() || aspectRatio <= 0f) {
        return androidx.compose.ui.geometry.Rect(Offset.Zero, size)
    }
    val width = minOf(size.width, size.height * aspectRatio)
    val height = minOf(size.height, size.width / aspectRatio)
    val left = (size.width - width) / 2f
    val top = (size.height - height) / 2f
    return androidx.compose.ui.geometry.Rect(left, top, left + width, top + height)
}

/**
 * Largest centred rectangle of ratio [guideRatio] in [preview]. The guide ratio is defined for
 * the long side, so a portrait preview gets the portrait version of the guide (a 2.39:1 guide
 * on a tall preview is 1:2.39), except for guides that are already portrait (4:5, 9:16).
 */
internal fun guideRect(preview: androidx.compose.ui.geometry.Rect, guideRatio: Float): androidx.compose.ui.geometry.Rect? {
    if (guideRatio <= 0f || preview.width <= 0f || preview.height <= 0f) return null
    val portraitPreview = preview.height > preview.width
    val ratio = if (portraitPreview && guideRatio > 1f) 1f / guideRatio else guideRatio
    val width = minOf(preview.width, preview.height * ratio)
    val height = minOf(preview.height, preview.width / ratio)
    val left = preview.left + (preview.width - width) / 2f
    val top = preview.top + (preview.height - height) / 2f
    return androidx.compose.ui.geometry.Rect(left, top, left + width, top + height)
}

private fun decodeGhost(context: Context, uri: Uri): Bitmap? = try {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val longEdge = max(info.size.width, info.size.height)
        if (longEdge > GHOST_MAX_EDGE) {
            val scale = GHOST_MAX_EDGE.toFloat() / longEdge
            decoder.setTargetSize(
                (info.size.width * scale).toInt().coerceAtLeast(1),
                (info.size.height * scale).toInt().coerceAtLeast(1)
            )
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
} catch (e: Exception) {
    Log.w(TAG, "Could not load ghost image $uri", e)
    null
} catch (e: OutOfMemoryError) {
    Log.w(TAG, "Not enough memory for ghost image $uri", e)
    null
}
