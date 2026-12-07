package com.liquidaddon.modules.bowduel

import com.liquidaddon.aiming.IrregularClock

/**
 * The arithmetic of `BowDuelAI`, kept out of the module so that it can be tested.
 *
 * Three decisions of the bot are pure — how long the bow is drawn, when the arrow is allowed to
 * leave, and which way the bot walks — and none of them needs Minecraft to be answered. They live
 * here, and `BowDuelPlanTest` runs them: the CI build executes `./gradlew build`, so a wrong
 * boundary in one of these is caught before the jar exists rather than in a duel.
 *
 * Everything that *does* need the game — the ballistic solution, the rotation, the hotbar, the
 * key — stays in the module.
 */

/**
 * How long the bow is drawn, and what that means for the shot.
 *
 * The whole difficulty of aiming a bow is that the aim is not one number: vanilla's arrow leaves at
 * a speed that depends on how long the bow has been pulled (`BowItem.getPowerForTime`, capped at
 * [FULL_POWER_TICKS] ticks), and the base's `TrajectoryInfo.bowWithUsageDuration(ticks)` turns that
 * into the gravity-and-velocity pair the ballistic solvers work on. So the solution for the shot
 * changes **while the bow is being drawn**: solved for the charge of this tick, the aim would chase
 * a moving goal for the whole draw and would still be wrong on the tick the arrow leaves.
 *
 * The rule here is the one that makes it converge:
 *
 *  - [plannedCharge] is drawn **once per engagement**, and it is the charge the arrow will leave
 *    at. The aim therefore travels towards a goal that is fixed for the whole draw;
 *  - [chargeForBallistics] takes the *greater* of that plan and the charge actually reached, so if
 *    the release is late — the aim had not converged, the target stepped behind a corner — the
 *    solution is recomputed for the charge the arrow will really have, not the one that was hoped
 *    for. Aiming at a plan that vanilla is no longer following is how a bot shoots where it meant to
 *    and misses anyway.
 *
 * Past [FULL_POWER_TICKS] the power is capped by the game itself, so the goal freezes at exactly
 * `TrajectoryInfo.BOW_FULL_PULL` and stays exact however long the draw goes on.
 */
internal object ChargeRule {

    /**
     * Where vanilla caps the bow's power (`BowItem.getPowerForTime`). Past this tick the arrow is
     * not faster, which is why a jitter that crosses it changes *when* the shot leaves without
     * changing *where* it goes.
     */
    const val FULL_POWER_TICKS = 20

    /**
     * The shortest draw worth solving for. The base's `bowWithUsageDuration` answers `null` below a
     * power of 0.1, and a plan under that would ask for a trajectory that does not exist.
     */
    const val MIN_USEFUL_TICKS = 3

    /** Ceiling of a plan. Holding the bow longer buys no power past [FULL_POWER_TICKS]. */
    const val MAX_PLANNED_TICKS = 60

    /**
     * The charge this engagement will release at, drawn once.
     *
     * [gaussian] is a standard normal sample, so [jitter] reads as standard deviations and the tick
     * the arrow leaves on varies from shot to shot: no two draws of a session have the same length,
     * which is the difference between a player who releases when the shot is ready and a timer that
     * fires on tick twenty every time. `jitter <= 0` means no spread at all.
     */
    fun plannedCharge(base: Int, jitter: Int, gaussian: Double): Int {
        val wanted = if (jitter <= 0) base else base + Math.round(gaussian * jitter).toInt()
        return wanted.coerceIn(MIN_USEFUL_TICKS, MAX_PLANNED_TICKS)
    }

    /**
     * The charge the ballistics are solved for: the plan, or the charge already reached if the
     * release has been held past it. Never the smaller of the two — see [ChargeRule].
     */
    fun chargeForBallistics(planned: Int, ticksUsingItem: Int): Int = maxOf(planned, ticksUsingItem)

    /** Whether the bow has been drawn as long as the plan asked for. */
    fun isCharged(ticksUsingItem: Int, planned: Int): Boolean = ticksUsingItem >= planned
}

/** Why an arrow that could have been shot was not, in the order the gate asks. */
internal enum class Hold {
    /** Nobody to shoot at. */
    NO_TARGET,

    /** `AutoDodge` is moving us out of an arrow's way; see [ReleaseRule.hold]. */
    DODGING,

    /** The target is outside the engagement range. */
    OUT_OF_RANGE,

    /** No line of sight. */
    NO_LINE,

    /** The ballistic solver found no angle that reaches the target. */
    NO_SOLUTION,

    /** The bow is not drawn to the planned charge yet. */
    NOT_CHARGED,

    /** Too soon after the previous shot. */
    COOLDOWN,

    /** The rotation the **server** has is not on the solution yet. */
    AIM_OFF
}

