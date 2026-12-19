package com.hinnka.mycamera.gallery

import com.geostamp.camera.photon.GeoStamp
import com.hinnka.mycamera.hdr.HdrGainmapStrength

object EmbeddedGainmapReusePolicy {
    fun canReuse(metadata: MediaMetadata): Boolean {
        return metadata.manualHdrEffectEnabled &&
                !metadata.hasAiDenoisedBase &&
                metadata.hasEmbeddedGainmap &&
                HdrGainmapStrength.coerce(metadata.hdrEffectStrength) == HdrGainmapStrength.DEFAULT &&
                metadata.lutId == null &&
                metadata.colorRecipeParams == null &&
                metadata.sharpening == null &&
                metadata.noiseReduction == null &&
                metadata.chromaNoiseReduction == null &&
                metadata.frameId == null &&
                !GeoStamp.altersPixels(metadata.customProperties) &&
                metadata.cropRegion == null &&
                metadata.postCropRegion == null &&
                PostEditGeometry.normalizeRotation(metadata.postRotationDegrees) == 0 &&
                kotlin.math.abs(metadata.postStraightenDegrees) < 0.001f &&
                !metadata.postMirrorHorizontal &&
                metadata.computationalAperture == null
    }
}
