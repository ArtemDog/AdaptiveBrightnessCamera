package ru.kuznetsov.adaptivebrightnesscamera

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CompletableDeferred
import ru.kuznetsov.adaptivebrightnesscamera.camera.CameraManager
import ru.kuznetsov.adaptivebrightnesscamera.databinding.ActivityMainBinding
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Entry point and lifecycle owner.
 *
 * Responsibilities
 * ─────────────────
 *  1. Handle the CAMERA runtime permission.
 *  2. Keep the screen on and enter immersive mode (camera app UX convention).
 *  3. Wait for the GL SurfaceTexture to be ready (async — happens on the GL
 *     thread some frames after setContentView), then hand it to [CameraManager].
 *  4. Relay brightness stats from the analysis executor to the UI thread for
 *     the stats overlay.
 *
 * Data flow
 * ──────────
 *  Camera HAL
 *    └─► CameraX Preview → GL OES texture → [CameraRenderer] shader → screen
 *    └─► CameraX ImageAnalysis → [BrightnessAnalyzer] → [AdaptiveBrightnessController]
 *          └─► onGainReady  → [CameraGLSurfaceView.brightnessGain]  (cross-thread @Volatile)
 *          └─► onStats      → runOnUiThread → stats TextViews
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraManager: CameraManager

    // Bridges the async GL-thread SurfaceTexture creation to the coroutine
    // that binds CameraX.  Completed exactly once.
    private val surfaceTextureReady = CompletableDeferred<android.graphics.SurfaceTexture>()

    private val cameraPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else {
                Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
                finish()
            }
        }

    // ─── Lifecycle ────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configureWindow()

        cameraManager = CameraManager(
            context = this,
            lifecycleOwner = this,
            onStats = { luminance, gain -> updateStatsOverlay(luminance, gain) },
        )

        // Wire GL callbacks before the first frame is rendered.
        binding.glSurfaceView.onSurfaceTextureReady = { st ->
            surfaceTextureReady.complete(st)
        }
        binding.glSurfaceView.onFpsUpdate = { fps ->
            runOnUiThread { binding.tvFps.text = "FPS: $fps" }
        }

        requestCameraPermission()
    }

    override fun onResume() {
        super.onResume()
        binding.glSurfaceView.onResume()
    }

    override fun onPause() {
        // GLSurfaceView.onPause() queues CameraRenderer.release() on the GL thread
        // so all GL objects are deleted in the correct EGL context.
        binding.glSurfaceView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraManager.shutdown()
    }

    // ─── Camera permission ────────────────────────────────────────────────────

    private fun requestCameraPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            cameraPermissionRequest.launch(Manifest.permission.CAMERA)
        }
    }

    // ─── Camera start ─────────────────────────────────────────────────────────

    private fun startCamera() {
        lifecycleScope.launch {
            // Suspend until the GL thread has created the OES SurfaceTexture.
            val surfaceTexture = surfaceTextureReady.await()

            cameraManager.bindToSurface(
                surfaceTexture,
                onGainReady = { gain ->
                    // Runs on the ImageAnalysis executor; @Volatile write is
                    // immediately visible to the GL thread with no lock needed.
                    binding.glSurfaceView.brightnessGain = gain
                },
                onCameraReady = { bufW, bufH, sensorRotation ->
                    // Runs on the camera thread; updateCropParams is thread-safe.
                    binding.glSurfaceView.renderer.updateCropParams(bufW, bufH, sensorRotation)
                },
            )
        }
    }

    // ─── UI helpers ───────────────────────────────────────────────────────────

    private fun updateStatsOverlay(luminance: Float, gain: Float) {
        runOnUiThread {
            binding.tvLuminance.text = "Luminance: %.3f".format(luminance)
            binding.tvGain.text      = "Gain:  ×%.2f".format(gain)
        }
    }

    private fun configureWindow() {
        // Keep the display on while the camera is running.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Edge-to-edge: let the GL surface fill behind system bars.
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // Hide status bar and nav bar; swipe to reveal them transiently.
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
