package ru.kuznetsov.adaptivebrightnesscamera.gl

import android.opengl.GLES30

/**
 * Compiles, links, and wraps a GLSL vertex + fragment shader pair for GLES 3.0.
 *
 * Attribute and uniform locations are resolved lazily and cached, so the
 * hot path in [CameraRenderer.onDrawFrame] never calls glGet* per frame.
 */
class ShaderProgram(vertexSource: String, fragmentSource: String) {

    val programId: Int

    private val uniformCache = HashMap<String, Int>(8)
    private val attributeCache = HashMap<String, Int>(4)

    init {
        val vertId = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fragId = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        programId = linkProgram(vertId, fragId)
        // Shaders are baked into the program; the individual objects can go.
        GLES30.glDeleteShader(vertId)
        GLES30.glDeleteShader(fragId)
    }

    fun use() = GLES30.glUseProgram(programId)

    fun getAttributeLocation(name: String): Int =
        attributeCache.getOrPut(name) { GLES30.glGetAttribLocation(programId, name) }

    fun setUniform1i(name: String, value: Int) =
        GLES30.glUniform1i(uniformLoc(name), value)

    fun setUniform1f(name: String, value: Float) =
        GLES30.glUniform1f(uniformLoc(name), value)

    fun setUniform2f(name: String, x: Float, y: Float) =
        GLES30.glUniform2f(uniformLoc(name), x, y)

    fun setUniformMatrix4fv(name: String, matrix: FloatArray) =
        GLES30.glUniformMatrix4fv(uniformLoc(name), 1, false, matrix, 0)

    fun delete() = GLES30.glDeleteProgram(programId)

    // ─── Private ─────────────────────────────────────────────────────────────

    private fun uniformLoc(name: String): Int =
        uniformCache.getOrPut(name) { GLES30.glGetUniformLocation(programId, name) }

    private fun compileShader(type: Int, source: String): Int {
        val id = GLES30.glCreateShader(type)
        check(id != 0) { "glCreateShader failed (type=$type)" }
        GLES30.glShaderSource(id, source)
        GLES30.glCompileShader(id)

        val status = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == GLES30.GL_FALSE) {
            val log = GLES30.glGetShaderInfoLog(id)
            GLES30.glDeleteShader(id)
            error("Shader compile error (type=$type):\n$log")
        }
        return id
    }

    private fun linkProgram(vertId: Int, fragId: Int): Int {
        val id = GLES30.glCreateProgram()
        check(id != 0) { "glCreateProgram failed" }
        GLES30.glAttachShader(id, vertId)
        GLES30.glAttachShader(id, fragId)
        GLES30.glLinkProgram(id)

        val status = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == GLES30.GL_FALSE) {
            val log = GLES30.glGetProgramInfoLog(id)
            GLES30.glDeleteProgram(id)
            error("Program link error:\n$log")
        }
        return id
    }
}
