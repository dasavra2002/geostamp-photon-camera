package com.geostamp.camera.photon

import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import com.geostamp.camera.data.StampPosition
import com.geostamp.camera.data.StampSize
import com.geostamp.camera.stamp.PhotoComposer
import com.geostamp.camera.stamp.WatermarkRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.time.ZonedDateTime

/**
 * The location stamp for videos: while a recording runs, the stamp (classic badge layout, as in
 * the old app) is redrawn every second with the current time, position and site, and
 * [VideoStampGl] burns it into every encoded frame.
 */
object GeoStampVideo {
    private const val TAG = "GeoStampVideo"

    class Stamp(val bitmap: Bitmap, val version: Int, val position: StampPosition, val size: StampSize)

    /** The stamp to draw now, or null for none. Read from the video encoder's GL thread. */
    @Volatile
    var current: Stamp? = null
        private set

    /**
     * Extra last line for the stamp of the recording that starts next, such as "2× slow motion".
     * Set by the recorder before its first frame; null for none.
     */
    @Volatile
    var extraLine: String? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    /** A recording started; [uprightWidth] x [uprightHeight] is the video as it will be watched. */
    @Synchronized
    fun acquire(uprightWidth: Int, uprightHeight: Int) {
        job?.cancel()
        current = null
        if (!GeoStamp.isReady || uprightWidth <= 0 || uprightHeight <= 0) return
        job = scope.launch {
            var version = 0
            while (isActive) {
                current = if (GeoStamp.stampingOn) {
                    try {
                        val config = GeoStamp.settings.snapshot()
                        val width = PhotoComposer.stampWidthFor(uprightWidth, uprightHeight, config.size)
                        WatermarkRenderer.render(
                            width, config, GeoStamp.data.value, ZonedDateTime.now(), null,
                            preview = false, extraLine = extraLine,
                        )
                            ?.let { Stamp(it, ++version, config.position, config.size) }
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not draw the video stamp", e)
                        null
                    }
                } else {
                    null
                }
                delay(1000)
            }
        }
    }

    @Synchronized
    fun release() {
        job?.cancel()
        job = null
        current = null
    }
}

/**
 * Draws [GeoStampVideo.current] over a video frame on the encoder's GL thread. Frames are in the
 * camera's natural orientation and the file carries [orientationHintDegrees], so the stamp is
 * turned against it to be upright when played. Call [draw] with the encoder surface bound, after
 * the frame is drawn; call [release] with the GL context current.
 */
