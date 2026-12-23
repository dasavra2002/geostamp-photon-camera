package com.geostamp.camera.extras

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.hinnka.mycamera.lut.Shaders
import com.hinnka.mycamera.utils.PLog
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * Copies a 10-bit HLG/PQ camera frame to the encoder surface for HDR video, with the same
 * crop, orientation and texture transform as Photon's colour pass but no SDR colour processing.
 * Must be used on the realtime renderer's GL thread.
 */
class HdrPassthroughGl {
    private var externalProgram = 0
    private var texture2dProgram = 0

    fun draw(
        textureTarget: Int,
        textureId: Int,
        stMatrix: FloatArray,
        cropRect: FloatArray,
        mvpMatrix: FloatArray,
        width: Int,
        height: Int,
        positions: FloatBuffer,
        textureCoordinates: FloatBuffer,
        indices: ShortBuffer,
        indexCount: Int,
    ) {
        val external = textureTarget == GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        val program = if (external) {
            if (externalProgram == 0) externalProgram = build(EXTERNAL_FRAGMENT)
            externalProgram
        } else {
            if (texture2dProgram == 0) texture2dProgram = build(TEXTURE_2D_FRAGMENT)
            texture2dProgram
        }
        if (program == 0) return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(textureTarget, textureId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCameraTexture"), 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uMVPMatrix"), 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uSTMatrix"), 1, false, stMatrix, 0)
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(program, "uCropRect"),
            cropRect[0], cropRect[1], cropRect[2], cropRect[3],
        )
        val aPosition = GLES30.glGetAttribLocation(program, "aPosition")
        val aTexCoord = GLES30.glGetAttribLocation(program, "aTexCoord")
        positions.position(0)
        textureCoordinates.position(0)
        indices.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES30.glEnableVertexAttribArray(aPosition)
        GLES30.glVertexAttribPointer(aPosition, 2, GLES30.GL_FLOAT, false, 0, positions)
        GLES30.glEnableVertexAttribArray(aTexCoord)
        GLES30.glVertexAttribPointer(aTexCoord, 2, GLES30.GL_FLOAT, false, 0, textureCoordinates)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_SHORT, indices)
        GLES30.glDisableVertexAttribArray(aPosition)
        GLES30.glDisableVertexAttribArray(aTexCoord)
        GLES30.glBindTexture(textureTarget, 0)
    }

    fun release() {
        if (externalProgram != 0) GLES30.glDeleteProgram(externalProgram)
        if (texture2dProgram != 0) GLES30.glDeleteProgram(texture2dProgram)
        externalProgram = 0
        texture2dProgram = 0
    }

    private fun build(fragmentSource: String): Int {
        val vs = compile(GLES30.GL_VERTEX_SHADER, Shaders.VERTEX_SHADER)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        if (vs == 0 || fs == 0) {
            if (vs != 0) GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
            return 0
        }
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            PLog.e(TAG, "HDR passthrough link failed: ${GLES30.glGetProgramInfoLog(program)}")
            GLES30.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            PLog.e(TAG, "HDR passthrough shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private companion object {
        const val TAG = "HdrPassthroughGl"

        // highp keeps all 10 bits of the HLG/PQ signal.
        val EXTERNAL_FRAGMENT = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            in vec2 vTexCoord;
            out vec4 fragColor;
            uniform samplerExternalOES uCameraTexture;
            void main() {
                fragColor = vec4(texture(uCameraTexture, vTexCoord).rgb, 1.0);
            }
        """.trimIndent()

        val TEXTURE_2D_FRAGMENT = """
            #version 300 es
            precision highp float;
            in vec2 vTexCoord;
            out vec4 fragColor;
            uniform highp sampler2D uCameraTexture;
            void main() {
                fragColor = vec4(texture(uCameraTexture, vTexCoord).rgb, 1.0);
            }
        """.trimIndent()
    }
}
