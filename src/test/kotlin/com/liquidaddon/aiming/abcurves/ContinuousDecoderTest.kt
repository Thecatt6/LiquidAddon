package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Validates [ContinuousDecoder] two ways. First against `decode_reference.bin`, produced by the
 * `continuous_model.py` decode formula in NumPy from the real motor coefficients. Second — and more
 * importantly — against the slice-1 [ProDmp] generator: the decoded `delta` of every head must equal
 * `ProDmp.generateDeltas(rawWeights, incoming, 128, y_b = 0, "learned")`. That second check is the
 * one that matters: it proves the learned motor's coefficients are turned into a genuine ProDMP
 * trajectory by the same generator already pinned to ABCurves' `prodmp.py`, not by a separate model.
 */
class ContinuousDecoderTest {

    private fun load(path: String): AbcurvesWeights {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing test resource: $path")
        return stream.use { AbcurvesWeights.read(it) }
    }

    private val weights = load("abcurves/motor_weights.bin")
    private val motorRef = load("abcurves/motor_reference.bin")
    private val decodeRef = load("abcurves/decode_reference.bin")
    private val decoder = ContinuousDecoder(weights)
    private val prodmp = ProDmp()

    private fun maxDiff(a: DoubleArray, b: DoubleArray): Double {
        var m = 0.0
        for (i in a.indices) {
            val d = abs(a[i] - b[i])
            if (d > m) m = d
        }
        return m
    }

    @Test
    fun `decode reproduces the continuous_model reference (delta, position, raw)`() {
        var worstDelta = 0.0
        var worstPos = 0.0
        var worstRaw = 0.0
        for (s in 0 until SAMPLES) {
            val coeff = motorRef.f32("s$s.coefficients")
            val incoming = decodeRef.f64("s$s.incoming")
            val decoded = decoder.decode(coeff, incoming)
            worstDelta = maxOf(worstDelta, maxDiff(decoded.delta, decodeRef.f64("s$s.delta")))
            worstPos = maxOf(worstPos, maxDiff(decoded.position, decodeRef.f64("s$s.position")))
            worstRaw = maxOf(worstRaw, maxDiff(decoded.raw, decodeRef.f64("s$s.raw")))
        }
        assertTrue(worstDelta < DECODE_TOL, "delta diverged: $worstDelta")
        assertTrue(worstPos < DECODE_TOL, "position diverged: $worstPos")
        assertTrue(worstRaw < RAW_TOL, "raw diverged: $worstRaw")
    }

    @Test
    fun `every head's decoded delta equals the slice-1 ProDMP generator on the decoded weights`() {
        var worst = 0.0
        for (s in 0 until SAMPLES) {
            val coeff = motorRef.f32("s$s.coefficients")
            val incoming = decodeRef.f64("s$s.incoming")
            val decoded = decoder.decode(coeff, incoming)
            for (k in 0 until ContinuousDecoder.HEADS) {
                val wG = decoded.rawWeights(k)
                val pd = prodmp.generateDeltas(
                    wG, incoming, ContinuousDecoder.FORECAST,
                    yB = DoubleArray(ContinuousDecoder.DOF), goal = null, goalMode = "learned",
                )
                for (h in 0 until ContinuousDecoder.FORECAST) {
                    for (d in 0 until ContinuousDecoder.DOF) {
                        val want = pd[h][d]
                        val got = decoded.delta[k * ContinuousDecoder.FORECAST * ContinuousDecoder.DOF + h * ContinuousDecoder.DOF + d]
                        val diff = abs(want - got)
                        if (diff > worst) worst = diff
                    }
                }
            }
        }
        assertTrue(worst < PRODMP_TIE_TOL,
            "decoded delta diverged from ProDmp.generateDeltas by $worst (>${PRODMP_TIE_TOL})")
    }

    @Test
    fun `position is the cumulative sum of delta`() {
        val coeff = motorRef.f32("s0.coefficients")
        val incoming = decodeRef.f64("s0.incoming")
        val decoded = decoder.decode(coeff, incoming)
        for (k in 0 until ContinuousDecoder.HEADS) {
            for (d in 0 until ContinuousDecoder.DOF) {
                var acc = 0.0
                for (h in 0 until ContinuousDecoder.FORECAST) {
                    acc += decoded.delta[k * ContinuousDecoder.FORECAST * ContinuousDecoder.DOF + h * ContinuousDecoder.DOF + d]
                    val pos = decoded.position[k * ContinuousDecoder.FORECAST * ContinuousDecoder.DOF + h * ContinuousDecoder.DOF + d]
                    assertTrue(abs(acc - pos) < 1e-12, "position != cumsum(delta) at head $k step $h dof $d")
                }
            }
        }
    }

    @Test
    fun `commitHead returns the first commit-window steps of the chosen head`() {
        val coeff = motorRef.f32("s0.coefficients")
        val incoming = decodeRef.f64("s0.incoming")
        val decoded = decoder.decode(coeff, incoming)
        val head = 5
        val commit = ContinuousDecoder.COMMIT
        val out = decoder.commitHead(decoded, head, commit)
        assertTrue(out.size == commit * ContinuousDecoder.DOF, "commit length")
        for (t in 0 until commit) {
            val (dy, dp) = decoded.deltaAt(head, t)
            assertTrue(abs(out[t * 2] - dy) < 1e-15 && abs(out[t * 2 + 1] - dp) < 1e-15,
                "committed step $t != head $head forecast")
        }
    }

    @Test
    fun `head selection is deterministic for a seed and covers the pool`() {
        val a = (0 until 64).map { decoder.selectHead(Random(it)) }
        val b = (0 until 64).map { decoder.selectHead(Random(it)) }
        assertTrue(a == b, "same seed must give the same head")
        val rng = Random(2026)
        val seen = (0 until 400).map { decoder.selectHead(rng) }.toSet()
        assertTrue(seen.size >= ContinuousDecoder.HEADS - 2,
            "uniform draw should reach most heads, saw ${seen.size}")
        assertTrue(seen.all { it in 0 until ContinuousDecoder.HEADS }, "head out of range")
    }

    companion object {
        private const val SAMPLES = 3
        // Measured worst case vs the float64 NumPy reference: delta 2.7e-15, position 5.7e-14,
        // raw 0.0 (the raw weights reach ~2e7, so 1e-6 is still ~5e-14 relative). Bounds sit well
        // above the measured noise yet ~1e-11 of the signal, so a real regression fails.
        private const val DECODE_TOL = 1e-11
        private const val RAW_TOL = 1e-6
        // Measured worst case of decoded delta vs the ported ProDmp.generateDeltas: 3.1e-11.
        private const val PRODMP_TIE_TOL = 1e-9
    }
}
