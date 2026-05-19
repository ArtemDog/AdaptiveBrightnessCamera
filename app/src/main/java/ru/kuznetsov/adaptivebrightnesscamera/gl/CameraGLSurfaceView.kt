package ru.kuznetsov.adaptivebrightnesscamera.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.util.AttributeSet

/**
 * A [GLSurfaceView] configured for OpenGL ES 3.0 that hosts [CameraRenderer].
 *
 * Delegates surface-texture / FPS callbacks and the [brightnessGain] setter
 * directly to the renderer so callers never need to reach through two layers.
 *
 * Lifecycle notes:
 *  - [onResume] / [onPause] must be called from the Activity to keep the EGL
 *    context and render thread aligned with the activity's visibility.
 *  - [onPause] queues a [CameraRenderer.release] call on the GL thread before
 *    the EGL surface is torn down, ensuring textures are deleted in the correct
 *    GL context.
 */
class CameraGLSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : GLSurfaceView(context, attrs) {

    val renderer = CameraRenderer(context)

    // ── Passthrough properties ────────────────────────────────────────────────

    /** Called once from the GL thread when the OES SurfaceTexture is ready. */
    var onSurfaceTextureReady: ((SurfaceTexture) -> Unit)?
        get() = renderer.onSurfaceTextureReady
        set(value) { renderer.onSurfaceTextureReady = value }

    /** Called from the GL thread once per second with the current FPS. */
    var onFpsUpdate: ((Int) -> Unit)?
        get() = renderer.onFpsUpdate
        set(value) { renderer.onFpsUpdate = value }

    /** Safe to set from any thread — backed by @Volatile in the renderer. */
    var brightnessGain: Float
        get() = renderer.brightnessGain
        set(value) { renderer.brightnessGain = value }

    init {
        setEGLContextClientVersion(3)       // Request an OpenGL ES 3.0 context
        setRenderer(renderer)
        // RENDERMODE_CONTINUOUSLY: GL thread renders as fast as vsync permits
        // (~60 FPS); updateTexImage() in onDrawFrame always picks the latest frame.
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    override fun onPause() {
        // Release GL resources on the GL thread before the EGL surface dies.
        queueEvent { renderer.release() }
        super.onPause()
    }
}
