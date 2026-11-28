package com.liquidaddon.aiming.abcurves

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The learned coherence selector of the ABCurves Continuous planner, ported from `_continuous/kernels.py`
 * (`decoder_geometry`, `decode_geometry`, `selector_inputs`) and `_continuous/neural_native.py`
 * (`NativeHeads.choice`). This is the network that picks *which* of the motor's sixteen candidate
 * continuations to commit, biasing the choice toward coherence with the previously committed head so
 * successive 32 ms windows look like the same hand rather than sixteen independent ones.
 *
 * Pipeline (one plan, batch one):
 *  - `heads = decodeGeometry(coefficients, incoming)`: each head's 4 ms-mean position geometry
 *    `[16,16,2]`, decoded with the mean basis `decoder_geometry(velocity_basis, carry_velocity)`.
 *  - `selectorInputs(encoded, heads, previous, actualStep)`: the unary input `[16,112]` (the encoded
 *    latent broadcast plus `asinh` of each head's first 8 sub-steps) and the pair input `[16,20]`
 *    (the previous head's tail versus this head's head, plus endpoint/feedback terms), `asinh`-scaled.
 *  - `choice(encoded, unaryGeometry, pairs, previousValid)`: the selector logits `[16]` — a shared
 *    unary MLP plus, when a previous head exists, a coherent pair/transition term.
 *  - `softmax` then `categorical`: the committed head index.
 *
 * Faithfulness: the neural path is float32 with the source's stable sigmoid/SiLU, exactly as the
 * motor. The categorical draw mirrors ABCurves' exponential-race `argmax(weights / Exp(1))` (the
 * Gumbel-max trick), which is distributionally identical to its reference multinomial; the RNG stream
 * itself is [kotlin.random.Random], not NumPy MT19937, so a given seed does not reproduce ABCurves'
 * exact head sequence — only the same distribution. That is documented, not hidden: bit-exact seed
 * reproduction would require porting NumPy's MT19937 word stream, which the in-game behaviour does not
 * need (all sixteen heads are plausible human continuations).
 *
 * Validation: `ContinuousSelectorTest` pins `heads`, `unary`, `pairs` and `logits` (both the
 * unary-only and the coherent previous-valid cases) against reference values produced by ABCurves'
 * own kernels and cross-checked against `choice.onnx` under ONNX Runtime.
 *
 * Provenance/license: derived from ABCurves by Optima Manent, code MIT, datasets CC BY 4.0.
 */
class ContinuousSelector(weights: AbcurvesWeights) {

    // Selection weights, float32, row-major as NumPy stores them.
    private val unaryWeight = weights.f32("motor.selection.unary.0.weight")   // [64,112]
    private val unaryBias = weights.f32("motor.selection.unary.0.bias")       // [64]
    private val unaryOut = weights.f32("motor.selection.unary.2.weight")      // [1,64]
    private val unaryOutBias = weights.f32("motor.selection.unary.2.bias")    // [1]
    private val contextWeight = weights.f32("motor.selection.context.0.weight") // [16,96]
    private val contextBias = weights.f32("motor.selection.context.0.bias")   // [16]
    private val pairWeight = weights.f32("motor.selection.pair.0.weight")     // [32,36]
    private val pairBias = weights.f32("motor.selection.pair.0.bias")         // [32]
    private val pairOut = weights.f32("motor.selection.pair.2.weight")        // [1,32]
    private val pairOutBias = weights.f32("motor.selection.pair.2.bias")      // [1]

    // Mean decoder geometry: velocity_basis[:64] pooled 16x4 -> [16,21]; carry_velocity[:64] -> [16].
    private val meanBasis: DoubleArray
    private val meanCarry: DoubleArray

    init {
        require(unaryWeight.size == 64 * 112) { "selection.unary.0.weight must be 64x112" }
        require(pairWeight.size == 32 * 36) { "selection.pair.0.weight must be 32x36" }
        val vb = weights.f64("motor.velocity_basis")     // [128,21]
        val cv = weights.f64("motor.carry_velocity")     // [128]
        meanBasis = DoubleArray(MEAN_TIMES * WEIGHTS)
        meanCarry = DoubleArray(MEAN_TIMES)
        for (t in 0 until MEAN_TIMES) {
            for (w in 0 until WEIGHTS) {
                var acc = 0.0
                for (j in 0 until 4) acc += vb[(t * 4 + j) * WEIGHTS + w]
                meanBasis[t * WEIGHTS + w] = acc / 4.0
            }
            var acc = 0.0
            for (j in 0 until 4) acc += cv[t * 4 + j]
            meanCarry[t] = acc / 4.0
        }
    }

