package com.liquidaddon.modules

import com.liquidaddon.Categories
import com.liquidaddon.aiming.AimassistCore
import com.liquidaddon.aiming.KillAuraAIValues
import com.liquidaddon.modules.killauraai.KillAuraAIClicker
import com.liquidaddon.modules.killauraai.KillAuraAIRange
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
 * How it attacks is split the way the base KillAura splits it. The engine answers *who* is attackable
 * ([AimassistCore.attackableTarget] — the rotation the server has has converged on the hitbox, inside
 * `interactionRange`, a valid target), LiquidBounce's own click scheduler answers *when*
 * ([KillAuraAIClicker]: the base `Clicker` class bound to this module, with its human CPS spread, its
 * item cooldown and Minecraft's miss cooldown after a whiff), and the engine swings
 * ([AimassistCore.swing]). Waiting for the aim to converge is what makes an unlimited, overshooting
 * model safe to attack with — during the overshoot nothing is attackable, so nothing swings at air.
 * The click is synchronised with the rotation (held until the aim is on the entity, then sent), so it
 * never lands as the attack-then-snap pattern Vulcan calls `Killaura (Post)`.
 *
 * The reach is split too ([KillAuraAIRange], the base `RangeValueGroup`): `scanRange` is how far a
 * target is *seen* — and is what the aim engine scans with, re-drawn every tick — while
 * `interactionRange` is how far a hit actually *lands*, the player's own interaction-range attribute
 * plus the configured increase.
 *
 * The blue circle under the current target is LiquidBounce's own [TargetRenderer] (the one KillAura
 * draws), configured in the `TargetRendering` group.
 *
 * Do not run this with [ModuleAimassist] or [ModuleAimbotAI]: all three are the same engine, and
 * letting two of them write the rotation would double it — enabling one turns the others off.
 */
object ModuleKillAuraAI : ClientModule("KillAuraAI", Categories.LIQUIDADDON) {

    /**
     * The kill-aura's own settings (see [KillAuraAIValues]): the aimbot's aim, plus the attack. Its
     * scan reach is drawn per tick from [range], so "how far a target is seen" and "how far a hit
     * lands" stay split the way the base KillAura splits them.
     */
    private val values = KillAuraAIValues(this) { KillAuraAIRange.scanRange }

    /** The engine the Aimassist runs, told to aim on its own through [KillAuraAIValues.autoAim]. */
    private val core = AimassistCore(this, values)

    /**
     * The click scheduler: LiquidBounce's own `Clicker` — the class the base KillAura's scheduler is
     * built on — bound to this module. It owns the *rate* (`Technique`, `CPS`, `MaxPerTick`, the item
     * cooldown, Minecraft's miss cooldown after a whiff) and ticks itself while this module is on.
     */
    private val clicker = tree(KillAuraAIClicker)

    /** The range group: [KillAuraAIRange.interactionRange] is how far a hit lands, `scanRange` how far a target is seen. */
    private val range = tree(KillAuraAIRange)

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

    /** The tick: re-draw the scan range, aim at the target with the model, then let the scheduler swing. */
    @Suppress("unused")
    private val tickHandler = handler<GameTickEvent> {
        KillAuraAIRange.update()
        core.tick()

        // The kill-aura part. *Who* is attackable is the engine's answer — the rotation the server has
        // has converged on the hitbox, inside the interaction range, a valid target — and *when* to
        // swing is the scheduler's, so an overshooting flick simply waits for its return.
        if (!clicker.isClickTick) return@handler
        val target = core.attackableTarget(range.interactionRange) ?: return@handler
        clicker.click { core.swing(target, values.swing) }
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
