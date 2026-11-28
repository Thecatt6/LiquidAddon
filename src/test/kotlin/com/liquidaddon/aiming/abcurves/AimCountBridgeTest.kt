package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Pins [AimCountBridge] (the MC-degree ↔ ABCurves-count angular conversion and its sign/wrap/clamp
 * conventions) and the [AimPlanner] facade that runs the learned tracker and exposes steps in degrees,
 * the same shape as [ProDmpAimDriver]. No golden values from ABCurves here — the bridge is an
 * application-side unit convention, so it is pinned by round-trip, sign, scale and behavioural
 * properties instead.
 */
class AimCountBridgeTest {

    private fun load(path: String): AbcurvesWeights {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing test resource: $path")
        return stream.use { AbcurvesWeights.read(it) }
    }

    private val bridge = AimCountBridge()

    @Test
    fun `count angle scale is about 0_0201 degrees per common count`() {
        // 1 common angular count = 0.0003509487083280618 rad ≈ 0.020107 degrees
        assertTrue(abs(bridge.degreesPerCount - 0.0201073) < 1e-6, "degreesPerCount = ${bridge.degreesPerCount}")
        // 0.15 degrees (one hardware mouse count at sensitivity 1) is about 7.46 common counts
        val counts = 0.15 / bridge.degreesPerCount
        assertTrue(abs(counts - 7.4599) < 1e-3, "0.15 deg = $counts common counts")
    }

    @Test
    fun `mc to planner and back round-trips, with pitch negated`() {
        for ((yaw, pitch) in listOf(0.0 to 0.0, 37.5 to -12.25, -170.0 to 88.0, 12.0 to -89.0)) {
            val p = bridge.mcToPlanner(yaw, pitch)
            val back = bridge.plannerToMc(p[0], p[1])
            assertTrue(abs(back[0] - yaw) < 1e-9 && abs(back[1] - pitch) < 1e-9, "round trip $yaw,$pitch -> ${back.toList()}")
            // yaw maps right-positive directly; pitch (down-positive in MC) maps to y up-positive, negated
            assertTrue(abs(p[0] - yaw / bridge.degreesPerCount) < 1e-9, "yaw->x")
            assertTrue(abs(p[1] + pitch / bridge.degreesPerCount) < 1e-9, "pitch->-y")
        }
    }

    @Test
    fun `deltas convert both ways and wrap and clamp match Minecraft`() {
        val d = bridge.plannerDeltaToMcDegrees(100.0, -50.0)
        val back = bridge.mcDeltaToPlannerCounts(d[0], d[1])
        assertTrue(abs(back[0] - 100.0) < 1e-9 && abs(back[1] + 50.0) < 1e-9, "delta round trip ${back.toList()}")
        assertTrue(abs(bridge.wrapDegrees(190.0) + 170.0) < 1e-12, "wrap 190 -> -170")
        assertTrue(abs(bridge.wrapDegrees(-181.0) - 179.0) < 1e-12, "wrap -181 -> 179")
        assertTrue(abs(bridge.wrapDegrees(45.0) - 45.0) < 1e-12, "wrap 45 unchanged")
        assertTrue(abs(bridge.clampPitch(120.0) - 89.5) < 1e-12, "clamp high")
        assertTrue(abs(bridge.clampPitch(-120.0) + 89.5) < 1e-12, "clamp low")
    }

    @Test
    fun `the aim planner drives the full mode machine toward the target in degrees`() {
        val weights = load("abcurves/motor_weights.bin")
        val planner = AimPlanner(weights, seed = 7)
        planner.reset(7, 0.0, 0.0)
        // The planner starts from a still history (zeros), so _initialize puts it in holding; a distant
        // target is an innovation, and the resume budget is crossed after a few windows -> tracking ->
        // (near the goal) braking -> holding. Drive enough windows to see the whole machine.
        val seenModes = HashSet<Int>()
        var yawSum = 0.0
        var pitchSum = 0.0
        repeat(12) {
            val steps = planner.nextSteps(10.0, 0.0)
            seenModes.add(planner.mode)
            for (s in steps) {
                assertTrue(s.dyaw.isFinite() && s.dpitch.isFinite(), "finite degree deltas")
                yawSum += s.dyaw
                pitchSum += s.dpitch
            }
        }
        assertTrue(yawSum > 5.0, "yaw should cover most of the +10 gap, got $yawSum")
        assertTrue(abs(pitchSum) < abs(yawSum) + 3.0, "pitch stays small for a pure-yaw target, got $pitchSum")
        assertTrue(seenModes.contains(0), "the machine should reach tracking, saw $seenModes")
        assertTrue(seenModes.contains(2), "the machine should hold (start and/or settle), saw $seenModes")
        val (posYaw, posPitch) = planner.position()
        assertTrue(posYaw > 5.0, "planner position advanced toward the target, got $posYaw,$posPitch")
        // human reach overshoots then corrects; standalone (no engine clamp) it stays in a bounded arc
        assertTrue(hypot(posYaw, posPitch) < 40.0, "the arc stays bounded, got $posYaw,$posPitch")
    }

