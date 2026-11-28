package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Pins [ContinuousSelector] (and the [ContinuousTracker] composition) to ABCurves' real selector. The
 * reference (`abcurves/selector_reference.bin`) holds, for three causal states, the head geometry,
 * the unary/pair selector inputs, and the resulting logits for both the unary-only case
 * (previousValid = false) and the coherent case (previousValid = true) — the logits produced by
 * `choice.onnx` under ONNX Runtime (a NumPy reimplementation of `NativeHeads.choice` was cross-checked
 * against it to ~2e-5). It also checks softmax/categorical behaviour and that a [ContinuousRuntime]
 * can actually drive a [ContinuousTracker] end to end.
 */
class ContinuousSelectorTest {

    private fun load(path: String): AbcurvesWeights {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing test resource: $path")
        return stream.use { AbcurvesWeights.read(it) }
    }

    private val weights = load("abcurves/motor_weights.bin")
    private val ref = load("abcurves/selector_reference.bin")
    private val selector = ContinuousSelector(weights)

    private fun maxDiff(a: FloatArray, b: FloatArray): Float {
        var m = 0f
        for (i in a.indices) {
            val d = abs(a[i] - b[i])
            if (d > m) m = d
        }
        return m
    }

    private fun unaryGeometry(unary: FloatArray): FloatArray {
        val g = FloatArray(ContinuousSelector.HEADS * 16)
        for (k in 0 until ContinuousSelector.HEADS)
            for (j in 0 until 16)
                g[k * 16 + j] = unary[k * ContinuousSelector.UNARY_DIM + ContinuousSelector.ENCODED + j]
        return g
    }

    @Test
    fun `decodeGeometry reproduces the head geometry`() {
        var worst = 0f
        for (s in 0 until SAMPLES) {
            val heads = selector.decodeGeometry(ref.f32("s$s.coefficients"), ref.f64("s$s.incoming"))
            worst = maxOf(worst, maxDiff(heads, ref.f32("s$s.heads")))
        }
        assertTrue(worst < GEOM_TOL, "heads diverged: $worst")
    }

    @Test
    fun `selectorInputs reproduces unary and pairs (with and without a previous head)`() {
        var worstUnary = 0f
        var worstPairs = 0f
        for (s in 0 until SAMPLES) {
            val heads = ref.f32("s$s.heads")
            val encoded = ref.f32("s$s.encoded")
            // case A: no previous
            val (uA, pA) = selector.selectorInputs(encoded, heads, null, null)
            worstUnary = maxOf(worstUnary, maxDiff(uA, ref.f32("sA$s.unary")))
            worstPairs = maxOf(worstPairs, maxDiff(pA, ref.f32("sA$s.pairs")))
            // case B: with a previous head and actual step
            val (uB, pB) = selector.selectorInputs(encoded, heads, ref.f32("sB$s.previous"),
                doubleArrayOf(ref.f32("sB$s.actualStep")[0].toDouble(), ref.f32("sB$s.actualStep")[1].toDouble()))
            worstUnary = maxOf(worstUnary, maxDiff(uB, ref.f32("sB$s.unary")))
            worstPairs = maxOf(worstPairs, maxDiff(pB, ref.f32("sB$s.pairs")))
        }
        assertTrue(worstUnary < INPUT_TOL, "unary diverged: $worstUnary")
        assertTrue(worstPairs < INPUT_TOL, "pairs diverged: $worstPairs")
    }

    @Test
    fun `choice reproduces the real selector logits in both modes`() {
        var worstA = 0f
        var worstB = 0f
        for (s in 0 until SAMPLES) {
            val encoded = ref.f32("s$s.encoded")
            val uA = ref.f32("sA$s.unary"); val pA = ref.f32("sA$s.pairs")
            val lA = selector.choice(encoded, unaryGeometry(uA), pA, false)
            worstA = maxOf(worstA, maxDiff(lA, ref.f32("sA$s.logits")))
            val uB = ref.f32("sB$s.unary"); val pB = ref.f32("sB$s.pairs")
            val lB = selector.choice(encoded, unaryGeometry(uB), pB, true)
            worstB = maxOf(worstB, maxDiff(lB, ref.f32("sB$s.logits")))
        }
        assertTrue(worstA < LOGIT_TOL, "unary-only logits diverged: $worstA")
        assertTrue(worstB < LOGIT_TOL, "coherent logits diverged: $worstB")
    }

    @Test
    fun `softmax normalizes and categorical favors the peaked head`() {
        val logits = FloatArray(16) { if (it == 3) 12f else 0f }
        val probs = selector.softmax(logits)
        var sum = 0f
        for (p in probs) sum += p
        assertTrue(abs(sum - 1f) < 1e-5f, "softmax must sum to 1, got $sum")
        assertTrue(probs[3] > 0.99f, "the peaked logit should dominate, got ${probs[3]}")
        val rng = Random(1)
        var hits = 0
        repeat(2000) { if (selector.categorical(probs, rng) == 3) hits++ }
        assertTrue(hits > 1900, "categorical should pick the dominant head, got $hits/2000")
    }

    @Test
    fun `a runtime can drive a tracker end to end and the aim moves toward the target`() {
        val tracker = ContinuousTracker(weights, seed = 7)
        val rt = ContinuousRuntime(tracker, DoubleArray(2), null, 7)
        // a target far to the right in common counts
        rt.updateTarget(doubleArrayOf(2000.0, 0.0), 0)
        val out = rt.advance(64000) // two commit windows
        assertTrue(out.count == 64, "expected 64 endpoints")
        assertTrue(rt.decisions() >= 1, "tracker should have planned")
        assertTrue(out.xy.all { it.isFinite() }, "positions must be finite")
        val (x, _) = rt.currentXy()
        assertTrue(x > 0.0, "the aim should have moved toward the target, x=$x")
        assertTrue(tracker.planCount == rt.decisions(), "tracker plan count should match decisions")
    }

    companion object {
        private const val SAMPLES = 3
        // Measured worst case vs the choice.onnx-validated reference: heads 0.0 (exact), unary 6e-8,
        // logits 1.7e-5. Bounds sit well above that yet far below the signal scale (heads/logits reach
        // ~30), so a transposed weight, swapped gate or wrong gather fails loudly.
        private const val GEOM_TOL = 1e-4f
        private const val INPUT_TOL = 1e-5f
        private const val LOGIT_TOL = 1e-3f
    }
}
