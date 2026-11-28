package com.liquidaddon.aiming.abcurves

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Pins [ContinuousFeatures] to ABCurves' own physical kernel. The reference
 * (`abcurves/feature_reference.bin`) holds three causal states — a prewarm-like all-known state, a
 * warm tracking state with motion only in the last 160 ms and a target received mid-window, and a
 * random state with partial validity/motion masks — each with the `coarse[70,9]`, `fine[54]` and
 * `dynamics[8]` produced by `kernels.motor_features(..., backend='numpy')`.
 *
 * The tolerance is float32-appropriate: the kernel accumulates observations in float64 and casts the
 * motor-facing arrays to float32, exactly as the source does, so the only divergence from the NumPy
 * reference is float32 rounding (and the summation order of small block means). These features feed
 * [ContinuousMotor], which is itself pinned to the real ONNX motor, so an error here would silently
 * corrupt the whole learned path — hence the tight, reference-pinned check.
 */
class ContinuousFeaturesTest {

    private fun load(path: String): AbcurvesWeights {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing test resource: $path")
        return stream.use { AbcurvesWeights.read(it) }
    }

    private val ref = load("abcurves/feature_reference.bin")
    private val features = ContinuousFeatures()

    private fun maxDiff(a: FloatArray, b: FloatArray): Float {
        var m = 0f
        for (i in a.indices) {
            val d = if (a[i] > b[i]) a[i] - b[i] else b[i] - a[i]
            if (d > m) m = d
        }
        return m
    }

    private fun featuresFor(s: Int) = features.motorFeatures(
        ref.f64("s$s.history"),
        ref.f64("s$s.position"),
        ref.f64("s$s.target"),
        ref.i64("s$s.available"),
        ref.bool("s$s.valid"),
        ref.bool("s$s.motionKnown"),
        ref.i64("s$s.cutUs")[0],
    )

    @Test
    fun `coarse fine and dynamics reproduce kernels_motor_features on every causal state`() {
        var worstCoarse = 0f
        var worstFine = 0f
        var worstDyn = 0f
        for (s in 0 until SAMPLES) {
            val f = featuresFor(s)
            worstCoarse = maxOf(worstCoarse, maxDiff(f.coarse, ref.f32("s$s.coarse")))
            worstFine = maxOf(worstFine, maxDiff(f.fine, ref.f32("s$s.fine")))
            worstDyn = maxOf(worstDyn, maxDiff(f.dynamics, ref.f32("s$s.dynamics")))
        }
        assertTrue(worstCoarse < TOL, "coarse diverged: $worstCoarse")
        assertTrue(worstFine < TOL, "fine diverged: $worstFine")
        assertTrue(worstDyn < TOL, "dynamics diverged: $worstDyn")
    }

    @Test
    fun `motorDynamics on the reference fine reproduces the reference dynamics`() {
        // isolates the dynamics function from any coarse/fine divergence
        for (s in 0 until SAMPLES) {
            val dyn = features.motorDynamics(ref.f32("s$s.fine"))
            val d = maxDiff(dyn, ref.f32("s$s.dynamics"))
            assertTrue(d < TOL, "dynamics(from reference fine) diverged: $d")
        }
    }

    companion object {
        private const val SAMPLES = 3
        // Measured worst case was 0.0 (bit-for-bit) on all three reference states; the bound is left
        // at float32-epsilon scale so a future sample with a 1-ulp rounding difference still passes
        // while any real error (wrong gather index, scale, mask or boundary) fails loudly.
        private const val TOL = 1e-6f
    }
}
