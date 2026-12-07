package com.liquidaddon.aiming

import net.ccbluex.liquidbounce.config.types.group.ValueGroup

/**
 * The settings of `BowDuelAI`: the aimbot's engine, tuned for a shot that is an arc.
 *
 * The engine is the same one `Aimassist` and `AimbotAI` run ([AimassistCore]) — the mouse-count
 * lattice with its carried residual, `GcdDither`, the hand on top of it (`MouseNoise`, `Overshoot`,
 * `StrengthSpread`), the per-tick pitch limit, the frame interpolation, the rotation through
 * `RotationManager`, and `MousePatternGuard` over the whole sequence. Nothing about *how* the
 * crosshair travels is written twice.
 *
 * What a bow changes is the tuning, and three of these are load-bearing rather than stylistic:
 *
 *  - **[predict] is fixed at zero.** The lead on a moving target is already inside the ballistic
 *    solution: the module calls the base's `ProjectileAngleCalculator.calculateAngleForEntity`,
 *    which extrapolates with `PositionExtrapolation.getBestForEntity` and answers the angle that
 *    meets the target *where it will be*. Letting the engine add its own lead on top would count
 *    the same movement twice and put the arrow in front of a target that is already accounted for.
 *    This is the setting that must not be moved, which is why it is not a setting;
 *  - **[pauseOnUse] is fixed off.** The module *holds the use key* to draw the bow, so the player is
 *    using an item for the whole aim. An engine that pauses while an item is in use would stop
 *    aiming exactly during the draw, and the arrow would leave on whatever the crosshair was doing
 *    before it;
 *  - **[restBeats] is fixed off.** The rest beats are a hand that stops reconsidering for a
 *    second or two — right for a click fought over a hitbox, wrong for a target that is strafing
 *    while the bow is drawn. A bow aim that rests is a bow aim that arrives late.
 *
 * The whole "what to aim at" half of [AimSettings] is fixed too, because the module replaces the
 * scan with `forcedTarget`: [AimassistCore.findTarget] returns the provider's answer immediately, so
 * the cone, the reach, the priority, the lock and the wall filter are never consulted. They are set
 * permissively so that no residual gate can drop a target the module has already chosen — the
 * module does its own range, its own line of sight and its own nearest-target pick, and it re-picks
 * every tick.
 */
internal class BowDuelValues(group: ValueGroup) : AimSettings {

    // --- what to aim at: replaced by the module, see the doc above ----------------------------

    /** An arrow reaches far past a sword; permissive so no gate can cut a shot the module solved. */
    override val range get() = 64f

    /** The module picks the target, so the cone must not be able to veto it. */
    override val fov get() = 360f

    override val priority get() = Priority.DISTANCE
    override val throughWalls get() = true
    override val antiBot get() = false
    override val minHealth get() = 0

    /** Nearest, re-evaluated every tick: the module does not want the engine holding an old pick. */
    override val lockTarget get() = false
    override val switchDelay get() = 0

    // --- how the crosshair travels ------------------------------------------------------------

    /**
     * `ABCurves` rather than the trained model: a bow aim is a smooth convergence over the whole
     * draw, not a flick, and the curve is what produces one. `Engine = AI` remains available — the
     * settings below it are exposed for that — but a model fitted on close combat turns is not the
     * shape a one-second draw wants.
     */
    override val engine by group.enumChoice("Engine", Engine.ABCURVES)

    /**
     * Hard cap of one tick. It has to be enough to cross a wide angle inside the draw: at 25°/tick
     * a target that appears 90° away is inside the solution in four ticks, and a draw is twenty.
     */
    override val maxSpeed by group.float("AimSpeed", 25f, 1f..180f, "°/tick")

    /** Share of the remaining angle per tick. 100 = the curve is allowed to arrive. */
    override val strength by group.float("Strength", 100f, 10f..100f, "%")

    override val smoothing by group.enumChoice("Smoothing", Smoothing.LINEAR)

    /**
     * On: the curve may take the whole step it asks for. A draw is a deadline — the arrow leaves on
     * the planned tick whether the aim has arrived or not — so the aim is not given the leisurely
     * authority curve of a fight that has no end.
     */
    override val abcurvesFullAuthority by group.boolean("ABCurvesFullAuthority", true)

