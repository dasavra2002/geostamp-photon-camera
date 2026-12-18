package com.geostamp.camera.extras

import android.opengl.GLES30
import com.hinnka.mycamera.lut.GlUtils

/**
 * Zebra stripes for the live preview: diagonal stripes over every pixel whose displayed luma is
 * at or above the threshold, so clipped or nearly clipped areas show before the shot.
 *
 * Preview only. The renderer calls it after the recorder has taken its frame, like focus peaking.
 * The pass draws a full-screen triangle made in the vertex shader, so it needs no vertex buffers.
 * Must be used on the GL thread.
 */
class ZebraGl {
    private var programId = 0
    private var uInputTexLoc = -1
    private var uThresholdLoc = -1
    private var fboId = 0
    private var textureId = 0
    private var fboWidth = 0
    private var fboHeight = 0

    /**
     * Draws [inputTextureId] with zebra stripes into an internal texture and returns that
     * texture, or [inputTextureId] if the pass can't run. [threshold] is luma 0..1.
     */
    fun render(inputTextureId: Int, width: Int, height: Int, threshold: Float): Int {
        if (width <= 0 || height <= 0) return inputTextureId
        if (!ensureProgram()) return inputTextureId
        ensureFramebuffer(width, height)
        if (fboId == 0) return inputTextureId

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(programId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTextureId)
        GLES30.glUniform1i(uInputTexLoc, 0)
        GLES30.glUniform1f(uThresholdLoc, threshold.coerceIn(0f, 1f))
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return textureId
    }

    /** Forgets GL names after the context was lost; the driver already freed them. */
    fun resetAfterContextLoss() {
        programId = 0
        fboId = 0
        textureId = 0
        fboWidth = 0
        fboHeight = 0
    }

    /** Frees GL resources. Call on the GL thread while the context is current. */
    fun release() {
        if (programId != 0) GLES30.glDeleteProgram(programId)
        if (fboId != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
        if (textureId != 0) GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
        resetAfterContextLoss()
    }

    private fun ensureProgram(): Boolean {
        if (programId != 0) return true
        val vs = GlUtils.compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = GlUtils.compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vs == 0 || fs == 0) {
            if (vs != 0) GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
            return false
        }
        programId = GlUtils.linkProgram(vs, fs)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (programId != 0) {
            uInputTexLoc = GLES30.glGetUniformLocation(programId, "uInputTexture")
            uThresholdLoc = GLES30.glGetUniformLocation(programId, "uThreshold")
        }
        return programId != 0
    }

    private fun ensureFramebuffer(width: Int, height: Int) {
        if (fboId != 0 && fboWidth == width && fboHeight == height) return
        if (fboId != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
        if (textureId != 0) GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
        fboId = 0
        textureId = 0

        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, width, height,
            0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glGenFramebuffers(1, ids, 0)
        fboId = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, textureId, 0
        )
        val complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        if (!complete) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
            fboId = 0
            textureId = 0
            fboWidth = 0
            fboHeight = 0
            return
        }
        fboWidth = width
        fboHeight = height
    }

    private companion object {
        // #version must start at the first byte (Mali), and both stages use the same version.
        val VERTEX_SHADER = """
            #version 300 es
            out vec2 vTexCoord;
            void main() {
                // Full-screen triangle: (-1,-1), (3,-1), (-1,3).
                vec2 pos = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2)) * 2.0 - 1.0;
                vTexCoord = pos * 0.5 + 0.5;
                gl_Position = vec4(pos, 0.0, 1.0);
            }
        """.trimIndent()

        val FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;
            precision highp int;
            in vec2 vTexCoord;
            out vec4 fragColor;
            uniform highp sampler2D uInputTexture;
            uniform float uThreshold;

            void main() {
                vec4 color = texture(uInputTexture, vTexCoord);
                // Rec. 709 luma of the displayed (gamma-encoded) preview, like a camera's zebra.
                float luma = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
                if (luma < uThreshold) {
                    fragColor = color;
                    return;
                }
                // 45-degree stripes, 6 px dark and 6 px light, fixed to the screen.
                float band = mod(gl_FragCoord.x + gl_FragCoord.y, 12.0);
                vec3 stripe = band < 6.0 ? vec3(0.0) : vec3(1.0);
                fragColor = vec4(mix(color.rgb, stripe, 0.65), color.a);
            }
        """.trimIndent()
    }
}
