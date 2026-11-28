package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.tanh

/**
 * The ABCurves Continuous motor: the learned GRU that turns a window of causal aim features into
 * sixteen candidate ProDMP coefficient sets — the "same hand" pool of plausible human continuations
 * the planner then picks one from. This is the neural heart of *how* the aim moves, ported faithfully
 * from ABCurves' `_continuous/neural_native.py` (the `exact_blas` variant), which is the float32
 * production execution of the unchanged learned weights.
 *
 * Provenance and license: derived from [ABCurves](https://github.com/optima-manent/ABCurves) by
 * Optima Manent — code MIT, movement datasets CC BY 4.0 ("Uses ABCurves movement datasets by Optima
 * Manent, licensed under CC BY 4.0"). The weights in `abcurves/motor_weights.bin` are ABCurves'
 * `models/continuous/weights.npz` motor tensors, unchanged, redistributed under that MIT license.
 * Changes from the original: a Kotlin/JVM transliteration of the motor forward only.
 *
 * Computation (one call, batch = 1):
 *  - `tokens   = SiLU(coarse · Winᵀ + bin)`              coarse [70,9] → [70,96]
 *  - GRU over the 70 tokens with PyTorch gate order (reset, update, candidate), hidden [96]
 *  - `encoded  = SiLU([hidden ‖ fine ‖ dynamics] · Wtrᵀ + btr)`   [158] → [96]
 *  - `coeffs   = encoded · Woutᵀ + bout`                 [96] → [672] = 16 heads × 21 weights × 2 dof
 *
 * The 21 values per head are QR-domain coefficients; the planner's decode (a later slice) turns them
 * into ProDMP weights and a trajectory via the float64 geometry buffers. The neural path is float32
 * throughout, exactly as the source insists ("Learned motor weights must remain float32"); the
 * sigmoid is the source's numerically-stable float32 form and SiLU is `x · sigmoid(x)`.
 *
 * Scope, honestly: this is the motor *core* only. It does not compute the input features (the 640 ms
 * causal history kernel), decode coefficients to a trajectory, select a head, or run the planner
 * loop — those are subsequent slices. It is a pure function of `(coarse, fine, dynamics)`, so it is
 * unit-testable against the real model: `ContinuousMotorTest` checks it against reference outputs
 * produced by ABCurves' own ONNX motor (cross-validated to ~2e-6 in float32).
 */
class ContinuousMotor(weights: AbcurvesWeights) {

    // Learned float32 parameters, row-major exactly as NumPy stores them ([out, in]).
    private val win = weights.f32("motor.input.0.weight")        // [96, 9]
    private val bin = weights.f32("motor.input.0.bias")          // [96]
    private val wih = weights.f32("motor.encoder.weight_ih_l0")  // [288, 96]
    private val bih = weights.f32("motor.encoder.bias_ih_l0")    // [288]
    private val whh = weights.f32("motor.encoder.weight_hh_l0")  // [288, 96]
    private val bhh = weights.f32("motor.encoder.bias_hh_l0")    // [288]
    private val wtr = weights.f32("motor.trunk.0.weight")        // [96, 158]
    private val btr = weights.f32("motor.trunk.0.bias")          // [96]
    private val wout = weights.f32("motor.output.weight")        // [672, 96]
    private val bout = weights.f32("motor.output.bias")          // [672]

    init {
        require(win.size == 96 * 9 && bin.size == 96) { "input.0 shape mismatch" }
        require(wih.size == 288 * 96 && bih.size == 288) { "encoder ih shape mismatch" }
        require(whh.size == 288 * 96 && bhh.size == 288) { "encoder hh shape mismatch" }
        require(wtr.size == 96 * 158 && btr.size == 96) { "trunk shape mismatch" }
        require(wout.size == 672 * 96 && bout.size == 672) { "output shape mismatch" }
    }

    /** Result of one motor call: the trunk observation and the 16×21×2 QR coefficients. */
    class Output(val encoded: FloatArray, val coefficients: FloatArray) {
        init {
            require(encoded.size == ENCODED) { "encoded must be $ENCODED" }
            require(coefficients.size == HEADS * WEIGHTS * DOF) { "coefficients must be $HEADS*$WEIGHTS*$DOF" }
        }
        /** Head `h`'s 21×2 coefficient block, flattened row-major. */
        fun head(h: Int): FloatArray = coefficients.copyOfRange(h * WEIGHTS * DOF, (h + 1) * WEIGHTS * DOF)
    }

