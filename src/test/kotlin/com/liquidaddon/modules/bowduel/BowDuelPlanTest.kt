package com.liquidaddon.modules.bowduel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BowDuelPlanTest {

    /** A spread of standard-normal-ish samples, deterministic: -2.0 .. 2.0 in steps of 0.1. */
    private fun sample(i: Int): Double = ((i % 41) - 20) / 10.0

    // --- ChargeRule ---------------------------------------------------------------------------

    @Test
    fun `a plan with no jitter is the base, clamped into what the solver can answer`() {
        assertEquals(20, ChargeRule.plannedCharge(20, 0, 0.0))
        assertEquals(20, ChargeRule.plannedCharge(20, 0, 3.0), "no jitter means the sample is ignored")

        // Below the charge the base can build a trajectory for, and above what the power caps at.
        assertEquals(ChargeRule.MIN_USEFUL_TICKS, ChargeRule.plannedCharge(1, 0, 0.0))
        assertEquals(ChargeRule.MAX_PLANNED_TICKS, ChargeRule.plannedCharge(500, 0, 0.0))
    }

    @Test
    fun `the jitter moves the plan both ways, so no two draws are the same length`() {
        val plans = List(4_000) { ChargeRule.plannedCharge(20, 3, sample(it)) }

        assertTrue(plans.min() < 20, "shortest draw was ${plans.min()}, never under the base")
        assertTrue(plans.max() > 20, "longest draw was ${plans.max()}, never over the base")
        assertTrue(plans.distinct().size > 3, "only ${plans.distinct()} distinct draws")
    }

    @Test
    fun `an extreme sample cannot plan a charge the trajectory solver refuses`() {
        assertEquals(ChargeRule.MIN_USEFUL_TICKS, ChargeRule.plannedCharge(4, 3, -9.0))
        assertEquals(ChargeRule.MAX_PLANNED_TICKS, ChargeRule.plannedCharge(59, 3, 9.0))
    }

    @Test
    fun `a late release is solved for the charge the arrow will really have`() {
        // Early in the draw the plan rules: the goal stays fixed while the bow is pulled.
        assertEquals(20, ChargeRule.chargeForBallistics(20, 7))
        assertEquals(20, ChargeRule.chargeForBallistics(20, 0))

        // Held past the plan — the aim had not converged — the real charge rules, because that is
        // the one vanilla will use when the arrow leaves.
        assertEquals(26, ChargeRule.chargeForBallistics(20, 26))
    }

    @Test
    fun `the bow counts as charged on exactly the planned tick, not the one after`() {
        assertTrue(ChargeRule.isCharged(20, 20))
        assertTrue(ChargeRule.isCharged(21, 20))
        assertFalse(ChargeRule.isCharged(19, 20))
    }

    // --- ReleaseRule --------------------------------------------------------------------------

    /** A shot with everything in its favour; each test takes one thing away. */
    private fun hold(
        hasTarget: Boolean = true,
        dodging: Boolean = false,
        inRange: Boolean = true,
        hasLine: Boolean = true,
        hasSolution: Boolean = true,
        ticksUsingItem: Int = 20,
        plannedCharge: Int = 20,
        sinceLastShotMs: Long = 5_000,
        minBetweenShotsMs: Long = 400,
        aimDeltaDeg: Float = 0.2f,
        aimThresholdDeg: Float = 1.5f,
    ): Hold? = ReleaseRule.hold(
        hasTarget, dodging, inRange, hasLine, hasSolution,
        ticksUsingItem, plannedCharge, sinceLastShotMs, minBetweenShotsMs,
        aimDeltaDeg, aimThresholdDeg,
    )

    @Test
    fun `a shot with everything ready leaves`() {
        assertNull(hold())
    }

    @Test
    fun `every reason to hold is reachable`() {
        assertEquals(Hold.NO_TARGET, hold(hasTarget = false))
        assertEquals(Hold.DODGING, hold(dodging = true))
        assertEquals(Hold.OUT_OF_RANGE, hold(inRange = false))
        assertEquals(Hold.NO_LINE, hold(hasLine = false))
        assertEquals(Hold.NO_SOLUTION, hold(hasSolution = false))
        assertEquals(Hold.NOT_CHARGED, hold(ticksUsingItem = 12))
        assertEquals(Hold.COOLDOWN, hold(sinceLastShotMs = 100))
        assertEquals(Hold.AIM_OFF, hold(aimDeltaDeg = 9f))
    }

    @Test
    fun `no target outranks a perfect aim`() {
        assertEquals(Hold.NO_TARGET, hold(hasTarget = false, aimDeltaDeg = 0f))
    }

    @Test
    fun `a dodge holds the shot even when the aim is exactly on the solution`() {
        // Not a courtesy: the arrow inherits a velocity the solution was not computed for.
        assertEquals(Hold.DODGING, hold(dodging = true, aimDeltaDeg = 0f))
    }

    @Test
    fun `an uncharged bow is asked before the aim is`() {
        assertEquals(
            Hold.NOT_CHARGED,
            hold(ticksUsingItem = 4, plannedCharge = 20, aimDeltaDeg = 9f),
        )
    }

    @Test
    fun `the cooldown is asked before the aim, so a debug line names one thing`() {
        assertEquals(Hold.COOLDOWN, hold(sinceLastShotMs = 100, aimDeltaDeg = 9f))
    }

    @Test
    fun `the aim threshold is inclusive - on the threshold the arrow leaves`() {
        assertNull(hold(aimDeltaDeg = 1.5f, aimThresholdDeg = 1.5f))
        assertEquals(Hold.AIM_OFF, hold(aimDeltaDeg = 1.51f, aimThresholdDeg = 1.5f))
    }

    @Test
    fun `the cooldown boundary is inclusive the same way`() {
        assertNull(hold(sinceLastShotMs = 400, minBetweenShotsMs = 400))
        assertEquals(Hold.COOLDOWN, hold(sinceLastShotMs = 399, minBetweenShotsMs = 400))
    }

    // --- DuelMovement -------------------------------------------------------------------------

    @Test
    fun `inside the band the bot does not walk the line`() {
        assertEquals(DuelMovement.HOLD, DuelMovement.walkInput(12.0, 8.0, 18.0, 1.0, DuelMovement.HOLD))
        assertEquals(DuelMovement.HOLD, DuelMovement.walkInput(8.0, 8.0, 18.0, 1.0, DuelMovement.HOLD))
        assertEquals(DuelMovement.HOLD, DuelMovement.walkInput(18.0, 8.0, 18.0, 1.0, DuelMovement.HOLD))
    }

    @Test
    fun `too close it backs off, too far it closes in`() {
        assertEquals(DuelMovement.BACK_OFF, DuelMovement.walkInput(5.0, 8.0, 18.0, 1.0, DuelMovement.HOLD))
        assertEquals(DuelMovement.CLOSE_IN, DuelMovement.walkInput(25.0, 8.0, 18.0, 1.0, DuelMovement.HOLD))
    }

    @Test
    fun `the hysteresis holds a walk until the edge is clear by the slack`() {
        // Backing off from too close: at 8.5 the near edge is passed but not cleared, so it goes on.
        assertEquals(DuelMovement.BACK_OFF, DuelMovement.walkInput(8.5, 8.0, 18.0, 1.0, DuelMovement.BACK_OFF))
        assertEquals(DuelMovement.HOLD, DuelMovement.walkInput(9.0, 8.0, 18.0, 1.0, DuelMovement.BACK_OFF))

        // Closing in from too far: the same on the far edge.
        assertEquals(DuelMovement.CLOSE_IN, DuelMovement.walkInput(17.5, 8.0, 18.0, 1.0, DuelMovement.CLOSE_IN))
        assertEquals(DuelMovement.HOLD, DuelMovement.walkInput(17.0, 8.0, 18.0, 1.0, DuelMovement.CLOSE_IN))
    }

    @Test
    fun `a band that is not a band asks for nothing`() {
        assertEquals(DuelMovement.HOLD, DuelMovement.walkInput(12.0, 18.0, 8.0, 1.0, DuelMovement.BACK_OFF))
        assertEquals(DuelMovement.HOLD, DuelMovement.walkInput(12.0, 8.0, 18.0, -1.0, DuelMovement.BACK_OFF))
    }

    @Test
    fun `the strafe flip reaches all three bands, so it is a mixture and not a range`() {
        val flips = List(101) { DuelMovement.nextFlipMs(it / 100f, 1f) }

        assertTrue(flips.any { it < 550 }, "no outlier flip in $flips")
        assertTrue(flips.any { it in 550..1100 }, "no beat flip in $flips")
        assertTrue(flips.any { it > 1400 }, "no hold flip in $flips")
        assertTrue(flips.distinct().size > 20, "only ${flips.distinct().size} distinct intervals")
    }

    @Test
    fun `the tempo scales the flip and is clamped at both ends`() {
        assertEquals(850, DuelMovement.nextFlipMs(0.3f, 1f))
        assertEquals(1700, DuelMovement.nextFlipMs(0.3f, 2f), "double the tempo, double the interval")
        assertEquals(425, DuelMovement.nextFlipMs(0.3f, 0.5f))

        // Clamped: a slider at either end still produces a strafe a player could make.
        assertEquals(212, DuelMovement.nextFlipMs(0.3f, 0.01f))
        assertEquals(3400, DuelMovement.nextFlipMs(0.3f, 100f))
    }

    @Test
    fun `a short flip at a small tempo is floored, so the strafe cannot vibrate`() {
        assertEquals(120, DuelMovement.nextFlipMs(0.85f, 1f))
        assertEquals(40, DuelMovement.nextFlipMs(0.85f, 0.25f), "30 ms scaled, raised to the floor")

        val flips = List(101) { DuelMovement.nextFlipMs(it / 100f, 0.25f) }
        assertTrue(flips.all { it >= 40 }, "a flip under the floor: ${flips.min()}")
    }
}