    /**
     * Each head's mean-basis geometry `[16,16,2]` (float32): heads[k,t,d] =
     * sum_w meanBasis[t,w]*q[k,w,d] + meanCarry[t]*incoming[d].
     */
    fun decodeGeometry(coefficients: FloatArray, incoming: DoubleArray): FloatArray {
        require(coefficients.size == HEADS * WEIGHTS * DOF) { "coefficients must be $HEADS*$WEIGHTS*$DOF" }
        require(incoming.size == DOF) { "incoming must be $DOF" }
        val out = FloatArray(HEADS * MEAN_TIMES * DOF)
        for (k in 0 until HEADS) {
            for (t in 0 until MEAN_TIMES) {
                for (d in 0 until DOF) {
                    var acc = meanCarry[t] * incoming[d]
                    for (w in 0 until WEIGHTS) {
                        acc += meanBasis[t * WEIGHTS + w] * coefficients[k * WEIGHTS * DOF + w * DOF + d].toDouble()
                    }
                    out[k * MEAN_TIMES * DOF + t * DOF + d] = acc.toFloat()
                }
            }
        }
        return out
    }

    /**
     * The selector inputs: unary `[16,112]` and pairs `[16,20]`, both float32. A null [previous]
     * yields zero pair features (the caller must then use unary-only logits, previousValid = false).
     */
    fun selectorInputs(
        encoded: FloatArray,
        heads: FloatArray,
        previous: FloatArray?,
        actualStep: DoubleArray?,
    ): Pair<FloatArray, FloatArray> {
        require(encoded.size == ENCODED) { "encoded must be $ENCODED" }
        require(heads.size == HEADS * MEAN_TIMES * DOF) { "heads must be $HEADS*$MEAN_TIMES*$DOF" }
        val unary = FloatArray(HEADS * UNARY_DIM)
        for (k in 0 until HEADS) {
            for (c in 0 until ENCODED) unary[k * UNARY_DIM + c] = encoded[c]
            // asinh of the first 8 sub-steps (16 values) of this head
            for (j in 0 until 16) {
                val t = j / 2
                val d = j % 2
                unary[k * UNARY_DIM + ENCODED + j] = asinh(heads[k * MEAN_TIMES * DOF + t * DOF + d].toDouble()).toFloat()
            }
        }
        val pairs = FloatArray(HEADS * PAIR_DIM)
        if (previous != null) {
            require(previous.size == MEAN_TIMES * DOF) { "previous must be $MEAN_TIMES*$DOF" }
            val actual = FloatArray(DOF) { (actualStep?.get(it) ?: 0.0).toFloat() }
            // previous.sum(0) over all 16 rows, and previous[:8].sum(0)
            var prevSumAll0 = 0f; var prevSumAll1 = 0f
            var prevSum8_0 = 0f; var prevSum8_1 = 0f
            for (t in 0 until MEAN_TIMES) {
                prevSumAll0 += previous[t * 2]; prevSumAll1 += previous[t * 2 + 1]
                if (t < 8) { prevSum8_0 += previous[t * 2]; prevSum8_1 += previous[t * 2 + 1] }
            }
            for (k in 0 until HEADS) {
                // cols 0:16 = flatten(previous[8:] - heads[k,:8])
                for (j in 0 until 8) {
                    val d0 = previous[(8 + j) * 2] - heads[k * MEAN_TIMES * DOF + j * DOF]
                    val d1 = previous[(8 + j) * 2 + 1] - heads[k * MEAN_TIMES * DOF + j * DOF + 1]
                    pairs[k * PAIR_DIM + j * 2] = d0
                    pairs[k * PAIR_DIM + j * 2 + 1] = d1
                }
                // heads[k,:8].sum(1)
                var hs0 = 0f; var hs1 = 0f
                for (j in 0 until 8) {
                    hs0 += heads[k * MEAN_TIMES * DOF + j * DOF]
                    hs1 += heads[k * MEAN_TIMES * DOF + j * DOF + 1]
                }
                val e16_0 = ((prevSumAll0 * 4f - actual[0]) - hs0 * 4f) / 32f
                val e16_1 = ((prevSumAll1 * 4f - actual[1]) - hs1 * 4f) / 32f
                val e18_0 = (prevSum8_0 * 4f - actual[0]) / 32f
                val e18_1 = (prevSum8_1 * 4f - actual[1]) / 32f
                pairs[k * PAIR_DIM + 16] = e16_0
                pairs[k * PAIR_DIM + 17] = e16_1
                pairs[k * PAIR_DIM + 18] = e18_0
                pairs[k * PAIR_DIM + 19] = e18_1
            }
            for (i in pairs.indices) pairs[i] = asinh(pairs[i].toDouble()).toFloat()
        }
        return unary to pairs
    }

