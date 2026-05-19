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
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import ru.kuznetsov.adaptivebrightnesscamera.processing.AdaptiveBrightnessController
import ru.kuznetsov.adaptivebrightnesscamera.processing.BrightnessAnalyzer
import java.util.concurrent.Executors

/**
 * Owns all CameraX lifecycle management for the adaptive-brightness pipeline.
 *
 * Two use cases run simultaneously:
 *
 *   1. [Preview]       — 1080p stream → GL OES SurfaceTexture → brightness shader.
 *   2. [ImageAnalysis] — 640×480 YUV → [BrightnessAnalyzer] → EMA gain → GL renderer.
 *
 * Camera2 interop targets 60 FPS; the HAL falls back gracefully in low-light.
 *
 * @param onStats  Fired from the analysis executor — switch to main for UI updates.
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
     * Binds the camera to the GL SurfaceTexture.
     *
     * @param surfaceTexture  OES SurfaceTexture created by [CameraRenderer].
     * @param onGainReady     Invoked from the analysis executor with the EMA gain;
     *                        write it straight to [CameraRenderer.brightnessGain].
     * @param onCameraReady   Invoked from the camera thread once the preview surface
     *                        is wired up; receives buffer dimensions and sensor rotation
     *                        so [CameraRenderer] can compute the center-crop scale.
     */
    fun bindToSurface(
        surfaceTexture: SurfaceTexture,
        onGainReady: (Float) -> Unit,
        onCameraReady: (bufferWidth: Int, bufferHeight: Int, sensorRotationDegrees: Int) -> Unit = { _, _, _ -> },
    ) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            { bind(future.get(), surfaceTexture, onGainReady, onCameraReady) },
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
        onCameraReady: (Int, Int, Int) -> Unit,
    ) {
        val preview = buildPreview()
        wirePreviewSurface(preview, surfaceTexture, onCameraReady)

        val analysis = buildAnalysis(onGainReady)

        provider.unbindAll()
        // bindToLifecycle returns synchronously; the surface provider fires later
        // on a camera thread, by which time `camera` is already set.
        camera = provider.bindToLifecycle(
            lifecycleOwner,
            // DEFAULT_BACK_CAMERA selects the highest-quality rear sensor.
            // On the S24+ that is the 50 MP primary camera (not ultrawide / tele).
            CameraSelector.DEFAULT_BACK_CAMERA,
            preview,
            analysis,
        )
    }

    /**
     * Builds the 1080p, 16:9 Preview use case.
     * [Camera2Interop] is stable in CameraX 1.3+ — no opt-in annotation needed.
     */
    private fun buildPreview(): Preview {
        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(1920, 1080),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                )
            )
            .build()

        val builder = Preview.Builder()
            .setResolutionSelector(resolutionSelector)

        // Hint the HAL to keep the frame duration at 1/60 s.
        // Ignored silently in low-light where a longer exposure is needed.
        Camera2Interop.Extender(builder)
            .setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(60, 60)
            )

        return builder.build()
    }

    /**
     * Wires the GL [SurfaceTexture] as the Preview output surface and fires
     * [onCameraReady] once the actual negotiated buffer size is known.
     *
     * Timing: [bindToLifecycle] sets [camera] synchronously on the main thread.
     * CameraX calls this SurfaceProvider asynchronously on a camera thread, so
     * [camera] is guaranteed non-null when the lambda body executes.
     */
    private fun wirePreviewSurface(
        preview: Preview,
        surfaceTexture: SurfaceTexture,
        onCameraReady: (Int, Int, Int) -> Unit,
    ) {
        preview.setSurfaceProvider { request ->
            val w = request.resolution.width
            val h = request.resolution.height
            surfaceTexture.setDefaultBufferSize(w, h)

            val surface = Surface(surfaceTexture)
            request.provideSurface(surface, ContextCompat.getMainExecutor(context)) {
                surface.release()
            }

            // Pass the real buffer dimensions + sensor rotation so the GL
            // renderer can compute the center-crop scale for this device.
            camera?.let { cam ->
                onCameraReady(w, h, cam.cameraInfo.sensorRotationDegrees)
            }
        }
    }

    /** Builds the low-resolution analysis use case. */
    private fun buildAnalysis(onGainReady: (Float) -> Unit): ImageAnalysis {
        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(640, 480),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                )
            )
            .build()

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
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
