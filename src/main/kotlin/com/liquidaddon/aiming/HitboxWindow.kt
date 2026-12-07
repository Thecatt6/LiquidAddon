package com.liquidaddon.aiming

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Whether an aim is *on* a hitbox, judged on the two axes Minecraft actually rotates on.
 *
 * This is the attack gate, and it is not the same question as the assist's bubble ([AimEngine]'s
 * `hitboxRadius`, which stays a single cone on purpose: the bubble asks "is the crosshair near
 * enough to deserve help", this asks "would a swing sent now land on the body"). Two differences
 * follow from asking the second question:
 *
 *  - **per axis.** One cone has to be as wide as the box's largest dimension, and an entity box is
 *    0.6 wide by 1.8 tall, so a single radius bought the yaw axis a tolerance that only the height
 *    justifies: 16.7° at three blocks, where the body itself spans ±5.7° of yaw. Separating the axes
 *    gives yaw the width and pitch the height, which is what a hit is decided by;
 *  - **over the horizontal distance.** Both of Minecraft's angles are measured against the
 *    horizontal plane — `yaw = atan2(-dx, dz)`, `pitch = atan2(-dy, horizontal)` — so a tolerance in
 *    degrees converts to a physical offset over the *horizontal* distance, not the straight-line one.
 *    Looking down at a target's feet, the straight-line distance is the short side of the triangle
 *    and would make the window narrower than the box really is.
 *
 * The horizontal half-width is not a constant either: what the view sees depends on the angle it
 * looks from — `sizeX/2` face on along Z, `sizeZ/2` face on along X, and more from a corner.
 * [radii] projects the box onto the axis perpendicular to the view, which is the box's exact support
 * in that direction rather than a bound on it. An entity box is square in plan, so a caller reading
 * a bounding box passes the same number twice; nothing here assumes it.
 *
 * Nothing here reads an entity, a rotation or a clock: it takes sizes, an angle and a distance and
 * returns a decision, so `HitboxWindowTest` can pin the numbers.
 */
internal object HitboxWindow {

    /** Below this horizontal distance the box fills the view; it also keeps the division finite. */
    const val MIN_DISTANCE = 0.1

    /** The yaw and pitch error, in degrees, that a box of this size still covers at this distance. */
    data class Radii(val yawDeg: Double, val pitchDeg: Double)

    /**
     * The angular half-extent of a box [sizeX] by [sizeZ] in plan and [height] tall, seen from
     * [horizontalDistance] away while looking along [viewYawDeg].
     *
     * Both terms of the projection are taken positive, so the sign convention of the yaw does not
     * matter — only where the view sits between the box's faces and its corner. For a square plan the
     * answer is therefore the same at `yaw`, `-yaw` and `yaw + 90`, which `HitboxWindowTest` pins.
     */
    fun radii(
        sizeX: Double,
        sizeZ: Double,
        height: Double,
        viewYawDeg: Double,
        horizontalDistance: Double,
    ): Radii {
        val distance = horizontalDistance.coerceAtLeast(MIN_DISTANCE)
        val yawRad = Math.toRadians(viewYawDeg)
        val projectedHalfWidth = (sizeX * abs(cos(yawRad)) + sizeZ * abs(sin(yawRad))) / 2.0
        return Radii(
            yawDeg = Math.toDegrees(atan2(projectedHalfWidth, distance)),
            pitchDeg = Math.toDegrees(atan2(height / 2.0, distance)),
        )
    }

    /**
     * Whether an aim that is [deltaYawDeg] off in yaw and [deltaPitchDeg] off in pitch is still on the
     * box. Each axis is judged against its own radius plus the same [marginDeg] of slack: the margin
     * covers a hitbox that moved between the tick the rotation was measured and the tick the attack
     * lands, not the width of the box, so it does not scale with distance.
     */
    fun isOn(
        deltaYawDeg: Double,
        deltaPitchDeg: Double,
        radii: Radii,
        marginDeg: Double,
    ): Boolean =
        abs(deltaYawDeg) <= radii.yawDeg + marginDeg &&
            abs(deltaPitchDeg) <= radii.pitchDeg + marginDeg
}
