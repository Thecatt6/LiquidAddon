package com.liquidaddon.aiming

import kotlin.math.atan2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins [HitboxWindow], the attack gate: the yaw window has to come from the box's *width* and the
 * pitch window from its *height*, and both have to be measured over the horizontal distance.
 *
 * The numbers below are a player — 0.6 across, 1.8 tall — which is the case the old single cone got
 * wrong: one radius had to cover the height, so it gave yaw a tolerance 2.9 times wider than the body
 * at three blocks.
 */
class HitboxWindowTest {

    private val width = 0.6
    private val height = 1.8

    /** The margin `AimEngine` now uses. */
    private val margin = 2.0

    /** A player's box is square in plan, so both horizontal sizes are the width. */
    private fun player(viewYaw: Double, distance: Double) =
        HitboxWindow.radii(width, width, height, viewYaw, distance)

    private fun deg(half: Double, distance: Double) = Math.toDegrees(atan2(half, distance))

    @Test
    fun `yaw gets the width and pitch gets the height, not one radius for both`() {
        val radii = player(viewYaw = 0.0, distance = 3.0)

        // Face on, the view sees half the width: atan2(0.3, 3).
        assertEquals(deg(0.3, 3.0), radii.yawDeg, 1e-9)
        assertEquals(5.7106, radii.yawDeg, 1e-3)

        // And half the height, which is the number the old single cone used for both axes.
        assertEquals(deg(0.9, 3.0), radii.pitchDeg, 1e-9)
        assertEquals(16.6992, radii.pitchDeg, 1e-3)

        assertTrue(radii.pitchDeg > radii.yawDeg, "a standing body is taller than it is wide")
    }

    @Test
    fun `a corner view sees a wider box than a face, and 45 degrees is the widest`() {
        val face = player(0.0, 3.0).yawDeg
        val corner = player(45.0, 3.0).yawDeg

        // Diagonally the plan projects onto both of its own axes: 0.6 * sqrt(2) / 2 = 0.42426.
        assertEquals(deg(0.4242640687, 3.0), corner, 1e-6)
        assertEquals(8.0495, corner, 1e-3)
        assertTrue(corner > face, "corner $corner should be wider than face $face")

        // Nothing between the face and the corner exceeds the corner.
        for (viewYaw in listOf(10.0, 20.0, 30.0, 40.0, 44.0)) {
            val at = player(viewYaw, 3.0).yawDeg
            assertTrue(at <= corner + 1e-12, "yaw $viewYaw gave $at > $corner")
        }
    }

    @Test
    fun `for a square plan the window repeats every 90 degrees and ignores the yaw's sign`() {
        val reference = player(30.0, 3.0).yawDeg

        for (viewYaw in listOf(-30.0, 120.0, -120.0, 210.0, 390.0)) {
            assertEquals(reference, player(viewYaw, 3.0).yawDeg, 1e-9, "view yaw $viewYaw should project like 30")
        }
    }

    @Test
    fun `a box that is not square in plan shows a different face per view angle`() {
        // Two blocks along X, half a block along Z. At yaw 0 the view runs along Z, so the axis
        // perpendicular to it is X and the box shows its long face; at yaw 90 it shows the thin one.
        fun yawAt(viewYaw: Double) = HitboxWindow.radii(2.0, 0.5, 1.0, viewYaw, 4.0).yawDeg

        assertEquals(deg(1.0, 4.0), yawAt(0.0), 1e-9)
        assertEquals(deg(0.25, 4.0), yawAt(90.0), 1e-9)
        assertTrue(yawAt(0.0) > yawAt(90.0), "the long axis should be the wider window")

        // Halfway between, both halves contribute.
        assertEquals(deg((2.0 * 0.70710678 + 0.5 * 0.70710678) / 2.0, 4.0), yawAt(45.0), 1e-6)
    }

    @Test
    fun `the window narrows with distance on both axes`() {
        val near = player(0.0, 1.0)
        val mid = player(0.0, 3.0)
        val far = player(0.0, 5.0)

        assertTrue(near.yawDeg > mid.yawDeg && mid.yawDeg > far.yawDeg)
        assertTrue(near.pitchDeg > mid.pitchDeg && mid.pitchDeg > far.pitchDeg)

        // At one block the width covers what the height covers at three: both are atan2 over 0.3/1.
        assertEquals(deg(0.3, 1.0), near.yawDeg, 1e-9)
        assertEquals(near.yawDeg, mid.pitchDeg, 1e-9)
    }