    override val aiModel by group.enumChoice("AIModel", AiModel.MODEL_19KC8KP)
    override val aiInputPoint by group.enumChoice("AIInputPoint", AiInputPoint.EYES)
    override val aiHand by group.enumChoice("AIHand", AiHandMode.ON)

    /** The model's own scale, for the tick `Engine = AI` is switched to. */
    override val aiYawMultiplier get() = 1f
    override val aiPitchMultiplier get() = 1f
    override val aiCorrection by group.float("AICorrection", 35f, 0f..100f, "%")

    /** The model's answer is taken whole: there is no fraction of a solution that is better. */
    override val aiStrength get() = 100f

    /**
     * All of it: an arc is mostly a pitch, and a pitch that is damped is an arrow that lands short.
     * The vertical axis is the one a bow lives on.
     */
    override val pitchAssist by group.float("PitchAssist", 100f, 0f..100f, "%")

    /** There is no hitbox to pick a point on: the goal is a rotation, not a spot on a body. */
    override val aimPoint get() = AimPoint.CLOSEST

    /** Fixed at zero — the ballistic solution already leads. See the class doc. */
    override val predict get() = 0f
    override val predictSize get() = 0

    // --- how the rotation reaches the server --------------------------------------------------

    /**
     * Off: the bot looks where it shoots. A duel played with the camera is a duel whose movement,
     * strafe and shot all agree with the rotation the server has, and there is nothing to correct.
     * `Silent` is offered for a player who wants to keep the view, at the cost of a strafe that no
     * longer points where the arrow goes.
     */
    override val silent by group.boolean("Silent", false)

    /** Nothing to fix while `Silent` is off: the camera and the server rotation are the same look. */
    override val moveFix by group.enumChoice("MoveFix", MoveFix.OFF)

    override val frameInterpolation by group.boolean("FrameInterpolation", true)

    /** Whole mouse counts, with the residual carried: every delta is one a mouse could produce. */
    override val gcdFix by group.boolean("GcdFix", true)
    override val gcdDither by group.boolean("GcdDither", true)

    /** The hand on top of the lattice, exactly as in the two aiming modules. */
    override val mouseNoise by group.int("MouseNoise", 1, 0..4, "counts")
    override val overshoot by group.int("Overshoot", 8, 0..30, "%")
    override val strengthSpread by group.int("StrengthSpread", 15, 0..50, "%")

    /** Always on: a one-second convergence is exactly the sequence a pattern check reads. */
    override val patternGuard get() = true

    /** A trace of noise in degrees, on top of the counts. */
    override val jitterYaw get() = 0.02f
    override val jitterPitch get() = 0.02f

    /**
     * A bot has no hand on the mouse to wait for, and a draw that waits for one never releases.
     */
    override val handOnly get() = false
    override val handThreshold get() = 0f
    override val handFade get() = 0

    /**
     * Noticing an opponent is not instant: a short reaction on the *switch* to a target, so the
     * first tick of each engagement is not the tick the aim is already perfect. Small enough to
     * cost nothing inside a twenty-tick draw.
     */
    override val reactionDelay by group.int("ReactionDelay", 40, 0..500, "ms")
    override val reactionRandom by group.int("ReactionRandom", 30, 0..300, "ms")

    override val fadeIn get() = 0

    /** No idling: the aim is tracking for the whole draw, and an idle tick is a lost one. */
    override val idleChance get() = 0

    // --- fixed: this is a bot, not an assist --------------------------------------------------

    /** It rotates; it never only damps a cursor that is already moving. */
    override val mode get() = Mode.ASSIST

    /** The module names the target, so the engine must not wait for the crosshair to agree. */
    override val autoAim get() = true

    override val onlyOnCrosshair get() = false
    override val turnCheck get() = false
    override val friction get() = 0f

    /** Converge and stay there: a hair of slack, so it stops instead of humming. */
    override val deadZone get() = 0.02f

    /** The target is strafing while the bow is drawn; a resting hand arrives late. See class doc. */
    override val restBeats get() = false

    /** The module releases the shot itself; the engine has no click to hold. */
    override val attackSync get() = false

    override val pauseOnInventory get() = true

    /** Off, and it must stay off: the module is using an item for the whole aim. See class doc. */
    override val pauseOnUse get() = false

    /** The module has its own `ChatLog` and `Debug`. */
    override val chatLog get() = false
    override val debug get() = false

    /** No presets: the sliders above are the whole configuration. */
    override val presetName get() = ""
}