    /**
     * Run the motor. [coarse] is 70×9 row-major, [fine] is 54, [dynamics] is 8 — the exact fixed
     * float32 inputs the exported ONNX motor accepts.
     */
    fun forward(coarse: FloatArray, fine: FloatArray, dynamics: FloatArray): Output {
        require(coarse.size == TOKENS * COARSE_DIM) { "coarse must be $TOKENS*$COARSE_DIM" }
        require(fine.size == FINE_DIM) { "fine must be $FINE_DIM" }
        require(dynamics.size == DYNAMICS_DIM) { "dynamics must be $DYNAMICS_DIM" }

        // 1. input projection + SiLU -> tokens[70,96]
        val tokens = FloatArray(TOKENS * HIDDEN)
        for (row in 0 until TOKENS) {
            for (c in 0 until HIDDEN) {
                var acc = bin[c]
                val base = row * COARSE_DIM
                val wbase = c * COARSE_DIM
                for (k in 0 until COARSE_DIM) acc += coarse[base + k] * win[wbase + k]
                tokens[row * HIDDEN + c] = silu(acc)
            }
        }

        // 2. input-to-hidden GRU gates -> projected[70,288]
        val projected = FloatArray(TOKENS * GATES)
        for (row in 0 until TOKENS) {
            for (g in 0 until GATES) {
                var acc = bih[g]
                val tbase = row * HIDDEN
                val wbase = g * HIDDEN
                for (k in 0 until HIDDEN) acc += tokens[tbase + k] * wih[wbase + k]
                projected[row * GATES + g] = acc
            }
        }

        // 3. GRU recurrence over the 70 tokens
        val hidden = FloatArray(HIDDEN)
        val rec = FloatArray(GATES)
        for (row in 0 until TOKENS) {
            for (g in 0 until GATES) {
                var acc = bhh[g]
                val wbase = g * HIDDEN
                for (k in 0 until HIDDEN) acc += whh[wbase + k] * hidden[k]
                rec[g] = acc
            }
            val pbase = row * GATES
            for (c in 0 until HIDDEN) {
                val r = sigmoid(projected[pbase + c] + rec[c])
                val u = sigmoid(projected[pbase + HIDDEN + c] + rec[HIDDEN + c])
                val n = tanh(projected[pbase + 2 * HIDDEN + c] + r * rec[2 * HIDDEN + c])
                hidden[c] = n + (hidden[c] - n) * u
            }
        }

        // 4. trunk: combined = [hidden(96) ‖ fine(54) ‖ dynamics(8)] -> encoded[96]
        val combined = FloatArray(TRUNK_IN)
        hidden.copyInto(combined, 0)
        fine.copyInto(combined, HIDDEN)
        dynamics.copyInto(combined, HIDDEN + FINE_DIM)
        val encoded = FloatArray(HIDDEN)
        for (c in 0 until HIDDEN) {
            var acc = btr[c]
            val wbase = c * TRUNK_IN
            for (j in 0 until TRUNK_IN) acc += combined[j] * wtr[wbase + j]
            encoded[c] = silu(acc)
        }

        // 5. output -> coefficients[672] = 16×21×2
        val coefficients = FloatArray(HEADS * WEIGHTS * DOF)
        for (o in 0 until coefficients.size) {
            var acc = bout[o]
            val wbase = o * HIDDEN
            for (c in 0 until HIDDEN) acc += encoded[c] * wout[wbase + c]
            coefficients[o] = acc
        }
        return Output(encoded, coefficients)
    }

    /** The source's numerically-stable float32 sigmoid (neural_native activation = 0). */
    private fun sigmoid(x: Float): Float {
        val z = exp(-abs(x))
        val d = 1.0f + z
        return if (x >= 0.0f) 1.0f / d else z / d
    }

    private fun silu(x: Float): Float = x * sigmoid(x)

    companion object {
        const val TOKENS = 70
        const val COARSE_DIM = 9
        const val FINE_DIM = 54
        const val DYNAMICS_DIM = 8
        const val HIDDEN = 96
        const val GATES = 3 * HIDDEN // 288
        const val TRUNK_IN = HIDDEN + FINE_DIM + DYNAMICS_DIM // 158
        const val HEADS = 16
        const val WEIGHTS = 21
        const val DOF = 2
        const val ENCODED = HIDDEN
    }
}