    @Test
    fun `a target at touching distance fills the view instead of dividing by zero`() {
        for (distance in listOf(0.0, 0.001, -1.0)) {
            val radii = player(0.0, distance)

            assertTrue(radii.yawDeg.isFinite(), "yaw was ${radii.yawDeg} at $distance")
            assertTrue(radii.pitchDeg.isFinite(), "pitch was ${radii.pitchDeg} at $distance")
            // Coerced to MIN_DISTANCE: atan2(0.3, 0.1) and atan2(0.9, 0.1), wide but still under 90.
            assertEquals(deg(0.3, HitboxWindow.MIN_DISTANCE), radii.yawDeg, 1e-9)
            assertEquals(deg(0.9, HitboxWindow.MIN_DISTANCE), radii.pitchDeg, 1e-9)
            assertTrue(radii.pitchDeg < 90.0, "pitch ${radii.pitchDeg} should stay a real angle")
        }
    }

    @Test
    fun `the swing the old cone allowed off to the side is now refused`() {
        val radii = player(0.0, 3.0)

        // One cone of radius atan2(0.9, 3) = 16.70 plus a 5 degree margin accepted a 15 degree yaw
        // error at three blocks -- 2.6 times the body's own half width. The box does not cover it.
        val oldConeAllowed = deg(0.9, 3.0) + 5.0
        assertTrue(15.0 <= oldConeAllowed, "the old rule really did allow this")
        assertEquals(false, HitboxWindow.isOn(15.0, 0.0, radii, margin), "15 degrees of yaw is off the body")

        // The same 15 degrees in pitch is on the body: a player is 1.8 tall.
        assertEquals(true, HitboxWindow.isOn(0.0, 15.0, radii, margin))

        // And a small yaw error still is.
        assertEquals(true, HitboxWindow.isOn(3.0, 0.0, radii, margin))
        assertEquals(true, HitboxWindow.isOn(-3.0, 0.0, radii, margin))
    }

    @Test
    fun `each axis is judged on its own, so one being right does not carry the other`() {
        val radii = player(0.0, 3.0)

        assertEquals(true, HitboxWindow.isOn(0.0, 0.0, radii, margin))
        assertEquals(false, HitboxWindow.isOn(30.0, 0.0, radii, margin), "yaw alone is enough to refuse")
        assertEquals(false, HitboxWindow.isOn(0.0, 30.0, radii, margin), "pitch alone is enough to refuse")
        assertEquals(false, HitboxWindow.isOn(30.0, 30.0, radii, margin))

        // A combined angle of 20 degrees would have passed the old cone; split over both axes with
        // yaw carrying most of it, the body does not cover it.
        assertEquals(false, HitboxWindow.isOn(14.0, 14.0, radii, margin))
    }

    @Test
    fun `the margin is slack on both axes and does not scale with distance`() {
        val radii = player(0.0, 3.0)
        val justOutside = radii.yawDeg + 1.0

        assertEquals(false, HitboxWindow.isOn(justOutside, 0.0, radii, marginDeg = 0.0))
        assertEquals(true, HitboxWindow.isOn(justOutside, 0.0, radii, marginDeg = 2.0))
        assertEquals(false, HitboxWindow.isOn(justOutside + 2.5, 0.0, radii, marginDeg = 2.0))

        // Same margin at five blocks, where the window is half as wide: the slack is still 2 degrees.
        val far = player(0.0, 5.0)
        assertEquals(true, HitboxWindow.isOn(far.yawDeg + 1.5, 0.0, far, marginDeg = 2.0))
        assertEquals(false, HitboxWindow.isOn(far.yawDeg + 2.5, 0.0, far, marginDeg = 2.0))
    }

    @Test
    fun `a flat box has no pitch window and a thin one has no yaw window`() {
        val flat = HitboxWindow.radii(2.0, 2.0, 0.0, 0.0, 4.0)
        assertEquals(deg(1.0, 4.0), flat.yawDeg, 1e-9)
        assertEquals(0.0, flat.pitchDeg, 1e-9)

        val thin = HitboxWindow.radii(0.0, 0.0, 2.0, 0.0, 4.0)
        assertEquals(0.0, thin.yawDeg, 1e-9)
        assertEquals(deg(1.0, 4.0), thin.pitchDeg, 1e-9)

        // With no window, only the margin lets a swing through.
        assertEquals(true, HitboxWindow.isOn(0.0, 1.5, flat, margin))
        assertEquals(false, HitboxWindow.isOn(0.0, 2.5, flat, margin))
    }

    @Test
    fun `the whole gate stays inside a right angle however close the target is`() {
        for (distance in listOf(0.0, 0.1, 0.5, 1.0, 3.0, 6.0, 20.0)) {
            for (viewYaw in listOf(0.0, 37.0, 45.0, 90.0, 180.0)) {
                val radii = player(viewYaw, distance)
                assertTrue(radii.yawDeg in 0.0..90.0, "yaw ${radii.yawDeg} at $distance/$viewYaw")
                assertTrue(radii.pitchDeg in 0.0..90.0, "pitch ${radii.pitchDeg} at $distance/$viewYaw")
            }
        }
    }
}
