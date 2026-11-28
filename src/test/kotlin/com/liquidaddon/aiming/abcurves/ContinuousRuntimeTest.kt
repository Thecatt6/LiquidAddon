package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Pins the causal streaming contract of [ContinuousRuntime] using a deterministic stub policy. The
 * harness — not the policy — owns the properties that make the movement honest: 1 ms closed
 * endpoints, a 32-sample commit window, position equal to the cumsum of committed displacements, no
 * plan and no randomness consumed while there is no target, target receipts that cannot affect
 * movement before their timestamp or precede committed movement, and a clean reset. These are the
 * reaction-latency guarantees the in-game integration relies on, so they are tested independently of
 * the (later) learned policy.
 */
class ContinuousRuntimeTest {

    /** Returns a constant displacement per step and records what the harness handed it. */
    private class StubPolicy(private val dx: Double, private val dy: Double) : ContinuousPlannerPolicy {
        var planCalls = 0
        var lastSeed = Long.MIN_VALUE
        var lastHistory: DoubleArray? = null
        var lastPosition: DoubleArray? = null
        var lastNowUs = 0L
        override fun reset(seed: Long) {
            lastSeed = seed
            planCalls = 0
        }
        override fun plan(
            history: DoubleArray, position: DoubleArray, target: DoubleArray,
            available: LongArray, valid: BooleanArray, motionKnown: BooleanArray, nowUs: Long,
        ): DoubleArray {
            planCalls++
            lastHistory = history
            lastPosition = position
            lastNowUs = nowUs
            assertTrue(history.size == ContinuousRuntime.HISTORY_SAMPLES * 2, "history window must be 640x2")
            assertTrue(motionKnown.size == ContinuousRuntime.HISTORY_SAMPLES, "motionKnown window must be 640")
            return DoubleArray(ContinuousRuntime.COMMIT_SAMPLES * 2) { if (it % 2 == 0) dx else dy }
        }
    }

    private fun warmHistory(value: Double): DoubleArray =
        DoubleArray(ContinuousRuntime.WARM_HISTORY_SAMPLES * 2) { value }

    @Test
    fun `advance emits one closed endpoint per millisecond with monotonic times`() {
        val stub = StubPolicy(1.0, 0.5)
        val rt = ContinuousRuntime(stub, seed = 7)
        rt.updateTarget(doubleArrayOf(50.0, 25.0), 0)
        val out = rt.advance(5000)
        assertTrue(out.count == 5, "expected 5 endpoints, got ${out.count}")
        for (i in 0 until 5) assertTrue(out.timeUs[i] == (i + 1) * 1000L, "time[${out.timeUs[i]}] at $i")
    }

    @Test
    fun `with a target the position is the cumsum of committed displacements and re-plans every 32`() {
        val stub = StubPolicy(1.0, 0.5)
        val rt = ContinuousRuntime(stub, seed = 7)
        rt.updateTarget(doubleArrayOf(1000.0, 1000.0), 0)
        rt.advance(32000)
        var pos = rt.currentXy()
        assertTrue(abs(pos[0] - 32.0) < 1e-9 && abs(pos[1] - 16.0) < 1e-9,
            "after one commit window position should be (32,16), got (${pos[0]},${pos[1]})")
        assertTrue(rt.decisions() == 1, "one plan per 32 committed points, got ${rt.decisions()}")
        rt.advance(64000)
        pos = rt.currentXy()
        assertTrue(abs(pos[0] - 64.0) < 1e-9 && abs(pos[1] - 32.0) < 1e-9,
            "second window should double it, got (${pos[0]},${pos[1]})")
        assertTrue(rt.decisions() == 2, "expected 2 plans, got ${rt.decisions()}")
        assertTrue(stub.planCalls == 2, "stub should be called exactly twice")
    }

    @Test
    fun `with no target the position is preserved and no plan or randomness is consumed`() {
        val stub = StubPolicy(1.0, 0.5)
        val rt = ContinuousRuntime(stub, DoubleArray(2) { 3.0 }, seed = 7)
        val out = rt.advance(10000)
        assertTrue(out.count == 10)
        for (i in 0 until 10) {
            val (x, y) = out.point(i)
            assertTrue(x == 3.0 && y == 3.0, "no-target advance must hold position, got ($x,$y)")
        }
        assertTrue(rt.decisions() == 0, "no plan without a target")
        assertTrue(stub.planCalls == 0, "policy must not be called without a target")
    }

