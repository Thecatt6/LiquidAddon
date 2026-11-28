package com.liquidaddon.modules

import com.liquidaddon.Categories
import com.liquidaddon.aiming.AimassistCore
import com.liquidaddon.aiming.KillAuraAIValues
import net.ccbluex.liquidbounce.event.events.AttackEntityEvent
import net.ccbluex.liquidbounce.event.events.GameRenderEvent
import net.ccbluex.liquidbounce.event.events.GameTickEvent
import net.ccbluex.liquidbounce.event.events.MouseRotationEvent
import net.ccbluex.liquidbounce.event.handler
import net.ccbluex.liquidbounce.features.module.ClientModule
import net.ccbluex.liquidbounce.utils.render.TargetRenderer

/**
 * KillAuraAI — a kill-aura whose aim is the ABCurves model.
 *
 * This is **not** LiquidBounce's `KillAura` copied and patched: that module lives in the base client
 * and attacks only when *its own* rotation ray-traces onto the target, which an unlimited,
 * overshooting model step would keep missing. Instead it drives the same engine the Aimassist and
 * AimbotAI run ([AimassistCore]) — target scan, gates, the ABCurves model under `Engine = ABCurves`,
 * the mouse lattice, the silent rotation — and adds the one thing an aimbot does not do: it swings on
 * its own. Disable the base `KillAura` and use this.
 *
 * How it aims is [KillAuraAIValues]: it picks the target itself (no crosshair requirement, `Fov` 360
 * by default), pulls all the way to it, and — with `ABCurvesFullAuthority` on by default — applies the
 * model's answer whole, with the engine's magnitude caps (`AIStrength`, `Overshoot`, `AiDrift`,
 * `MaxSpeed`) lifted. The flick overshoots and comes back; the attack waits for that return.
 *
 * How it attacks is [AimassistCore.autoAttack], called every tick after the aim: the moment the
 * rotation the server has is on the target's hitbox ([AimassistCore.aimIsOn]), within `Range` and a
 * valid target, the engine swings — at most `CPS` times a second, never twice on the same tick. The
 * click is synchronised with the rotation (held until the aim is on the entity, then sent), so it
 * never lands as the attack-then-snap pattern Vulcan calls `Killaura (Post)`.
 *
 * The blue circle under the current target is LiquidBounce's own [TargetRenderer] (the one KillAura
 * draws), configured in the `TargetRendering` group.
 *
 * Do not run this with [ModuleAimassist] or [ModuleAimbotAI]: all three are the same engine, and
 * letting two of them write the rotation would double it — enabling one turns the others off.
 */
object ModuleKillAuraAI : ClientModule("KillAuraAI", Categories.LIQUIDADDON) {

    /** The kill-aura's own settings (see [KillAuraAIValues]): the aimbot's aim, plus the attack. */
    private val values = KillAuraAIValues(this)

    /** The engine the Aimassist runs, told to aim on its own through [KillAuraAIValues.autoAim]. */
    private val core = AimassistCore(this, values)

    /**
     * The circle under the target, exactly what KillAura and Aimassist draw: LiquidBounce's own
     * [TargetRenderer]. It only renders — it never touches the aim.
     */
    @Suppress("unused")
    private val targetRendering = tree(TargetRenderer(this) { core.target })

    /** Friction: unused here (`Friction` is fixed to 0), kept for the shared engine. */
    @Suppress("unused")
    private val mouseHandler = handler<MouseRotationEvent> { core.onMouseRotation(it) }

    /** Attack synchronisation: a click is held until the rotation the server has is on the entity. */
    @Suppress("unused")
    private val attackHandler = handler<AttackEntityEvent> { core.onAttack(it) }

    /** The tick: pick the target, aim at it with the model, hand the rotation out — then swing. */
    @Suppress("unused")
    private val tickHandler = handler<GameTickEvent> {
        core.tick()
        // The kill-aura part: attack the target the aim has converged on, at the configured rate.
        core.autoAttack(values.cps, values.swing)
    }

    /** Frame interpolation: the tick's step drawn slice by slice. */
    @Suppress("unused")
    private val renderHandler = handler<GameRenderEvent> { core.onRender() }

    override val tag: String
        get() = core.targetTag

    override fun onEnabled() {
        // All three are the same engine: letting two write the rotation would double it.
        if (ModuleAimassist.enabled) ModuleAimassist.enabled = false
        if (ModuleAimbotAI.enabled) ModuleAimbotAI.enabled = false
        core.onEnable()
        super.onEnabled()
    }

    override fun onDisabled() {
        core.onDisable()
        super.onDisabled()
    }
}
