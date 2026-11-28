package com.liquidaddon.aiming.abcurves

/**
 * The tick-by-tick bridge between Minecraft's aim engine and the [ProDmp] motion generator.
 *
 * It answers exactly one question: *"I am currently pointing at (yaw, pitch); the target is at
 * (yaw, pitch); what human-looking sequence of angular steps gets me there?"* That is the
 * "where am I → where should I aim next" flow, expressed in the same 2D angular plane the aim
 * engine already uses (yaw = left/right, pitch = up/down), not in screen pixels.
 *
 * Honest scope — what this does and does not decide:
 * - It does **not** choose the target. The target always comes from the caller (the existing
 *   target tracker / aim engine), which is what keeps the aim *exact*. This driver only supplies
 *   the *manner* of arrival: a critically-damped, decelerating ProDMP path instead of a snap or a
 *   linear ramp.
 * - The endpoint converges to the target to within float64 rounding of a basis coefficient (not a
 *   hard constraint); the engine's existing quantization/snap finalizes the last sub-count.
 * - This is the **geometric foundation only**. The learned GRU motor that proposes the forcing
 *   weights (micro-corrections, hesitation, the "same hand" continuity across plans), the
 *   selector, and the activity/braking models are later slices that need the ONNX weights. Here
 *   the forcing weights are zero, so the path is a pure homing spring toward the target.
 *
 * Streaming, like ABCurves' Continuous planner. The real planner commits a short window
 * (commit = 32 steps) and then re-plans against the latest target. [nextSteps] mirrors that: it
 * returns the next committed window of angular deltas from the current internal position toward
 * the current target, carrying the boundary velocity so successive windows join smoothly.
 *
 * Reconciliation. The planner tracks its *own* generated position, so without correction it would
 * drift from the rotation the engine actually executed (player input, engine clamps, latency).
 * [syncTo] resets the internal position to the executed rotation; call it whenever the real
 * crosshair and the driver's belief diverge.
 */
class ProDmpAimDriver(
    private val prodmp: ProDmp = ProDmp(),
    /** Number of angular steps committed per re-plan, mirroring ABCurves' commit window. */
    private val commitWindow: Int = 32,
) {
    /** One committed angular step, in degrees (yaw, pitch). */
    data class AngularStep(val dyaw: Double, val dpitch: Double) {
        val magnitude: Double get() = kotlin.math.hypot(dyaw, dpitch)
    }

    // Internal generated position, degrees.
    private var posYaw = 0.0
    private var posPitch = 0.0
    // Boundary velocity carried between windows, degrees/step (smooth-continuation heuristic;
    // the learned motor replaces this in a later slice).
    private var velYaw = 0.0
    private var velPitch = 0.0
    private var started = false

    /** The driver's current internal generated position (yaw, pitch), degrees. */
    fun position(): Pair<Double, Double> = posYaw to posPitch

    /**
     * Reconcile the driver's internal position with the rotation the engine actually executed.
     * Clears the carried velocity, so the next window starts from rest at the real crosshair.
     */
    fun syncTo(yaw: Double, pitch: Double) {
        posYaw = yaw
        posPitch = pitch
        velYaw = 0.0
        velPitch = 0.0
        started = true
    }

    /**
     * Produce the next committed window of angular steps from the current internal position toward
     * [targetYaw]/[targetPitch]. Returns at most [steps] (default [commitWindow]) steps and advances
     * the internal position by them, so calling this repeatedly walks the whole approach.
     *
     * If [syncTo] has not been called, the driver assumes it starts pointing at (0, 0); call
     * [syncTo] with the real rotation before the first window for an honest start.
     */
    fun nextSteps(targetYaw: Double, targetPitch: Double, steps: Int = commitWindow): List<AngularStep> {
        if (!started) syncTo(0.0, 0.0)
        val n = steps.coerceAtLeast(1)
        val yB = doubleArrayOf(posYaw, posPitch)
        val ydotB = doubleArrayOf(velYaw, velPitch)
        val goal = doubleArrayOf(targetYaw, targetPitch)
        val wG = Array(prodmp.nWeights) { doubleArrayOf(0.0, 0.0) }
        val deltas = prodmp.generateDeltas(wG, ydotB, n, yB = yB, goal = goal, goalMode = "target")

        val out = ArrayList<AngularStep>(n)
        for (d in deltas) {
            out += AngularStep(d[0], d[1])
            posYaw += d[0]
            posPitch += d[1]
        }
        val last = deltas[deltas.size - 1]
        velYaw = last[0]
        velPitch = last[1]
        return out
    }

    /**
     * Walk the whole approach to a fixed target in committed windows, returning every step.
     * Convenience for tests and for the offline prototype; the in-game path calls [nextSteps]
     * once per tick against the latest (possibly moving) target instead.
     */
    fun approach(targetYaw: Double, targetPitch: Double, maxWindows: Int = 16): List<AngularStep> {
        val all = ArrayList<AngularStep>()
        repeat(maxWindows) { all += nextSteps(targetYaw, targetPitch) }
        return all
    }
}
