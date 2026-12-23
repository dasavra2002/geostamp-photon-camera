package com.geostamp.camera.extras

import android.opengl.GLES30
import com.hinnka.mycamera.utils.PLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * HDR10+ dynamic metadata (SMPTE ST 2094-40) for HDR10+ video.
 *
 * Every [INTERVAL_FRAMES] frames, [Hdr10PlusAnalyzer] scales the PQ frame on the encoder
 * surface down to [SAMPLE_W] x [SAMPLE_H], reads it back, and measures the brightest value per
 * channel (maxSCL), the average and percentiles of max(R, G, B) in nits. [Hdr10PlusMetadata]
 * packs them as the ITU-T T.35 payload that `MediaFormat.KEY_HDR10_PLUS_INFO` expects.
 */
class Hdr10PlusAnalyzer {
    private var fbo = 0
    private var texture = 0
    private var frame = 0L
    private val pixels: ByteBuffer = ByteBuffer.allocateDirect(SAMPLE_W * SAMPLE_H * 4).order(ByteOrder.nativeOrder())
    private val maxRgb = FloatArray(SAMPLE_W * SAMPLE_H)

    /**
     * Call with the frame drawn into the default framebuffer of the current context. Returns the
     * metadata to send with this frame, or null when it isn't time for a new measurement.
     */
    fun measure(width: Int, height: Int): ByteArray? {
        if (frame++ % INTERVAL_FRAMES != 0L) return null
        if (width <= 0 || height <= 0) return null
        return try {
            if (fbo == 0) createTarget()
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, fbo)
            GLES30.glBlitFramebuffer(
                0, 0, width, height,
                0, 0, SAMPLE_W, SAMPLE_H,
                GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR,
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            pixels.clear()
            GLES30.glReadPixels(0, 0, SAMPLE_W, SAMPLE_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            analyze()
        } catch (e: Exception) {
            PLog.w(TAG, "HDR10+ measurement failed: ${e.message}")
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            null
        }
    }

    private fun analyze(): ByteArray {
        val maxScl = FloatArray(3)
        var sum = 0.0
        val count = SAMPLE_W * SAMPLE_H
        var bright = 0
        for (i in 0 until count) {
            val r = PQ_NITS[pixels.get(i * 4).toInt() and 0xFF]
            val g = PQ_NITS[pixels.get(i * 4 + 1).toInt() and 0xFF]
            val b = PQ_NITS[pixels.get(i * 4 + 2).toInt() and 0xFF]
            if (r > maxScl[0]) maxScl[0] = r
            if (g > maxScl[1]) maxScl[1] = g
            if (b > maxScl[2]) maxScl[2] = b
            val m = max(r, max(g, b))
            maxRgb[i] = m
            sum += m
            if (m > BRIGHT_NITS) bright++
        }
        val sorted = maxRgb.copyOf().also { it.sort() }
        val percentiles = PERCENTAGES.map { p ->
            p to sorted[((p / 100.0) * (count - 1)).roundToInt().coerceIn(0, count - 1)]
        }
        return Hdr10PlusMetadata.encode(
            maxSclNits = maxScl,
            averageMaxRgbNits = (sum / count).toFloat(),
            percentiles = percentiles,
            fractionBrightPixels = bright.toFloat() / count,
        )
    }

    private fun createTarget() {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        texture = tex[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, SAMPLE_W, SAMPLE_H, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null,
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        val ids = IntArray(1)
        GLES30.glGenFramebuffers(1, ids, 0)
        fbo = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    fun release() {
        if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        if (texture != 0) GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
        fbo = 0
        texture = 0
    }

    companion object {
        private const val TAG = "Hdr10Plus"
        const val INTERVAL_FRAMES = 15L
        private const val SAMPLE_W = 320
        private const val SAMPLE_H = 180
        private const val BRIGHT_NITS = 1000f
        private val PERCENTAGES = listOf(1, 5, 10, 25, 50, 75, 90, 95, 99)

        /** PQ (ST 2084) code value / 255 to nits. */
        private val PQ_NITS = FloatArray(256) { i -> pqToNits(i / 255f) }

        internal fun pqToNits(e: Float): Float {
            val m1 = 2610f / 16384f
            val m2 = 2523f / 4096f * 128f
            val c1 = 3424f / 4096f
            val c2 = 2413f / 4096f * 32f
            val c3 = 2392f / 4096f * 32f
            val p = e.coerceIn(0f, 1f).pow(1f / m2)
            return (max(p - c1, 0f) / (c2 - c3 * p)).pow(1f / m1) * 10000f
        }
    }
}

/** Packs ST 2094-40 application 4 metadata as an ITU-T T.35 payload (one window). */
object Hdr10PlusMetadata {
    /** Target display the metadata describes, in nits. */
    private const val TARGET_DISPLAY_NITS = 1000

    fun encode(
        maxSclNits: FloatArray,
        averageMaxRgbNits: Float,
        percentiles: List<Pair<Int, Float>>,
        fractionBrightPixels: Float,
    ): ByteArray {
        val w = BitWriter()
        w.bits(0xB5, 8) // itu_t_t35_country_code: United States
        w.bits(0x003C, 16) // terminal_provider_code: Samsung
        w.bits(0x0001, 16) // terminal_provider_oriented_code
        w.bits(4, 8) // application_identifier
        w.bits(1, 8) // application_version
        w.bits(1, 2) // num_windows
        w.bits(TARGET_DISPLAY_NITS, 27) // targeted_system_display_maximum_luminance
        w.bits(0, 1) // targeted_system_display_actual_peak_luminance_flag
        for (c in 0 until 3) w.bits(tenths(maxSclNits[c]), 17) // maxscl, 0.1 nit units
        w.bits(tenths(averageMaxRgbNits), 17) // average_maxrgb
        w.bits(percentiles.size, 4) // num_distribution_maxrgb_percentiles
        percentiles.forEach { (percent, nits) ->
            w.bits(percent, 7)
            w.bits(tenths(nits), 17)
        }
        w.bits((fractionBrightPixels * 1000f).roundToInt().coerceIn(0, 1000), 10) // fraction_bright_pixels
        w.bits(0, 1) // mastering_display_actual_peak_luminance_flag
        w.bits(0, 1) // tone_mapping_flag (window 0)
        w.bits(0, 1) // color_saturation_mapping_flag (window 0)
        return w.toByteArray()
    }

    private fun tenths(nits: Float): Int = (nits * 10f).roundToInt().coerceIn(0, 100_000)

    private class BitWriter {
        private val out = java.io.ByteArrayOutputStream()
        private var current = 0
        private var used = 0

        fun bits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                current = (current shl 1) or ((value ushr i) and 1)
                if (++used == 8) {
                    out.write(current)
                    current = 0
                    used = 0
                }
            }
        }

        fun toByteArray(): ByteArray {
            if (used > 0) {
                out.write(current shl (8 - used))
                current = 0
                used = 0
            }
            return out.toByteArray()
        }
    }
}