class VideoStampGl(
    /** How the encoded frames are coded, so the SDR stamp is converted to match (0 SDR, 1 HLG, 2 PQ). */
    private val transferMode: Int = TRANSFER_SDR,
) {
    private var program = 0
    private var texture = 0
    private var uploadedVersion = -1
    private var acquired = false
    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
    private val matrix = Matrix()
    private val points = FloatArray(8)

    fun draw(width: Int, height: Int, orientationHintDegrees: Int) {
        if (width <= 0 || height <= 0) return
        val hint = Math.floorMod(orientationHintDegrees, 360)
        val uprightW = if (hint % 180 == 0) width else height
        val uprightH = if (hint % 180 == 0) height else width
        if (!acquired) {
            acquired = true
            GeoStampVideo.acquire(uprightW, uprightH)
        }
        val stamp = GeoStampVideo.current ?: return
        if (stamp.bitmap.isRecycled) return
        try {
            if (program == 0) program = buildProgram()
            if (program == 0) return
            if (texture == 0) texture = createTexture()
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
            if (stamp.version != uploadedVersion) {
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, stamp.bitmap, 0)
                uploadedVersion = stamp.version
            }

            // Stamp rectangle on the upright video, same proportions as on photos.
            val sw = PhotoComposer.stampWidthFor(uprightW, uprightH, stamp.size).toFloat()
            val sh = stamp.bitmap.height * sw / stamp.bitmap.width
            val margin = PhotoComposer.marginFor(uprightW)
            val x = (uprightW - sw) / 2f
            val y = when (stamp.position) {
                StampPosition.BOTTOM -> uprightH - sh - margin
                StampPosition.TOP -> margin
                StampPosition.CENTER -> (uprightH - sh) / 2f
            }
            // Corners TL, TR, BL, BR, turned into the frame's own orientation.
            points[0] = x; points[1] = y
            points[2] = x + sw; points[3] = y
            points[4] = x; points[5] = y + sh
            points[6] = x + sw; points[7] = y + sh
            matrix.setTranslate(-uprightW / 2f, -uprightH / 2f)
            matrix.postRotate(-hint.toFloat())
            matrix.postTranslate(width / 2f, height / 2f)
            matrix.mapPoints(points)
            vertices.clear()
            val tex = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
            for (i in 0 until 4) {
                vertices.put(points[i * 2] / width * 2f - 1f)
                vertices.put(1f - points[i * 2 + 1] / height * 2f)
                vertices.put(tex[i * 2])
                vertices.put(tex[i * 2 + 1])
            }

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, width, height)
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            GLES30.glEnable(GLES30.GL_BLEND)
            // Android bitmaps are premultiplied.
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glUseProgram(program)
            val posLoc = GLES30.glGetAttribLocation(program, "aPos")
            val texLoc = GLES30.glGetAttribLocation(program, "aTex")
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTex"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTransfer"), transferMode)
            vertices.position(0)
            GLES30.glEnableVertexAttribArray(posLoc)
            GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 16, vertices)
            vertices.position(2)
            GLES30.glEnableVertexAttribArray(texLoc)
            GLES30.glVertexAttribPointer(texLoc, 2, GLES30.GL_FLOAT, false, 16, vertices)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(posLoc)
            GLES30.glDisableVertexAttribArray(texLoc)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Video stamp draw failed", e)
        }
    }

    fun release() {
        if (acquired) {
            GeoStampVideo.release()
            acquired = false
        }
        if (texture != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
            texture = 0
        }
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        uploadedVersion = -1
    }

    private fun createTexture(): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun buildProgram(): Int {
        val vs = compile(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vs == 0 || fs == 0) return 0
        val id = GLES30.glCreateProgram()
        GLES30.glAttachShader(id, vs)
        GLES30.glAttachShader(id, fs)
        GLES30.glLinkProgram(id)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val status = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.w(TAG, "Video stamp program link failed: ${GLES30.glGetProgramInfoLog(id)}")
            GLES30.glDeleteProgram(id)
            return 0
        }
        return id
    }

    private fun compile(type: Int, source: String): Int {
        val id = GLES30.glCreateShader(type)
        GLES30.glShaderSource(id, source)
        GLES30.glCompileShader(id)
        val status = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.w(TAG, "Video stamp shader compile failed: ${GLES30.glGetShaderInfoLog(id)}")
            GLES30.glDeleteShader(id)
            return 0
        }
        return id
    }

    companion object {
        private const val TAG = "VideoStampGl"

        private const val VERTEX_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vTex = aTex;
            }
        """

        private const val FRAGMENT_SHADER = """
            precision highp float;
            varying vec2 vTex;
            uniform sampler2D uTex;
            uniform int uTransfer;

            vec3 srgbToLinear(vec3 c) {
                return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), c));
            }

            // SDR white sits at the BT.2408 HDR reference white (203 nits).
            vec3 toHdr(vec3 srgb) {
                vec3 lin709 = srgbToLinear(clamp(srgb, 0.0, 1.0));
                vec3 lin = mat3(
                    0.6274, 0.0691, 0.0164,
                    0.3293, 0.9195, 0.0880,
                    0.0433, 0.0114, 0.8956
                ) * lin709;
                if (uTransfer == 2) {
                    vec3 y = pow(lin * (203.0 / 10000.0), vec3(0.1593017578125));
                    return pow((0.8359375 + 18.8515625 * y) / (1.0 + 18.6875 * y), vec3(78.84375));
                }
                // HLG: undo the system gamma for a 1000-nit display, then the HLG OETF.
                vec3 e = pow(max(lin * (203.0 / 1000.0), vec3(0.0)), vec3(1.0 / 1.2));
                vec3 lo = sqrt(3.0 * e);
                vec3 hi = 0.17883277 * log(max(12.0 * e - 0.28466892, vec3(1e-6))) + 0.55991073;
                return mix(lo, hi, step(vec3(1.0 / 12.0), e));
            }

            void main() {
                vec4 c = texture2D(uTex, vTex);
                if (uTransfer == 0 || c.a <= 0.0) {
                    gl_FragColor = c;
                    return;
                }
                // Android bitmaps are premultiplied: convert the straight colour, then premultiply again.
                vec3 hdr = toHdr(c.rgb / c.a);
                gl_FragColor = vec4(hdr * c.a, c.a);
            }
        """

        const val TRANSFER_SDR = 0
        const val TRANSFER_HLG = 1
        const val TRANSFER_PQ = 2
    }
}
