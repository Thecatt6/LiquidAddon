package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Validates the Kotlin [ContinuousMotor] against reference outputs taken from ABCurves' real motor.
 *
 * The reference (`abcurves/motor_reference.bin`) holds three fixed `(coarse, fine, dynamics)` inputs
 * with the `encoded` and `coefficients` produced by the actual model — generated with a NumPy forward
 * that was itself cross-checked against `motor.onnx` under ONNX Runtime to ~2e-6 (float32). So this
 * test pins the Kotlin transliteration to the genuine learned motor, not to a re-derivation.
 *
 * The tolerance is float32-appropriate: the source computes the neural path in float32 with BLAS dot
 * products, while this port uses plain sequential float32 accumulation, so the GRU's 70 recurrence
 * steps admit small rounding divergence. The asserted bounds are set just above the measured worst
 * case and are far tighter than the scale of the coefficients (which reach ~11), so a real regression
 * — a transposed weight, a swapped gate, a wrong activation — fails loudly.
 */
class ContinuousMotorTest {

    private fun load(path: String): AbcurvesWeights {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing test resource: $path")
        return stream.use { AbcurvesWeights.read(it) }
    }

    private val weights = load("abcurves/motor_weights.bin")
    private val reference = load("abcurves/motor_reference.bin")
    private val motor = ContinuousMotor(weights)

    private fun maxDiff(a: FloatArray, b: FloatArray): Float {
        var m = 0f
        for (i in a.indices) m = maxOf(m, abs(a[i] - b[i]))
        return m
    }

    @Test
    fun `the weight container loads the ten motor tensors with the expected shapes`() {
        assertTrue(weights.names().size >= 10, "expected the motor tensors")
        assertTrue(weights.dims("motor.input.0.weight").contentEquals(intArrayOf(96, 9)))
        assertTrue(weights.dims("motor.encoder.weight_ih_l0").contentEquals(intArrayOf(288, 96)))
        assertTrue(weights.dims("motor.trunk.0.weight").contentEquals(intArrayOf(96, 158)))
        assertTrue(weights.dims("motor.output.weight").contentEquals(intArrayOf(672, 96)))
        assertTrue(weights.valueCount() > 130_000, "motor should carry ~137k learned values")
    }

    @Test
    fun `the motor reproduces the real model encoded and coefficients within float32 tolerance`() {
        var worstEncoded = 0f
        var worstCoeff = 0f
        for (s in 0 until SAMPLES) {
            val out = motor.forward(
                reference.f32("s$s.coarse"),
                reference.f32("s$s.fine"),
                reference.f32("s$s.dynamics"),
            )
            worstEncoded = maxOf(worstEncoded, maxDiff(out.encoded, reference.f32("s$s.encoded")))
            worstCoeff = maxOf(worstCoeff, maxDiff(out.coefficients, reference.f32("s$s.coefficients")))
        }
        assertTrue(worstEncoded < ENCODED_TOL,
            "encoded diverged: worst $worstEncoded exceeds $ENCODED_TOL")
        assertTrue(worstCoeff < COEFF_TOL,
            "coefficients diverged: worst $worstCoeff exceeds $COEFF_TOL")
    }

    @Test
    fun `the sixteen heads are distinct so the planner has a real choice to make`() {
        val out = motor.forward(
            reference.f32("s0.coarse"), reference.f32("s0.fine"), reference.f32("s0.dynamics"))
        val h0 = out.head(0)
        var distinct = 0
        for (h in 1 until ContinuousMotor.HEADS) {
            if (maxDiff(h0, out.head(h)) > 1e-3f) distinct++
        }
        assertTrue(distinct >= ContinuousMotor.HEADS - 1,
            "heads collapsed: only $distinct differ from head 0")
    }

    companion object {
        private const val SAMPLES = 3
        // Measured worst case against the ONNX-validated reference was 2.4e-6 (encoded) and
        // 4.8e-6 (coefficients); these bounds sit ~10x above that, still ~1e-5 of the coefficient
        // scale (~11), so any real regression fails loudly.
        private const val ENCODED_TOL = 1e-5f
        private const val COEFF_TOL = 5e-5f
    }
}
