package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Pins [ContinuousEvents] to ABCurves' own kernels and networks. Three references:
 *  - `abcurves/event_reference.bin`: `event_features(..., backend='numpy')` raw[22]/context[32]/
 *    basis[2,2] over nine causal states (three feature states x modes 0/1/2), reusing the causal
 *    histories of `feature_reference.bin` plus the hold/innovation context.
 *  - `abcurves/events_net_reference.bin`: the events networks' duration/coefficients/frequency/hazard
 *    for seven contexts, produced by `events.onnx` (sha256 cd839db3…) under ONNX Runtime — the
 *    ground truth for the float32 forward.
 *  - `abcurves/c2_reference.bin`: `c2_path(..., backend='numpy')` braking arcs.
 */
class ContinuousEventsTest {

    private fun load(path: String): AbcurvesWeights {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing test resource: $path")
        return stream.use { AbcurvesWeights.read(it) }
    }

    private val fref = load("abcurves/feature_reference.bin")
    private val eref = load("abcurves/event_reference.bin")
    private val nref = load("abcurves/events_net_reference.bin")
    private val cref = load("abcurves/c2_reference.bin")
    private val events = ContinuousEvents(load("abcurves/events_weights.bin"))

    private fun maxDiffF(a: FloatArray, b: FloatArray): Float {
        var m = 0f
        for (i in a.indices) { val d = abs(a[i] - b[i]); if (d > m) m = d }
        return m
    }

    private fun maxDiffD(a: DoubleArray, b: DoubleArray): Double {
        var m = 0.0
        for (i in a.indices) { val d = abs(a[i] - b[i]); if (d > m) m = d }
        return m
    }

    @Test
    fun `eventFeatures reproduces kernels_event_features across modes`() {
        var worstRaw = 0f; var worstCtx = 0f; var worstBasis = 0.0
        for (s in 0 until SAMPLES) {
            val hist = fref.f64("s$s.history"); val pos = fref.f64("s$s.position"); val tgt = fref.f64("s$s.target")
            val avail = fref.i64("s$s.available"); val valid = fref.bool("s$s.valid")
            val mk = fref.bool("s$s.motionKnown"); val cut = fref.i64("s$s.cutUs")[0]
            for (mode in 0..2) {
                val k = "e${s}m$mode"
                val ef = events.eventFeatures(
                    hist, pos, tgt, avail, valid, mk, cut,
                    eref.f64("$k.holdAge")[0].toInt(),
                    eref.f64("$k.holdTarget"),
                    eref.f64("$k.holdPosition"),
                    eref.f64("$k.initialError")[0],
                    eref.f64("$k.innovationAge")[0].toInt(),
                    mode,
                )
                worstRaw = maxOf(worstRaw, maxDiffF(ef.raw, eref.f32("$k.raw")))
                worstCtx = maxOf(worstCtx, maxDiffF(ef.context, eref.f32("$k.x")))
                worstBasis = maxOf(worstBasis, maxDiffD(ef.basis, eref.f64("$k.basis")))
            }
        }
        assertTrue(worstRaw < RAW_TOL, "raw diverged: $worstRaw")
        assertTrue(worstCtx < CTX_TOL, "context diverged: $worstCtx")
        assertTrue(worstBasis < BASIS_TOL, "basis diverged: $worstBasis")
    }

    @Test
    fun `eventsForward reproduces events_onnx duration coefficients frequency hazard`() {
        var worstDur = 0f; var worstCoeff = 0f; var worstFreq = 0f; var worstHaz = 0f
        for (i in 0 until CONTEXTS) {
            val out = events.eventsForward(nref.f32("c$i.context"))
            worstDur = maxOf(worstDur, maxDiffF(out.duration, nref.f32("c$i.duration")))
            worstCoeff = maxOf(worstCoeff, maxDiffF(out.coefficients, nref.f32("c$i.coefficients")))
            worstFreq = maxOf(worstFreq, maxDiffF(out.frequency, nref.f32("c$i.frequency")))
            worstHaz = maxOf(worstHaz, maxDiffF(out.hazard, nref.f32("c$i.hazard")))
        }
        assertTrue(worstDur < DUR_TOL, "duration diverged: $worstDur")
        assertTrue(worstCoeff < COEFF_TOL, "coefficients diverged: $worstCoeff")
        assertTrue(worstFreq < FREQ_TOL, "frequency diverged: $worstFreq")
        assertTrue(worstHaz < HAZ_TOL, "hazard diverged: $worstHaz")
    }

    @Test
    fun `c2Path reproduces kernels_c2_path braking arcs`() {
        for (j in 0 until ARCS) {
            val path = events.c2Path(
                cref.f64("p$j.velocity"),
                cref.f64("p$j.acceleration"),
                cref.f64("p$j.duration")[0],
                cref.f64("p$j.coefficients"),
                cref.f64("p$j.times"),
            )
            val d = maxDiffD(path, cref.f64("p$j.path"))
            assertTrue(d < PATH_TOL, "c2 path $j diverged: $d")
        }
    }

    companion object {
        private const val SAMPLES = 3
        private const val CONTEXTS = 7
        private const val ARCS = 2
        // Measured worst case vs the references: event raw 0.0, context 8.8e-18, basis 1.1e-16 and
        // c2 path 0.0 (all bit-exact -- the geometry is float64 and the raw/context casts match the
        // NumPy kernel exactly); the events networks are float32 vs events.onnx: duration 2.1e-4,
        // coefficients 2.6e-5, frequency/hazard 9.5e-7. Bounds sit just above that, far below the
        // signal scale, so a wrong gather/scale/clamp/frame fails loudly.
        private const val RAW_TOL = 1e-6f
        private const val CTX_TOL = 1e-6f
        private const val BASIS_TOL = 1e-12
        private const val DUR_TOL = 1e-3f
        private const val COEFF_TOL = 1e-3f
        private const val FREQ_TOL = 1e-5f
        private const val HAZ_TOL = 1e-5f
        private const val PATH_TOL = 1e-12
    }
}
