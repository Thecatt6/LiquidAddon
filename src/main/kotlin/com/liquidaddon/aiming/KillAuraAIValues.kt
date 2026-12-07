package com.liquidaddon.aiming

import net.ccbluex.liquidbounce.config.types.group.ValueGroup
import net.ccbluex.liquidbounce.utils.block.SwingMode

/**
 * The settings of `KillAuraAI`: a kill-aura whose aim is the ABCurves model, not a curve.
 *
 * The engine is the assist's ([AimassistCore]) and the aiming settings are the aimbot's
 * ([AimbotValues]) — it picks the target itself ([autoAim]), pulls all the way to it, with no
 * reaction pause, no fade-in and no idle beat. What makes this a kill-aura and not an aimbot is the
 * attack section at the bottom: the engine swings on its own ([AimassistCore.swing]) at whatever
 * [AimassistCore.attackableTarget] says is attackable — the moment the aim has converged on it, at
 * the rate the module's click scheduler asks for.
 *
 * Two defaults differ from the aimbot, both because the whole point here is to let the model decide:
 *  - [engine] is [Engine.ABCURVES], the learned human reach, instead of the curve;
 *  - [abcurvesFullAuthority] is **on**, so the model's answer is applied whole — `AIStrength` counts
 *    as 100%, and the `Overshoot` clamp, the `AiDrift` blend and the `MaxSpeed` soft cap are lifted
 *    (see [AimSettings.abcurvesFullAuthority]). The flick overshoots and comes back on its own; the
 *    attack waits for that return ([AimassistCore.attackableTarget]), so the overshoot never swings
 *    at air. Turn it off to put the engine's magnitude caps back.
 *
 * **Who it aims at** is narrower than a kill-aura's usual defaults, on purpose: a target picked too
 * liberally is the failure that *looks* like a broken aim, because the module then rotates towards
 * somebody the player cannot see, cannot reach, or does not even have in front of them. So [fov] is
 * 180 (the half-space in front, nothing at the player's back), [throughWalls] is off (the scan skips
 * its line-of-sight filter when that is on, which means aiming at enemies behind walls), and the
 * scan reaches only a hair past the attack range — `KillAuraAIRange`'s `ScanRangeIncrease` — so the
 * module does not lock onto somebody it can never hit. [silent] is off too, so the camera goes where
 * the module is aiming and its choice of target is something the player can see rather than infer.
 *
 * [aiCorrection] is 0 (the aimbot uses 30): with the model in full authority its answer *is* the
 * step, and adding a share of the remaining angle on top would only pull it off the human reach it
 * planned. The mouse-count lattice and the physical pitch clamp still apply — they are the camera's
 * resolution, not a magnitude cap.
 *
 * [range] is not a slider here: the scan reach comes from the KillAura-style range group
 * (`KillAuraAIRange`, LiquidBounce's own `RangeValueGroup`), which is what splits "how far a target
 * is seen" from "how far a hit lands" the way the base KillAura does.
 */
