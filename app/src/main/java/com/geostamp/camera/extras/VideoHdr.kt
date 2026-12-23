package com.geostamp.camera.extras

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import androidx.annotation.StringRes
import com.hinnka.mycamera.R
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.video.VideoEncodedColorPipeline
import com.hinnka.mycamera.video.VideoEncoderColorConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Video dynamic range. HDR modes record 10-bit HEVC straight from the camera's own HDR output. */
enum class VideoDynamicRange(@StringRes val labelRes: Int) {
    SDR(R.string.extras_video_dynamic_range_sdr),
    HLG(R.string.extras_video_dynamic_range_hlg),
    HDR10(R.string.extras_video_dynamic_range_hdr10),
    /** HDR10 with per-scene ST 2094-40 metadata that this app measures from the frames. */
    HDR10_PLUS(R.string.extras_video_dynamic_range_hdr10_plus),
    /** Dolby Vision profile 8.4 (HLG base layer); needs the phone maker's Dolby Vision encoder. */
    DOLBY_VISION(R.string.extras_video_dynamic_range_dolby_vision);

    /** PQ-coded ranges; the others are HLG-coded. */
    val isPq: Boolean get() = this == HDR10 || this == HDR10_PLUS
}

/**
 * HDR video. The camera delivers 10-bit HLG or HDR10 (PQ) frames on the recording output, the
 * realtime renderer copies them to a 10-bit encoder surface without SDR colour processing, and
 * the encoder writes HEVC Main10 tagged BT.2020 with the HLG or PQ transfer (plus static
 * brightness metadata for HDR10).
 *
 * Looks, LUTs, Log profiles and Photon's film effects are made for SDR, so they are not applied
 * to HDR recordings. HDR needs Android 13+, a camera that lists the profile, the OES video input
 * (not enhanced stabilization or slow motion) and an HEVC encoder with the matching profile.
 */
object VideoHdr {
    private const val TAG = "GeoStampVideoHdr"

    private val active = MutableStateFlow(VideoDynamicRange.SDR)
    /** Dynamic range of the current video session, for the viewfinder badge. */
    val activeRange: StateFlow<VideoDynamicRange> = active.asStateFlow()

    fun setActive(range: VideoDynamicRange) {
        active.value = range
    }