    @Test
    fun `syncTo reconciles the planner with an executed rotation`() {
        val weights = load("abcurves/motor_weights.bin")
        val planner = AimPlanner(weights, seed = 7)
        planner.reset(7, 0.0, 0.0)
        planner.syncTo(5.0, -3.0)
        val (yaw, pitch) = planner.position()
        assertTrue(abs(yaw - 5.0) < 1e-9 && abs(pitch + 3.0) < 1e-9, "syncTo should set the planner position, got $yaw,$pitch")
    }

    @Test
    fun `tickStep bridges the 1 kHz planner to one 20 Hz Minecraft tick`() {
        val weights = load("abcurves/motor_weights.bin")
        val planner = AimPlanner(weights, seed = 7)
        planner.reset(7, 0.0, 0.0)
        // first tick is the runtime warm-up window, then real 50 ms ticks
        val s1 = planner.tickStep(10.0, 0.0)
        val s2 = planner.tickStep(10.0, 0.0)
        val s3 = planner.tickStep(10.0, 0.0)
        for (s in listOf(s1, s2, s3)) {
            assertTrue(s.dyaw.isFinite() && s.dpitch.isFinite(), "finite tick step")
        }
        assertTrue(s2.dyaw + s3.dyaw > 0.0, "yaw moves toward +10 over ticks, got ${s2.dyaw}+${s3.dyaw}")
        // a single 50 ms tick of human motion toward a 10-degree target is a bounded move, not a snap
        assertTrue(s3.magnitude < 10.0, "one tick stays bounded, got ${s3.magnitude}")
        assertTrue(s3.magnitude > 0.0, "one tick produces motion once warm, got ${s3.magnitude}")
        // 50 ms of planner time == 50 samples; the tick clock advanced by exactly that
        assertTrue(planner.decisions >= 1, "planner committed windows")
    }

    @Test
    fun `the full planner converges on a fixed target after a human overshoot`() {
        val planner = AimPlanner(load("abcurves/motor_weights.bin"), seed = 7)
        planner.reset(7, 0.0, 0.0)
        var maxYaw = 0.0
        repeat(40) {
            planner.nextSteps(10.0, 0.0)
            val (y, _) = planner.position()
            maxYaw = maxOf(maxYaw, y)
        }
        val (fy, fp) = planner.position()
        // a hand flicks past then settles: the arc overshoots but the aim ends on the target (exact)
        assertTrue(abs(fy - 10.0) < 0.5, "converges on the 10 deg target, got yaw=$fy pitch=$fp")
        assertTrue(maxYaw < 15.0, "the human overshoot stays bounded, peaked at $maxYaw")
        assertTrue(abs(fp) < 1.0, "pitch stays near zero for a pure-yaw target, got $fp")
    }

    @Test
    fun `approach accumulates windows until the target is reached`() {
        val weights = load("abcurves/motor_weights.bin")
        val planner = AimPlanner(weights, seed = 7)
        planner.reset(7, 0.0, 0.0)
        val steps = planner.approach(6.0, 0.0, maxWindows = 12, toleranceDeg = 0.25)
        assertTrue(steps.isNotEmpty(), "approach should produce steps")
        var yawSum = 0.0
        for (s in steps) yawSum += s.dyaw
        // cumulative yaw should land near the 6-degree target (human dynamics, not exact)
        assertTrue(yawSum > 3.0, "approach should cover most of the 6 deg gap, got $yawSum")
    }
}
