package com.liquidaddon.aiming.abcurves

/**
 * The Minecraft-facing facade over the learned ABCurves planner: same call shape as the geometric
 * [ProDmpAimDriver] (`syncTo`, `nextSteps`, `approach`, `AngularStep` in degrees of yaw/pitch), but
 * the movement comes from the trained motor + coherence selector running inside a [ContinuousRuntime]
 * instead of a hand-written ProDMP spring. This is the object an aim engine would drive in hand/legit
 * mode: it keeps its own position in ABCurves common counts internally and exposes angular steps in
 * degrees, exactly like the existing driver, so the two sources are interchangeable downstream.
 *
 * Per call, [nextSteps]:
 *  1. maps the target yaw/pitch (degrees) to a planner position through [AimCountBridge];
 *  2. posts it as a receipt and advances the runtime one commit window (32 samples = 32 ms);
 *  3. converts the resulting common-count displacements back to yaw/pitch degree deltas.
 *
 * The target is *given*, never chosen here — target selection stays with the engine, which is what
 * keeps the aim exact; the planner only decides the human-like way to travel to it. After the engine
 * executes a step (possibly clamped by MaxSpeed or snapped to the mouse lattice), it calls [syncTo]
 * with the real rotation so the planner continues from where the camera actually is.
 *
 * This drives the *complete* planner (see [ContinuousPlanner]): tracking, the learned C2 brake that
 * settles the hand to rest, and the hold that waits for a real innovation before resuming — so the aim
 * accelerates, glides, brakes and holds like a hand rather than tracking forever. The engine's existing
 * gates (dead zone, Range, switch delay) still decide when a step is emitted at all. Reaction delay, if
 * wanted, is the engine's existing ReactionDelay/FadeIn — this facade posts the target receipt
 * immediately by default (pass a future [timeUs] to model a delayed sighting).
 *
 * Provenance/license: ABCurves by Optima Manent, code MIT, datasets CC BY 4.0. The Minecraft degree
 * convention bridge is application-side (see [AimCountBridge]), not ABCurves code.
 */