    @Test
    fun `a target receipt does not affect movement before its timestamp`() {
        val stub = StubPolicy(1.0, 0.5)
        val rt = ContinuousRuntime(stub, seed = 7)
        rt.updateTarget(doubleArrayOf(500.0, 500.0), 100000) // receipt at 100 ms
        rt.advance(50000) // up to 50 ms: still no target installed
        assertTrue(rt.decisions() == 0, "receipt at 100ms must not plan before then")
        assertTrue(rt.currentXy().let { it[0] == 0.0 && it[1] == 0.0 }, "position must not move early")
        rt.advance(150000) // past the receipt: plans begin
        assertTrue(rt.decisions() >= 1, "plan should start once the receipt is reached")
        assertTrue(rt.currentXy()[0] > 0.0, "position should move after the receipt")
    }

    @Test
    fun `a receipt that precedes committed movement is rejected`() {
        val stub = StubPolicy(1.0, 0.5)
        val rt = ContinuousRuntime(stub, seed = 7)
        rt.updateTarget(doubleArrayOf(10.0, 10.0), 0)
        rt.advance(50000) // nowUs = 50 ms
        assertFailsWith<IllegalArgumentException> {
            rt.updateTarget(doubleArrayOf(20.0, 20.0), 40000) // 40 ms < nowUs
        }
    }

    @Test
    fun `reset restores the initial state and clears decisions`() {
        val stub = StubPolicy(1.0, 0.5)
        val rt = ContinuousRuntime(stub, DoubleArray(2) { 2.0 }, seed = 7)
        rt.updateTarget(doubleArrayOf(999.0, 999.0), 0)
        rt.advance(40000)
        assertTrue(rt.decisions() > 0)
        rt.reset()
        assertTrue(rt.decisions() == 0, "decisions reset")
        assertTrue(stub.planCalls == 0, "stub reset clears its counter")
        val pos = rt.currentXy()
        assertTrue(pos[0] == 2.0 && pos[1] == 2.0, "position restored to initial, got (${pos[0]},${pos[1]})")
    }

    @Test
    fun `the planner receives the warm history at the tail of the causal window`() {
        val stub = StubPolicy(0.0, 0.0)
        val warm = warmHistory(0.25)
        val rt = ContinuousRuntime(stub, DoubleArray(2), warm, seed = 7)
        rt.updateTarget(doubleArrayOf(10.0, 10.0), 0)
        rt.advance(1000) // triggers one plan at cursor 0
        val hist = stub.lastHistory ?: error("planner was not called")
        // After initializeObservation the older 480 slots are zeroed; the warm 160 sit at the tail.
        val tail = ContinuousRuntime.HISTORY_SAMPLES - ContinuousRuntime.WARM_HISTORY_SAMPLES // 480
        for (i in 0 until ContinuousRuntime.WARM_HISTORY_SAMPLES) {
            assertTrue(abs(hist[(tail + i) * 2] - 0.25) < 1e-12,
                "warm slot $i should be 0.25, got ${hist[(tail + i) * 2]}")
        }
        for (i in 0 until tail) {
            assertTrue(hist[i * 2] == 0.0 && hist[i * 2 + 1] == 0.0, "older slot $i should be zeroed")
        }
        assertTrue(stub.lastPosition!!.size == 2)
        assertTrue(stub.lastNowUs == 0L, "first plan happens at numerical time 0")
    }

    @Test
    fun `needsPlan reflects the commit boundary and target availability`() {
        val stub = StubPolicy(1.0, 0.5)
        val rt = ContinuousRuntime(stub, seed = 7)
        assertTrue(!rt.needsPlan(), "no target -> no plan needed")
        rt.updateTarget(doubleArrayOf(50.0, 50.0), 0)
        assertTrue(rt.needsPlan(), "target queued at now -> plan needed")
        rt.advance(16000) // commit half of the 32-window -> mid-window
        assertTrue(!rt.needsPlan(), "mid-window: the current plan still has points to give")
        rt.advance(32000) // commit the other half -> back to the boundary
        assertTrue(rt.needsPlan(), "at the next commit boundary a fresh plan is needed")
        assertTrue(rt.decisions() == 1, "a half+half commit is still one plan, got ${rt.decisions()}")
    }
}
