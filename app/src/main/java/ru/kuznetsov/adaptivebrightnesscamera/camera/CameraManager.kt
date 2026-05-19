package ru.kuznetsov.adaptivebrightnesscamera.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CaptureRequest
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import ru.kuznetsov.adaptivebrightnesscamera.processing.AdaptiveBrightnessController
import ru.kuznetsov.adaptivebrightnesscamera.processing.BrightnessAnalyzer
import java.util.concurrent.Executors

/**
 * Owns all CameraX lifecycle management for the adaptive-brightness pipeline.
 *
 * Two use cases are bound simultaneously:
 *
 *   1. [Preview]       — full-resolution (1080p) stream → GL OES SurfaceTexture
 *                        → rendered by [CameraRenderer] with the brightness shader.
 *
 *   2. [ImageAnalysis] — low-resolution (640×480) downscaled copy → [BrightnessAnalyzer]
 *                        → [AdaptiveBrightnessController] → pushes gain back via [onGainReady].
 *
 * Camera2 interop is used to request 60 FPS from the HAL.  If the device or
 * scene (e.g. low-light with long exposure) cannot sustain 60 FPS, the driver
 * falls back gracefully — no crash, just a lower frame rate.
 *
 * @param onStats  Called from the analysis executor when luminance/gain are updated.
 *                 Runs off the main thread — callers must switch to main if needed.
 */
class CameraManager(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onStats: (luminance: Float, gain: Float) -> Unit,
) {
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val controller = AdaptiveBrightnessController()
    private var camera: Camera? = null

    /**
     * Binds the camera to the GL SurfaceTexture.  Safe to call from any thread;
     * the ProcessCameraProvider future listener runs on the main executor.
     *
     * @param surfaceTexture  The OES SurfaceTexture created by [CameraRenderer].
     * @param onGainReady     Invoked from the analysis executor with the latest
     *                        EMA-smoothed gain.  Update [CameraRenderer.brightnessGain]
     *                        here — @Volatile makes it visible to the GL thread instantly.
     */
    fun bindToSurface(
        surfaceTexture: SurfaceTexture,
        onGainReady: (Float) -> Unit,
    ) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            { bind(future.get(), surfaceTexture, onGainReady) },
            ContextCompat.getMainExecutor(context)
        )
    }

    fun shutdown() {
        analysisExecutor.shutdown()
    }

    // ─── Private ──────────────────────────────────────────────────────────────

    private fun bind(
        provider: ProcessCameraProvider,
        surfaceTexture: SurfaceTexture,
        onGainReady: (Float) -> Unit,
    ) {
        val preview = buildPreview()
        wirePreviewSurface(preview, surfaceTexture)

        val analysis = buildAnalysis(onGainReady)

        provider.unbindAll()
        camera = provider.bindToLifecycle(
            lifecycleOwner,
            // DEFAULT_BACK_CAMERA targets the highest-quality rear sensor — on the
            // S24+ that is the primary 50 MP main camera (not ultrawide / tele).
            CameraSelector.DEFAULT_BACK_CAMERA,
            preview,
            analysis,
        )
    }

    /** Builds the 1080p Preview use case with a 60 FPS hint via Camera2 interop. */
    @OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    private fun buildPreview(): Preview {
        val builder = Preview.Builder()
            .setTargetResolution(Size(1920, 1080))

        // CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE instructs the HAL's AE
        // to hold the frame duration at ≤ 1/60 s.  On the S24+ at 1080p this
        // is always achievable; the driver ignores the hint in low-light where
        // it needs longer exposure, so there is no side-effect to requesting it.
        Camera2Interop.Extender(builder)
            .setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(60, 60)
            )

        return builder.build()
    }

    /**
     * Provides the GL [SurfaceTexture] as the Preview output surface.
     *
     * The SurfaceTexture buffer size is set to the resolution CameraX has
     * actually negotiated (surfaceRequest.resolution) so the OES texture
     * backing store matches what the camera will write — no scaling.
     */
    private fun wirePreviewSurface(preview: Preview, surfaceTexture: SurfaceTexture) {
        preview.setSurfaceProvider { request ->
            surfaceTexture.setDefaultBufferSize(
                request.resolution.width,
                request.resolution.height
            )
            val surface = Surface(surfaceTexture)
            request.provideSurface(surface, ContextCompat.getMainExecutor(context)) {
                // Release the Surface wrapper once CameraX is done with it.
                // The underlying SurfaceTexture is owned by the GL renderer.
                surface.release()
            }
        }
    }

    /** Builds the low-resolution analysis use case and wires up the analyzer. */
    private fun buildAnalysis(onGainReady: (Float) -> Unit): ImageAnalysis {
        val analysis = ImageAnalysis.Builder()
            // 640×480 is sufficient for computing per-frame average luminance and
            // keeps the analysis thread well below its 16 ms budget at 60 FPS.
            .setTargetResolution(Size(640, 480))
            // Drop frames the executor cannot keep up with; brightness smoothing
            // means a skipped frame has no visible effect.
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()

        val analyzer = BrightnessAnalyzer(controller) { luminance, gain ->
            onGainReady(gain)
            onStats(luminance, gain)
        }
        analysis.setAnalyzer(analysisExecutor, analyzer)
        return analysis
    }
}
