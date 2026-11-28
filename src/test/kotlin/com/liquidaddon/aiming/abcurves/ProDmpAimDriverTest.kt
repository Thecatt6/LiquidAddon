package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Behavioural checks for the [ProDmpAimDriver] bridge: it must home to the target the caller
 * supplies (keeping the aim exact), arrive with a human deceleration rather than a snap, keep its
 * internal position consistent with the steps it emits, track a moving target across re-plans, and
 * reconcile to the executed rotation via [ProDmpAimDriver.syncTo].
 */
class ProDmpAimDriverTest {

    @Test
    fun `the driver homes to the target the caller supplies`() {
        val driver = ProDmpAimDriver()
        driver.syncTo(0.0, 0.0)
        driver.approach(targetYaw = 30.0, targetPitch = -12.0, maxWindows = 16)
        val (y, p) = driver.position()
        assertTrue(abs(y - 30.0) < 0.01, "yaw did not home: $y vs 30.0")
        assertTrue(abs(p - (-12.0)) < 0.01, "pitch did not home: $p vs -12.0")
    }

    @Test
    fun `the approach is a single-peaked ballistic reach that brakes into the target`() {
        val driver = ProDmpAimDriver()
        driver.syncTo(0.0, 0.0)
        val steps = driver.approach(targetYaw = 40.0, targetPitch = 0.0, maxWindows = 12)
        val mags = steps.map { it.magnitude }
        val peak = mags.indices.maxBy { mags[it] }
        // a hand accelerates from rest, so the peak is not the very first step (no snap) ...
        assertTrue(peak > 0, "snapped: peak at step $peak")
        assertTrue(mags[0] > 0.1, "first step suspiciously small: ${mags[0]}")
        // ... then eases off monotonically through the braking phase to a near-stop on the target
        assertTrue(mags.last() < mags[peak] * 0.05, "no braking: peak ${mags[peak]}, last ${mags.last()}")
        val floor = mags[peak] * 1e-3 // below this the steps are settled float64 noise, not motion
        var i = peak + 1
        while (i < mags.size && mags[i] > floor) {
            assertTrue(mags[i] <= mags[i - 1] + 1e-9,
                "step $i grew during braking: ${mags[i - 1]} -> ${mags[i]}")
            i++
        }
        // whatever remains is the settled tail; its total movement must be negligible
        val tail = mags.subList(i, mags.size).sum()
        assertTrue(tail < mags[peak] * 1e-2, "settled tail still moving: $tail vs peak ${mags[peak]}")
    }

    @Test
    fun `the emitted steps sum to the change in internal position`() {
        val driver = ProDmpAimDriver()
        driver.syncTo(5.0, -3.0)
        val (y0, p0) = driver.position()
        val steps = driver.approach(targetYaw = 20.0, targetPitch = 8.0, maxWindows = 8)
        val (y1, p1) = driver.position()
        val sumYaw = steps.sumOf { it.dyaw }
        val sumPitch = steps.sumOf { it.dpitch }
        assertTrue(abs((y0 + sumYaw) - y1) < 1e-9, "yaw cumsum drifted")
        assertTrue(abs((p0 + sumPitch) - p1) < 1e-9, "pitch cumsum drifted")
    }

    @Test
    fun `re-planning tracks a target that moves between windows`() {
        val driver = ProDmpAimDriver(commitWindow = 8)
        driver.syncTo(0.0, 0.0)
        // target drifts right each window; the driver must follow, not lag behind a stale goal
        var target = 0.0
        repeat(20) {
            target += 2.0
            driver.nextSteps(targetYaw = target, targetPitch = 0.0)
        }
        val (y, _) = driver.position()
        assertTrue(abs(y - target) < 1.0, "driver lagged the moving target: $y vs $target")
    }

    @Test
    fun `syncTo snaps the internal belief back to the executed rotation`() {
        val driver = ProDmpAimDriver()
        driver.syncTo(0.0, 0.0)
        driver.nextSteps(targetYaw = 30.0, targetPitch = 0.0, steps = 4)
        // pretend the engine only executed half of it (a clamp); reconcile and re-plan
        driver.syncTo(7.5, 0.0)
        val (y, _) = driver.position()
        assertTrue(abs(y - 7.5) < 1e-12, "syncTo did not reset position: $y")
        driver.approach(targetYaw = 30.0, targetPitch = 0.0, maxWindows = 16)
        val (y2, _) = driver.position()
        assertTrue(abs(y2 - 30.0) < 0.01, "did not re-home after sync: $y2")
    }

    @Test
    fun `a settled driver emits near-zero steps and does not jitter`() {
        val driver = ProDmpAimDriver()
        driver.syncTo(10.0, 10.0)
        // already on target: the steps must be negligible
        val steps = driver.nextSteps(targetYaw = 10.0, targetPitch = 10.0, steps = 8)
        val total = steps.sumOf { hypot(it.dyaw, it.dpitch) }
        assertTrue(total < 1e-6, "settled driver jittered: total step $total")
    }
}
