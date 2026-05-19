package ru.kuznetsov.adaptivebrightnesscamera.processing

/**
 * Converts a raw scene luminance measurement into a smoothed brightness gain
 * for the GPU fragment shader.
 *
 * Algorithm
 * ─────────
 * 1. Raw gain = TARGET_LUMINANCE / measuredLuminance  (simple exposure formula)
 * 2. Clamp to [MIN_GAIN, MAX_GAIN]
 * 3. Apply Exponential Moving Average:  g_new = α·g_target + (1−α)·g_old
 *
 * The EMA is the critical anti-flicker measure.  With α = 0.08 and a 30 Hz
 * analysis rate the impulse response settles in ≈ 12 analysis frames (~400 ms),
 * which matches what the human eye perceives as a "smooth" auto-exposure ramp.
 *
 * Thread-safety: intended to be called from a single background executor thread
 * (the ImageAnalysis executor).  [currentGain] is @Volatile so the GL thread
 * can read it at any time without a lock.
 */
class AdaptiveBrightnessController {

    companion object {
        // Normalised target brightness (0 = black, 1 = white).
        // 0.42 is a comfortable mid-tone that avoids washing out typical outdoor
        // scenes while still lifting indoor / low-light content noticeably.
        private const val TARGET_LUMINANCE = 0.42f

        // EMA momentum.  Lower = slower / smoother transitions.
        // 0.08 → ~12-frame settling; increase to 0.15 for snappier response.
        private const val EMA_ALPHA = 0.08f

        // Hard bounds on the applied gain to prevent pathological cases
        // (pure black frame / extremely bright frame).
        private const val MIN_GAIN = 0.20f
        private const val MAX_GAIN = 6.00f
    }

    @Volatile
    var currentGain: Float = 1.0f
        private set

    /**
     * Feed a new luminance reading and return the updated (EMA-smoothed) gain.
     * Must only be called from one thread at a time.
     */
    fun update(measuredLuminance: Float): Float {
        val rawGain = when {
            measuredLuminance < 0.004f -> MAX_GAIN   // near-black: jump straight to max
            else -> (TARGET_LUMINANCE / measuredLuminance).coerceIn(MIN_GAIN, MAX_GAIN)
        }
        // EMA: blend current smoothed gain toward the new target
        currentGain = EMA_ALPHA * rawGain + (1f - EMA_ALPHA) * currentGain
        return currentGain
    }
}