internal class KillAuraAIValues(
    group: ValueGroup,
    /** How far the scan looks, drawn per tick from the KillAura-style range group. */
    private val scanRange: () -> Float,
) : AimSettings {

    // --- who to aim at -----------------------------------------------------------------------

    /**
     * The scan reach: the range group's [scanRange] — the wider interaction range plus a randomised
     * extra, re-drawn every tick. Hitting is narrower than this (the owner's `interactionRange`),
     * which is what lets a target be tracked before it can be reached.
     */
    override val range get() = scanRange()

    /**
     * Half-angle is `Fov / 2`. 180 covers the whole half-space in front of the player and nothing
     * behind them; the 360 it used to default to let the module pick a target at the player's back,
     * and rotating towards somebody behind you is what reads as "it aims where it should not".
     */
    override val fov by group.float("Fov", 180f, 10f..360f, "°")

    override val priority by group.enumChoice("Priority", Priority.FOV)

    /**
     * Off: only an enemy the player can actually see is aimed at. On, the scan's line-of-sight filter
     * is skipped entirely, so a target behind a wall, a floor or a corner is picked and aimed at like
     * any other — and since it usually cannot be hit from there, the aim moves and nothing happens.
     */
    override val throughWalls by group.boolean("ThroughWalls", false)
    override val antiBot by group.boolean("AntiBot", true)
    override val minHealth by group.int("MinHealth", 0, 0..20, "HP")
    override val lockTarget by group.boolean("LockTarget", true)
    override val switchDelay by group.int("SwitchDelay", 120, 0..2000, "ms")

    // --- how it aims -------------------------------------------------------------------------

    /**
     * Hard cap of a single tick, in degrees — but only while [abcurvesFullAuthority] is off. In full
     * authority the model's reach is applied whole and this cap is bypassed.
     */
    override val maxSpeed by group.float("AimSpeed", 20f, 1f..40f, "°")

    /** Share of the remaining angle covered per tick. 100 = it lands on the target at once. */
    override val strength by group.float("Strength", 100f, 10f..100f, "%")

    override val smoothing by group.enumChoice("Smoothing", Smoothing.BEZIER)

    /** The learned human reach (see the `abcurves` package). `Math` and `AI` are still selectable. */
    override val engine by group.enumChoice("Engine", Engine.ABCURVES)
    override val aiModel by group.enumChoice("AIModel", AiModel.MODEL_19KC8KP)
    override val aiInputPoint by group.enumChoice("AIInputPoint", AiInputPoint.EYES)
    override val aiHand by group.enumChoice("AIHand", AiHandMode.ON)

    /**
     * Full model authority, on by default: the planner's answer is applied whole, with the engine's
     * magnitude caps lifted. See [AimSettings.abcurvesFullAuthority] and the class KDoc.
     */
    override val abcurvesFullAuthority by group.boolean("ABCurvesFullAuthority", true)

    /**
     * Camera drift, in mouse counts, at which the `ABCurves B` stream rebases itself on the camera
     * instead of pulling the view back towards a plan the player has already left. Read only by
     * [Engine.ABCB]; `ABCStrength` is deliberately not exposed here, because full authority already
     * takes that plan whole (see [AimSettings.abcStrength]).
     */
    override val abcResyncCounts by group.float("ABCResync", 16f, 1f..64f, "counts")

    /** Share of the vertical correction (humans track yaw better than pitch). */
    override val pitchAssist by group.float("PitchAssist", 70f, 0f..100f, "%")

    override val aimPoint by group.enumChoice("AimPoint", AimPoint.CLOSEST)

    /** Lead the target by its own motion, in ticks. */
    override val predict by group.float("Predict", 0.15f, 0f..1f)
    override val predictSize by group.int("PredictSize", 2, 0..10, "ticks")

    // --- how the rotation reaches the server -------------------------------------------------

    /**
     * Off, so the aim is visible: the camera goes to the target, which is the only way to see whether
     * the target it chose is one you wanted. `true` leaves the camera where the player points it and
     * sends the rotation to the server alone — nothing on screen then shows what the module is doing,
     * so a wrong target looks like no aiming at all.
     */
    override val silent by group.boolean("Silent", false)
    override val moveFix by group.enumChoice("MoveFix", MoveFix.SILENT)
    override val frameInterpolation by group.boolean("FrameInterpolation", true)

    /** Snap every step to whole mouse counts and carry the residual: the deltas stay plausible. */
    override val gcdFix by group.boolean("GcdFix", true)
    override val gcdDither by group.boolean("GcdDither", false)

    /** Whole mouse counts of noise on every step, so the deltas are not a machine-like sequence. */
    override val mouseNoise by group.int("MouseNoise", 2, 0..4, "counts")

    /**
     * How often (in %) the hand lands one count past the goal — bypassed in full authority, where the
     * model's own overshoot is applied instead of this clamp.
     */
    override val overshoot by group.int("Overshoot", 8, 0..30, "%")

    /** Spread of [strength] drawn per target: the speed of the pull is not a constant. */
    override val strengthSpread by group.int("StrengthSpread", 15, 0..50, "%")

    /** The sequence check of `MousePatternGuard`: a step that would close a short cycle is nudged. */
    override val patternGuard by group.boolean("PatternGuard", true)

    /** Fixed off: this module picks the target and goes there on its own, so there is no hand to wait for. */
    override val handOnly get() = false

    /** The model's answer is taken whole. */
    override val aiStrength get() = 100f
    override val handThreshold get() = 0f
    override val handFade get() = 0

    /** A trace of noise on the step, in degrees, so the path is not a perfect curve. */
    private val jitter by group.float("Jitter", 0.03f, 0f..2f, "°")

    override val debug by group.boolean("Debug", false)

    // --- the attack: what makes this a kill-aura and not an aimbot ---------------------------

    /**
     * How the arm is shown on each attack (the same swing modes the other combat modules use).
     *
     * The *rate* is not here on purpose: it belongs to `KillAuraAIClicker`, LiquidBounce's own
     * `Clicker` — the base KillAura's scheduler, with its `Technique` (human or constant CPS spread),
     * its `CPS` range, `MaxPerTick`, the item cooldown and Minecraft's miss cooldown after a whiff.
     * The engine only answers *who* is attackable now ([AimassistCore.attackableTarget]) and swings
     * when the scheduler says so ([AimassistCore.swing]).
     */
    val swing by group.enumChoice("Swing", SwingMode.DO_NOT_HIDE)

    // --- fixed: the difference between aiming by itself and helping a hand --------------------

    /** Always the aiming mode: the module rotates, it never only damps the cursor. */
    override val mode get() = Mode.ASSIST

    /** The engine picks the target and pulls at full weight instead of waiting for the crosshair. */
    override val autoAim get() = true

    override val onlyOnCrosshair get() = false
    override val turnCheck get() = false
    override val friction get() = 0f

    /** Close enough to count as on the target; a hair of slack, so it stops instead of humming. */
    override val deadZone get() = 0.02f

    /** No reaction pause, no ramp-up, no idle beat: it starts the moment the target is picked. */
    override val reactionDelay get() = 0
    override val reactionRandom get() = 0
    override val fadeIn get() = 0
    override val idleChance get() = 0

    override val jitterYaw get() = jitter
    override val jitterPitch get() = jitter

    override val aiYawMultiplier get() = 1.5f
    override val aiPitchMultiplier get() = 1f

    /**
     * 0, not the aimbot's 30: in full authority the model's answer *is* the step, and a share of the
     * remaining angle on top would pull it off the human reach it planned (see the class KDoc).
     */
    override val aiCorrection get() = 0f

    /**
     * Always on: the module rotates a lot, so an attack sent before the rotation lands is exactly the
     * "post rotation" pattern. The click waits for the aim, then goes.
     */
    override val attackSync get() = true

    override val pauseOnInventory get() = true
    override val pauseOnUse get() = false
    override val chatLog get() = false

    /** No presets: the sliders above are the whole configuration. */
    override val presetName get() = ""
}