class AimPlanner(
    weights: AbcurvesWeights,
    seed: Long = 7,
    private val commitWindow: Int = ContinuousDecoder.COMMIT,
) {
    init {
        require(commitWindow in 1..ContinuousDecoder.COMMIT) {
            "commitWindow must be within one 32-sample commit, got $commitWindow"
        }
    }

    /** The pure angle↔count bridge (yaw↔x, pitch↔-y). */
    val bridge = AimCountBridge()

    private val planner = ContinuousPlanner(weights, seed)
    private val runtime = ContinuousRuntime(planner, DoubleArray(2), null, seed)

    /** Restart from a known rotation (degrees) with a fresh stream and cleared mode/selector state. */
    fun reset(seed: Long, yawDeg: Double, pitchDeg: Double) {
        planner.reset(seed)
        val p = bridge.mcToPlanner(yawDeg, pitchDeg)
        runtime.reset(p, null, seed)
    }

    /** The planner's own position as (yaw, pitch) in degrees. */
    fun position(): Pair<Double, Double> {
        val p = runtime.currentXy()
        val mc = bridge.plannerToMc(p[0], p[1])
        return mc[0] to mc[1]
    }

    /** Reconcile the planner with the rotation the engine actually executed (degrees). */
    fun syncTo(yawDeg: Double, pitchDeg: Double) {
        val p = bridge.mcToPlanner(yawDeg, pitchDeg)
        runtime.reconcile(p[0], p[1])
    }

    /**
     * Plan the next [steps] angular moves (degrees) toward the target rotation. [timeUs] is the
     * receipt/advance time in microseconds; the default advances exactly one commit window from the
     * runtime's current clock. Returns at most [commitWindow] steps.
     */
    fun nextSteps(
        targetYawDeg: Double,
        targetPitchDeg: Double,
        steps: Int = commitWindow,
        timeUs: Long = runtime.timeUs + ContinuousRuntime.COMMIT_SAMPLES * ContinuousRuntime.SAMPLE_US,
    ): List<ProDmpAimDriver.AngularStep> {
        val target = bridge.mcToPlanner(targetYawDeg, targetPitchDeg)
        val before = runtime.currentXy()
        runtime.updateTarget(target, timeUs)
        val out = runtime.advance(timeUs)
        val n = minOf(steps, out.count)
        val result = ArrayList<ProDmpAimDriver.AngularStep>(n)
        // AdvanceResult.xy holds absolute cumulative positions; the per-sample angular displacement is
        // the difference of consecutive positions, which equals the committed action to float64 rounding.
        var prevX = before[0]
        var prevY = before[1]
        for (i in 0 until n) {
            val cx = out.xy[i * 2]
            val cy = out.xy[i * 2 + 1]
            val deg = bridge.plannerDeltaToMcDegrees(cx - prevX, cy - prevY)
            prevX = cx
            prevY = cy
            result.add(ProDmpAimDriver.AngularStep(deg[0], deg[1]))
        }
        return result
    }

    /**
     * One Minecraft tick's worth of aim, as a single angular step in degrees. The planner runs at
     * 1 kHz (one sample per millisecond) and commits 32 ms windows, while Minecraft ticks at 20 Hz
     * (~[tickUs] = 50000 us). This advances the runtime by one tick and sums the per-millisecond
     * displacements it emitted into the single (dyaw, dpitch) degree step the aim engine applies that
     * tick — the temporal bridge from the planner's 1 kHz human motion to the tick-rate camera. The
     * engine still clamps it (MaxSpeed/softLimit), snaps it to the mouse lattice (quantizeDelta) and
     * guards it downstream, so the step here is the *intent*, not the executed rotation.
     */
    fun tickStep(
        targetYawDeg: Double,
        targetPitchDeg: Double,
        tickUs: Long = TICK_US,
        timeUs: Long = runtime.timeUs + tickUs,
    ): ProDmpAimDriver.AngularStep {
        val samples = (tickUs / ContinuousRuntime.SAMPLE_US).toInt().coerceAtLeast(1)
        val steps = nextSteps(targetYawDeg, targetPitchDeg, samples, timeUs)
        var dyaw = 0.0
        var dpitch = 0.0
        for (s in steps) {
            dyaw += s.dyaw
            dpitch += s.dpitch
        }
        return ProDmpAimDriver.AngularStep(dyaw, dpitch)
    }

    /** Repeatedly plan windows until the aim is within [toleranceDeg] of the target or the budget runs out. */
    fun approach(
        targetYawDeg: Double,
        targetPitchDeg: Double,
        maxWindows: Int = 16,
        toleranceDeg: Double = 0.5,
    ): List<ProDmpAimDriver.AngularStep> {
        val all = ArrayList<ProDmpAimDriver.AngularStep>()
        repeat(maxWindows) {
            val (yaw, pitch) = position()
            val dyaw = bridge.wrapDegrees(targetYawDeg - yaw)
            val dpitch = targetPitchDeg - pitch
            if (kotlin.math.hypot(dyaw, dpitch) <= toleranceDeg) return@repeat
            val window = nextSteps(targetYawDeg, targetPitchDeg)
            if (window.isEmpty()) return@repeat
            all.addAll(window)
            // the runtime already advanced; nothing to syncTo here unless the engine clamps
        }
        return all
    }

    /** How many commit windows the planner has produced since the last reset. */
    val decisions: Int get() = planner.decisionCount

    /** The planner's current mode (0 tracking, 1 braking, 2 holding, -1 before the first plan). */
    val mode: Int get() = planner.currentMode

    companion object {
        /** Minecraft ticks at 20 Hz: one tick is 50 ms = 50000 us of planner time. */
        const val TICK_US = 50_000L
    }
}
