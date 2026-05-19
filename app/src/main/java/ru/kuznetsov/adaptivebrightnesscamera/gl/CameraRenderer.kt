package ru.kuznetsov.adaptivebrightnesscamera.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import ru.kuznetsov.adaptivebrightnesscamera.R
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * OpenGL ES 3.0 renderer for the adaptive-brightness camera preview.
 *
 * Frame pipeline (all GPU, < 1 ms on Snapdragon 8 Gen 3):
 *   Camera → SurfaceTexture (OES) → VAO full-screen quad
 *     → vertex shader  : applies SurfaceTexture transform matrix
 *     → fragment shader: Reinhard tone-map keyed by [brightnessGain]
 *     → display surface
 *
 * Thread-safety contract
 * ──────────────────────
 * [brightnessGain] is written by the ImageAnalysis executor thread and read by
 * the GL thread every frame. @Volatile guarantees visibility without a lock;
 * a torn float read at 60 FPS is harmless (one frame of stale gain).
 *
 * [onSurfaceTextureReady] is called once from the GL thread in [onSurfaceCreated].
 * The activity must not touch the SurfaceTexture from any other thread after
 * handing it to CameraX.
 */
class CameraRenderer(private val context: Context) : GLSurfaceView.Renderer {

    // Written by BrightnessAnalyzer's executor; read every GL frame.
    @Volatile
    var brightnessGain: Float = 1.0f

    // Fired once from the GL thread when the OES SurfaceTexture is ready.
    var onSurfaceTextureReady: ((SurfaceTexture) -> Unit)? = null

    // Fired once per second from the GL thread with the measured FPS.
    var onFpsUpdate: ((fps: Int) -> Unit)? = null

    private var surfaceTexture: SurfaceTexture? = null
    private var oesTextureId = 0
    private var shader: ShaderProgram? = null
    private var vaoId = 0

    // Filled by SurfaceTexture.getTransformMatrix() and uploaded each frame.
    private val oesMatrix = FloatArray(16)

    // ── FPS tracking ──────────────────────────────────────────────────────────
    private var frameCount = 0
    private var fpsWindowStart = System.nanoTime()

    // ── Full-screen NDC quad geometry ─────────────────────────────────────────
    // Layout per vertex: [ x  y  s  t ] — position (NDC) + base tex-coord [0,1]
    private val quadVerts = floatArrayOf(
        -1f, -1f,  0f, 0f,   // bottom-left
         1f, -1f,  1f, 0f,   // bottom-right
         1f,  1f,  1f, 1f,   // top-right
        -1f,  1f,  0f, 1f,   // top-left
    )
    private val quadIdx = shortArrayOf(0, 1, 2, 0, 2, 3)

    // ─── GLSurfaceView.Renderer ───────────────────────────────────────────────

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)

        oesTextureId = createOesTexture()

        // SurfaceTexture must be created on the GL thread so the OES texture
        // ID belongs to this EGL context.
        surfaceTexture = SurfaceTexture(oesTextureId).also { st ->
            onSurfaceTextureReady?.invoke(st)
        }

        shader = ShaderProgram(
            vertexSource = context.resources
                .openRawResource(R.raw.camera_vertex).bufferedReader().readText(),
            fragmentSource = context.resources
                .openRawResource(R.raw.camera_fragment).bufferedReader().readText()
        )

        vaoId = buildVao(requireNotNull(shader))
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        val sh = shader ?: return

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        // Pull the latest camera frame into the OES texture.
        st.updateTexImage()
        st.getTransformMatrix(oesMatrix)

        sh.use()

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        sh.setUniform1i("uTexture", 0)
        sh.setUniform1f("uBrightnessGain", brightnessGain)
        sh.setUniformMatrix4fv("uTransformMatrix", oesMatrix)

        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, 6, GLES30.GL_UNSIGNED_SHORT, 0)
        GLES30.glBindVertexArray(0)

        measureFps()
    }

    // ─── GL resource helpers ──────────────────────────────────────────────────

    private fun createOesTexture(): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES30.glBindTexture(target, ids[0])
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    /**
     * Builds a VAO that permanently binds the VBO, EBO, and vertex attribute
     * pointers. After this, [onDrawFrame] only needs one glBindVertexArray call.
     */
    private fun buildVao(sh: ShaderProgram): Int {
        val vaoIds = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoIds, 0)
        GLES30.glBindVertexArray(vaoIds[0])

        // VBO — vertex data (position + tex-coord)
        val vboIds = IntArray(1)
        GLES30.glGenBuffers(1, vboIds, 0)
        val vboData = ByteBuffer.allocateDirect(quadVerts.size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
            .also { it.put(quadVerts); it.rewind() }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboIds[0])
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            quadVerts.size * Float.SIZE_BYTES,
            vboData,
            GLES30.GL_STATIC_DRAW
        )

        // EBO — triangle index data
        val eboIds = IntArray(1)
        GLES30.glGenBuffers(1, eboIds, 0)
        val eboData = ByteBuffer.allocateDirect(quadIdx.size * Short.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asShortBuffer()
            .also { it.put(quadIdx); it.rewind() }
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, eboIds[0])
        GLES30.glBufferData(
            GLES30.GL_ELEMENT_ARRAY_BUFFER,
            quadIdx.size * Short.SIZE_BYTES,
            eboData,
            GLES30.GL_STATIC_DRAW
        )

        // Vertex attribute layout: stride = 4 floats × 4 bytes = 16 bytes
        val stride = 4 * Float.SIZE_BYTES
        val posLoc = sh.getAttributeLocation("aPosition")
        val texLoc = sh.getAttributeLocation("aTexCoord")

        // aPosition: offset 0, 2 floats
        GLES30.glEnableVertexAttribArray(posLoc)
        GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, stride, 0)

        // aTexCoord: offset 8 bytes (after 2 × float), 2 floats
        GLES30.glEnableVertexAttribArray(texLoc)
        GLES30.glVertexAttribPointer(texLoc, 2, GLES30.GL_FLOAT, false, stride, 2 * Float.SIZE_BYTES)

        GLES30.glBindVertexArray(0)
        return vaoIds[0]
    }

    private fun measureFps() {
        frameCount++
        val now = System.nanoTime()
        val elapsed = now - fpsWindowStart
        if (elapsed >= 1_000_000_000L) {
            val fps = (frameCount * 1_000_000_000L / elapsed).toInt()
            onFpsUpdate?.invoke(fps)
            frameCount = 0
            fpsWindowStart = now
        }
    }

    // Called from GLSurfaceView.onPause() via queueEvent so it runs on the GL thread.
    fun release() {
        shader?.delete()
        shader = null
        surfaceTexture?.release()
        surfaceTexture = null
    }
}