    /** The selector logits `[16]` (float32). [unaryGeometry] is `unary[:, 96:]`, shape `[16,16]`. */
    fun choice(encoded: FloatArray, unaryGeometry: FloatArray, pairs: FloatArray, previousValid: Boolean): FloatArray {
        require(encoded.size == ENCODED) { "encoded must be $ENCODED" }
        require(unaryGeometry.size == HEADS * 16) { "unaryGeometry must be $HEADS*16" }
        require(pairs.size == HEADS * PAIR_DIM) { "pairs must be $HEADS*$PAIR_DIM" }

        // shared[c] = sum_i unaryWeight[c,i]*encoded[i] + unaryBias[c]   (latent part, cols 0:96)
        val shared = FloatArray(64)
        for (c in 0 until 64) {
            var acc = unaryBias[c]
            for (i in 0 until ENCODED) acc += unaryWeight[c * UNARY_DIM + i] * encoded[i]
            shared[c] = acc
        }
        val logits = FloatArray(HEADS)
        for (k in 0 until HEADS) {
            // unary[k,c] = SiLU(shared[c] + sum_j unaryGeometry[k,j]*unaryWeight[c,96+j])
            var logit = unaryOutBias[0]
            for (c in 0 until 64) {
                var g = 0f
                for (j in 0 until 16) g += unaryGeometry[k * 16 + j] * unaryWeight[c * UNARY_DIM + ENCODED + j]
                val v = shared[c] + g
                val u = v * sigmoid(v)
                logit += u * unaryOut[c]
            }
            logits[k] = logit
        }
        if (previousValid) {
            // context = SiLU(contextWeight @ encoded + contextBias)  [16]
            val context = FloatArray(16)
            for (c2 in 0 until 16) {
                var acc = contextBias[c2]
                for (i in 0 until ENCODED) acc += contextWeight[c2 * ENCODED + i] * encoded[i]
                context[c2] = acc * sigmoid(acc)
            }
            // sharedPair[c3] = sum_c2 pairWeight[c3,20+c2]*context[c2] + pairBias[c3]  [32]
            val sharedPair = FloatArray(32)
            for (c3 in 0 until 32) {
                var acc = pairBias[c3]
                for (c2 in 0 until 16) acc += pairWeight[c3 * 36 + 20 + c2] * context[c2]
                sharedPair[c3] = acc
            }
            for (k in 0 until HEADS) {
                var transition = pairOutBias[0]
                for (c3 in 0 until 32) {
                    // pair[k,c3] = SiLU(sharedPair[c3] + sum_j pairs[k,j]*pairWeight[c3,j])
                    var g = 0f
                    for (j in 0 until 20) g += pairs[k * PAIR_DIM + j] * pairWeight[c3 * 36 + j]
                    val v = sharedPair[c3] + g
                    transition += (v * sigmoid(v)) * pairOut[c3]
                }
                logits[k] += transition
            }
        }
        return logits
    }

    /** float32 softmax with max subtraction, matching the source's `softmax`. */
    fun softmax(logits: FloatArray): FloatArray {
        var max = Float.NEGATIVE_INFINITY
        for (x in logits) if (x > max) max = x
        val out = FloatArray(logits.size)
        var total = 0f
        for (i in logits.indices) {
            val e = exp(logits[i] - max)
            out[i] = e
            total += e
        }
        require(total.isFinite() && total > 0f) { "invalid categorical probabilities" }
        for (i in out.indices) out[i] /= total
        return out
    }

    /**
     * Draw a head by the exponential race `argmax(weights / Exp(1))` (Gumbel-max), distributionally
     * identical to ABCurves' reference multinomial. The RNG stream is [kotlin.random.Random].
     */
    fun categorical(probabilities: FloatArray, rng: Random): Int {
        var best = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in probabilities.indices) {
            val u = rng.nextDouble()
            val exponential = -ln(1.0 - u) // Exp(1); u in [0,1) so this is in (0, inf)
            val score = probabilities[i] / exponential
            if (score > bestScore) {
                bestScore = score
                best = i
            }
        }
        return best
    }

    private fun sigmoid(x: Float): Float {
        val z = exp(-abs(x))
        val d = 1.0f + z
        return if (x >= 0.0f) 1.0f / d else z / d
    }

    private fun abs(x: Float): Float = if (x >= 0f) x else -x

    private fun asinh(x: Double): Double =
        if (x >= 0.0) ln(x + sqrt(x * x + 1.0)) else -ln(-x + sqrt(x * x + 1.0))

    companion object {
        const val HEADS = ContinuousMotor.HEADS       // 16
        const val WEIGHTS = ContinuousMotor.WEIGHTS   // 21
        const val DOF = ContinuousMotor.DOF           // 2
        const val ENCODED = ContinuousMotor.ENCODED   // 96
        const val MEAN_TIMES = 16
        const val UNARY_DIM = 112
        const val PAIR_DIM = 20
    }
}