    /** The camera's 10-bit profile for [range], or null for SDR. */
    fun cameraProfile(range: VideoDynamicRange): Long? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        return when (range) {
            VideoDynamicRange.SDR -> null
            VideoDynamicRange.HLG, VideoDynamicRange.DOLBY_VISION -> DynamicRangeProfiles.HLG10
            // HDR10+ metadata is measured by the app, so a plain HDR10 (PQ) stream is enough.
            VideoDynamicRange.HDR10, VideoDynamicRange.HDR10_PLUS -> DynamicRangeProfiles.HDR10
        }
    }

    fun cameraSupports(characteristics: CameraCharacteristics, range: VideoDynamicRange): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val profile = cameraProfile(range) ?: return true
        val profiles = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            ?: return false
        return profiles.supportedProfiles.contains(profile)
    }

    /**
     * Profile for the viewfinder output next to an HDR recording output. Standard (SDR) when the
     * camera allows mixing it with [range] in one request, so the viewfinder keeps its normal
     * look; otherwise the HDR profile itself.
     */
    fun previewProfile(characteristics: CameraCharacteristics, range: VideoDynamicRange): Long? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val profile = cameraProfile(range) ?: return null
        val profiles = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            ?: return profile
        val compatible = runCatching { profiles.getProfileCaptureRequestConstraints(profile) }.getOrNull()
        return if (compatible != null && compatible.contains(DynamicRangeProfiles.STANDARD)) {
            DynamicRangeProfiles.STANDARD
        } else {
            profile
        }
    }

    private fun codecProfileFor(range: VideoDynamicRange): Int? = when (range) {
        VideoDynamicRange.SDR -> null
        VideoDynamicRange.HLG -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
        VideoDynamicRange.HDR10 -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
        VideoDynamicRange.HDR10_PLUS -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        VideoDynamicRange.DOLBY_VISION -> MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt
    }

    /** Encoder MIME type for [range]: Dolby Vision has its own; every other HDR mode is HEVC. */
    fun codecMime(range: VideoDynamicRange): String =
        if (range == VideoDynamicRange.DOLBY_VISION) MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION else MediaFormat.MIMETYPE_VIDEO_HEVC

    /** True when an encoder on this phone has the profile [range] needs. */
    fun encoderSupports(range: VideoDynamicRange): Boolean {
        val wanted = codecProfileFor(range) ?: return true
        val mime = codecMime(range)
        return runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    info.getCapabilitiesForType(mime).profileLevels.any { it.profile == wanted }
            }
        }.getOrDefault(false)
    }

    /**
     * The dynamic range a video session should use: the setting, when everything it needs is
     * there, otherwise SDR.
     */
    fun resolve(
        wanted: VideoDynamicRange,
        characteristics: CameraCharacteristics,
        oesInput: Boolean,
        enhancedStabilization: Boolean,
        slowMotion: Boolean,
    ): VideoDynamicRange {
        if (wanted == VideoDynamicRange.SDR) return wanted
        val reason = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> "needs Android 13"
            !oesInput -> "needs the OES video input"
            enhancedStabilization -> "not available with enhanced stabilization"
            slowMotion -> "not available in slow motion"
            !cameraSupports(characteristics, wanted) -> "camera does not list the profile"
            !encoderSupports(wanted) -> "no ${codecMime(wanted)} encoder with the profile"
            else -> null
        }
        if (reason != null) {
            PLog.w(TAG, "${wanted.name} video $reason; recording SDR")
            return VideoDynamicRange.SDR
        }
        return wanted
    }

    /** Encoder colour settings for an HDR recording with [codecInfo], or null if it can't. */
    fun encoderConfig(codecInfo: MediaCodecInfo, codecMime: String, range: VideoDynamicRange): VideoEncoderColorConfig? {
        val profile = codecProfileFor(range) ?: return null
        if (!codecMime.equals(codecMime(range), ignoreCase = true)) return null
        val supported = runCatching {
            codecInfo.getCapabilitiesForType(codecMime).profileLevels.any { it.profile == profile }
        }.getOrDefault(false)
        if (!supported) return null
        return VideoEncoderColorConfig(
            pipeline = VideoEncodedColorPipeline.HDR_PASSTHROUGH,
            colorStandard = MediaFormat.COLOR_STANDARD_BT2020,
            colorTransfer = if (range.isPq) MediaFormat.COLOR_TRANSFER_ST2084 else MediaFormat.COLOR_TRANSFER_HLG,
            colorRange = MediaFormat.COLOR_RANGE_LIMITED,
            codecProfile = profile,
            prefer10BitInputSurface = true,
            hdrStaticInfo = if (range.isPq) hdr10StaticInfo() else null,
            hdr10PlusMetadata = range == VideoDynamicRange.HDR10_PLUS,
            debugName = "hdr-${range.name.lowercase()}",
        )
    }

    /** Stamp conversion mode for [VideoStampGl][com.geostamp.camera.photon.VideoStampGl]. */
    fun stampTransfer(config: VideoEncoderColorConfig): Int = when {
        config.pipeline != VideoEncodedColorPipeline.HDR_PASSTHROUGH -> com.geostamp.camera.photon.VideoStampGl.TRANSFER_SDR
        config.colorTransfer == MediaFormat.COLOR_TRANSFER_HLG -> com.geostamp.camera.photon.VideoStampGl.TRANSFER_HLG
        else -> com.geostamp.camera.photon.VideoStampGl.TRANSFER_PQ
    }

    /**
     * CTA-861.3 static metadata for [MediaFormat.KEY_HDR_STATIC_INFO]: BT.2020 primaries, D65
     * white, a 1000-nit mastering display, MaxCLL 1000 and MaxFALL 400 nits (phone cameras
     * don't report real content light levels).
     */
    private fun hdr10StaticInfo(): ByteBuffer = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(0.toByte()) // Static metadata descriptor type 1
        // Primaries and white point in units of 0.00002: R, G, B, W.
        putShort(35400.toShort()); putShort(14600.toShort())
        putShort(8500.toShort()); putShort(39850.toShort())
        putShort(6550.toShort()); putShort(2300.toShort())
        putShort(15635.toShort()); putShort(16450.toShort())
        putShort(1000.toShort()) // max mastering luminance, cd/m2
        putShort(1.toShort()) // min mastering luminance, 0.0001 cd/m2
        putShort(1000.toShort()) // MaxCLL
        putShort(400.toShort()) // MaxFALL
        flip()
    }
}