/**
 * When the arrow is allowed to leave.
 *
 * The order of the questions is part of the design: the cheap and absolute ones first (is there a
 * target, are we being moved by a dodge), then the ones about the shot (range, line, does a solution
 * exist), then the ones about timing — and [Hold.AIM_OFF] last of all, because it is the gate that
 * decides the *moment* once everything else is already true. A `Debug` line reading `AIM_OFF` says
 * something precise: the bot is charged, has a solution and is only waiting for its own aim.
 *
 * **Why the dodge outranks the aim.** `ModuleAutoDodge` and this bot both write
 * `MovementInputEvent`, and a bow inherits the shooter's velocity
 * (`TrajectoryInfo.BOW_FULL_PULL.copiesPlayerVelocity`). An arrow released during a dodge leaves at
 * whatever speed the evasion gave us, which is not the speed the solution was computed for — so the
 * bot yields the movement *and* holds the shot instead of firing an answer to a question that has
 * changed.
 */
internal object ReleaseRule {

    /** The reason not to shoot, or `null` when the arrow may leave. */
    fun hold(
        hasTarget: Boolean,
        dodging: Boolean,
        inRange: Boolean,
        hasLine: Boolean,
        hasSolution: Boolean,
        ticksUsingItem: Int,
        plannedCharge: Int,
        sinceLastShotMs: Long,
        minBetweenShotsMs: Long,
        aimDeltaDeg: Float,
        aimThresholdDeg: Float,
    ): Hold? = when {
        !hasTarget -> Hold.NO_TARGET
        dodging -> Hold.DODGING
        !inRange -> Hold.OUT_OF_RANGE
        !hasLine -> Hold.NO_LINE
        !hasSolution -> Hold.NO_SOLUTION
        !ChargeRule.isCharged(ticksUsingItem, plannedCharge) -> Hold.NOT_CHARGED
        sinceLastShotMs < minBetweenShotsMs -> Hold.COOLDOWN
        aimDeltaDeg > aimThresholdDeg -> Hold.AIM_OFF
        else -> null
    }
}

/**
 * Which way the bot walks.
 *
 * Two jobs, both of them deliberately not periodic:
 *
 *  - [walkInput] keeps the duel inside a band of distance. It carries **hysteresis**: the walk
 *    decided on one tick is held until the distance is clear of the edge by [slack], so a bot
 *    standing near a boundary does not alternate forward and back every tick — a stutter that is
 *    both visible and readable;
 *  - [nextFlipMs] says when the strafe direction changes, through [IrregularClock]: mostly a short
 *    beat, often a long hold, now and then an outlier. A strafe that flips on a fixed period is a
 *    sine wave with legs, and the point of strafing in a duel is that the opponent cannot average
 *    where the bot will be.
 */
internal object DuelMovement {

    /** Walk towards the target. */
    const val CLOSE_IN = 1

    /** Walk away from the target. */
    const val BACK_OFF = -1

    /** Do not walk along the line to the target; strafe only. */
    const val HOLD = 0

    /** Strafe-flip bands in ms, in [IrregularClock]'s order: beat, hold, outlier. */
    private val FLIP_BEAT = 550..1100
    private val FLIP_HOLD = 1400..2600
    private val FLIP_OUTLIER = 120..420

    /** Floor of a flip interval, so a small [tempo] cannot make the strafe vibrate. */
    private const val FLIP_FLOOR_MS = 40

    /**
     * The walk along the line to the target: [CLOSE_IN], [BACK_OFF] or [HOLD].
     *
     * [current] is what the previous tick answered, and it is what makes the band a band rather than
     * two thresholds the bot oscillates between: backing off continues until the distance is past
     * `near + slack`, closing in until it is inside `far - slack`.
     */
    fun walkInput(distance: Double, near: Double, far: Double, slack: Double, current: Int): Int {
        if (far <= near || slack < 0.0) return HOLD
        return when (current) {
            BACK_OFF -> if (distance >= near + slack) HOLD else BACK_OFF
            CLOSE_IN -> if (distance <= far - slack) HOLD else CLOSE_IN
            else -> when {
                distance < near -> BACK_OFF
                distance > far -> CLOSE_IN
                else -> HOLD
            }
        }
    }

    /**
     * When the strafe flips next, in milliseconds, for a uniform [draw] in 0..1.
     *
     * [tempo] scales the whole mixture — below one the bot changes direction more often, above one
     * it holds a line longer — and is clamped so a slider at either end stays a strafe a player
     * could produce.
     */
    fun nextFlipMs(draw: Float, tempo: Float): Int {
        val scale = tempo.coerceIn(0.25f, 4f)
        val base = IrregularClock.nextMs(draw, FLIP_BEAT, FLIP_HOLD, FLIP_OUTLIER)
        return (base * scale).toInt().coerceAtLeast(FLIP_FLOOR_MS)
    }
}
