package com.liquidaddon.aiming.abcurves

import kotlin.math.PI

/**
 * The angular bridge between Minecraft's rotation world and the ABCurves planner's common-angular-count
 * world. This is the crux of "adding the planner to Minecraft": the planner generates positions in
 * common angular counts (x right, y up, 1 count = [COMMON_RADIANS_PER_COUNT] rad), while the aim engine
 * works in degrees of yaw/pitch and snaps deltas to whole mouse counts downstream. This bridge is the
 * pure, sensitivity-independent angular conversion between the two; it does not move the aim itself.
 *
 * Conventions, matched to `AimEngine.kt` (`Rotation(yaw = yRot, pitch = xRot)`, pitch coerced to
 * ±89.5°, yaw wrapped):
 * - **yaw ↔ x**: both are right-positive, so they map directly through the count angle.
 * - **pitch ↔ y**: Minecraft pitch is *down*-positive (looking down increases pitch), the planner's y is
 *   *up*-positive, so the bridge negates: `y = -pitch / degreesPerCount`.
 *
 * Why sensitivity does not appear here: a "common angular count" is already an *angle* (a fixed number
 * of radians), not a hardware mouse count. Minecraft's mouse sensitivity (≈0.15° per hardware count at
 * sensitivity 1) maps hardware counts to angles, but the aim engine consumes *angles in degrees* and
 * applies its own mouse-count lattice (`quantizeDelta`) with the carried residual. So the bridge only
 * converts angle↔angle; the sensitivity/gain and the integer-count lattice are correctly the engine's
 * job, downstream of this bridge, and are left untouched (Range/MaxSpeed/Strength, the GCD lattice,
 * `handOnLattice` and `MousePatternGuard` are not affected by converting units).
 *
 * This is a faithful unit/convention bridge, not a port of ABCurves code: ABCurves' `CountTransform`
 * only covers the axis-aligned app-native↔common-count case and explicitly leaves the 3D camera/
 * projection mapping to the application. The mapping below is that application-side responsibility for
 * Minecraft, kept pure and unit-tested so the integration in `AimEngine` can rely on it.
 */
class AimCountBridge {

    /** Degrees of angle per ABCurves common angular count. */
    val degreesPerCount: Double = COMMON_RADIANS_PER_COUNT * (180.0 / PI)

    /** MC rotation (yaw, pitch degrees) → planner position (x right, y up) in common counts. */
    fun mcToPlanner(yawDeg: Double, pitchDeg: Double): DoubleArray =
        doubleArrayOf(yawDeg / degreesPerCount, -pitchDeg / degreesPerCount)

    /** Planner position (x, y counts) → MC rotation (yaw, pitch degrees). */
    fun plannerToMc(x: Double, y: Double): DoubleArray =
        doubleArrayOf(x * degreesPerCount, -y * degreesPerCount)

    /** A planner displacement (dx, dy counts) → an MC rotation delta (dyaw, dpitch degrees). */
    fun plannerDeltaToMcDegrees(dx: Double, dy: Double): DoubleArray =
        doubleArrayOf(dx * degreesPerCount, -dy * degreesPerCount)

    /** An MC rotation delta (dyaw, dpitch degrees) → a planner displacement (dx, dy counts). */
    fun mcDeltaToPlannerCounts(dyawDeg: Double, dpitchDeg: Double): DoubleArray =
        doubleArrayOf(dyawDeg / degreesPerCount, -dpitchDeg / degreesPerCount)

    /** Wrap a yaw delta to (-180, 180], matching Minecraft's `Mth.wrapDegrees`. */
    fun wrapDegrees(degrees: Double): Double {
        var d = degrees % 360.0
        if (d >= 180.0) d -= 360.0
        if (d < -180.0) d += 360.0
        return d
    }

    /** Clamp a pitch to Minecraft's playable range, matching the aim engine's ±89.5° guard. */
    fun clampPitch(pitchDeg: Double): Double = pitchDeg.coerceIn(-PITCH_LIMIT, PITCH_LIMIT)

    companion object {
        /** ABCurves common angular count: 1 count = this many radians (≈0.0201°). */
        const val COMMON_RADIANS_PER_COUNT = 0.0003509487083280618
        /** The aim engine clamps pitch to ±89.5° (see AimEngine.kt). */
        const val PITCH_LIMIT = 89.5
    }
}
