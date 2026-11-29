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
import net.ccbluex.liquidbounce.event.events.SprintEvent
import net.ccbluex.liquidbounce.event.handler
import net.ccbluex.liquidbounce.features.module.ClientModule
import net.ccbluex.liquidbounce.features.module.modules.combat.criticals.ModuleCriticals.CriticalsSelectionMode
import net.ccbluex.liquidbounce.features.module.modules.combat.elytratarget.ModuleElytraTarget
import net.ccbluex.liquidbounce.utils.block.SwingMode
import net.ccbluex.liquidbounce.utils.entity.squaredBoxedDistanceTo
import net.ccbluex.liquidbounce.utils.inventory.InventoryManager.isInventoryOpen
import net.ccbluex.liquidbounce.utils.inventory.isInContainerScreen
import net.ccbluex.liquidbounce.utils.kotlin.random
import net.ccbluex.liquidbounce.utils.network.sendCloseInventory
import net.ccbluex.liquidbounce.utils.render.TargetRenderer
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.Entity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import kotlin.math.pow

/**
 * KillAuraAI — a kill-aura whose aim is the ABCurves model.
 *
 * This is **not** LiquidBounce's `KillAura` copied and patched, and it cannot be: that module lives in
 * the base client, it imports objects that are `internal` to LiquidBounce (`KillAuraFailSwing`,
 * `KillAuraNotifyWhenFail`, `TargetFilter`, `LeaderFollower`) which another compilation unit cannot
 * reference at all, and every one of its helpers is a singleton constructed with the base
 * `ModuleKillAura` as its owner. What this module does instead is **reuse the base classes that are
 * public and generic** — `Clicker`, `RangeValueGroup`, `CriticalsSelectionMode` — bound to *this*
 * module, and drive them with the aim engine the Aimassist/AimbotAI already run ([AimassistCore]).
 * Disable the base `KillAura` and use this.
 *
 * **Aim.** [KillAuraAIValues]: it picks the target itself (no crosshair requirement, `Fov` 360 by
 * default) and, with `ABCurvesFullAuthority` on by default, applies the model's answer whole — the
 * engine's magnitude caps (`AIStrength`, `Overshoot`, `AiDrift`, `MaxSpeed`) lifted.
 *
 * **Attack.** Split the way the base splits it. The engine answers *who* is attackable
 * ([AimassistCore.attackableTarget]: alive, valid, inside `interactionRange`, and the rotation the
 * server has has converged on the hitbox), [canAttackNow] answers whether a hit may be made at all
 * (item, criticals, inventory), [KillAuraAIClicker] answers *when* (the base click scheduler, with
 * its human CPS spread, item cooldown and miss cooldown), and [AimassistCore.swing] swings. Waiting
 * for convergence is what makes an unlimited, overshooting model safe to attack with: during the
 * overshoot nothing is attackable, so nothing swings at air.
 *
 * **Reach.** [KillAuraAIRange] is the base `RangeValueGroup`: `interactionRange` is how far a hit
 * lands (the player's own interaction-range attribute plus the configured increase), `scanRange` how
 * far a target is seen, re-drawn every tick.
 *
 * **FailSwing.** A target that is seen but not reachable is swung at anyway ([dealWithFailSwing]),
 * the way the base KillAura does, so the fight looks like a fight from the server's side — into a
 * block, which starts digging it, or into the air, which carries the miss cooldown that limits the
 * attack rate.
 *
 * The blue circle under the current target is LiquidBounce's own [TargetRenderer] (the one KillAura
 * draws). Do not run this with [ModuleAimassist] or [ModuleAimbotAI]: all three are the same engine,
 * and letting two of them write the rotation would double it — enabling one turns the others off.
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

    // --- combat gating: the base KillAura's own conditions, ported ---------------------------

    /**
     * Criticals integration, the base KillAura's setting of the same name: `Smart` only lets a hit
     * through when it would be a critical, so the aura does not spend its clicks on hits the
     * criticals module is setting up.
     */
    private val criticals by enumChoice("Criticals", CriticalsSelectionMode.SMART)

    /** Attack while an inventory or container screen is open. */
    private val ignoreOpenInventory by boolean("IgnoreOpenInventory", false)

    /** Close the inventory on the server for the tick of the attack, instead of not attacking. */
    private val simulateInventoryClosing by boolean("SimulateInventoryClosing", false)

    /** Swing at a target that is seen but out of reach, so the fight reads as a fight. */
    private val failSwing by boolean("FailSwing", false)

    /** Extra blocks past the interaction range a fail swing still reaches, drawn from this span. */
    private val additionalRange by floatRange("AdditionalRange", 2.5f..3f, 0f..10f, "blocks")

    /** Re-drawn on every attack, the way the base re-draws it: the reach of a whiff is not constant. */
    private var currentAdditionalRange: Float = additionalRange.random()

    /**
     * Can a hit be made right now? The base KillAura's `canAttackNow`: the item has to be enabled in
     * this world's feature set and attackable at all, a critical has to be allowed when one is
     * wanted, and an open inventory blocks the attack unless it is ignored or simulated closed.
     */
    private fun canAttackNow(target: Entity? = null, itemStack: ItemStack = player.mainHandItem): Boolean {
        if (!itemStack.isItemEnabled(world.enabledFeatures())) return false
        if (player.cannotAttackWithItem(itemStack, 0)) return false

        val criticalHitAllowed = target == null || player.isFallFlying || criticals.isCriticalHit()
        if (!criticalHitAllowed) return false

        val inventoryBlocksAttack = (isInventoryOpen || isInContainerScreen) &&
                !ignoreOpenInventory && !simulateInventoryClosing
        return !inventoryBlocksAttack
    }

    /**
     * A swing at nothing, for a target that is seen but not reachable — the base KillAura's
     * `FailSwing`. Without it an aura that cannot reach simply does nothing, which reads as a client
     * that stopped fighting; with it the arm still moves, and the swing costs what a real whiff
     * costs: into a block it starts digging it, into the air it sets Minecraft's miss cooldown, which
     * is what limits the attack rate.
     */
    private fun dealWithFailSwing(seen: Entity) {
        if (!failSwing || !canAttackNow()) return

        val reach = range.interactionRange + currentAdditionalRange
        if (seen.isRemoved || seen.squaredBoxedDistanceTo(player) > reach.pow(2)) return

        // A swing is only a whiff if it does not land on something: an entity in the way means the
        // hit would connect, and a block in the way means the swing is already accounted for.
        val hitResult = mc.hitResult
        val block = (hitResult as? BlockHitResult)?.takeIf { !world.getBlockState(it.blockPos).isAir }
        if (hitResult?.type == HitResult.Type.ENTITY) return
        if (block == null && hitResult?.type != HitResult.Type.MISS) return
        if (!clicker.isClickTick) return

        clicker.click {
            if (block != null) {
                interaction.startDestroyBlock(block.blockPos, block.direction)
            } else if (interaction.hasMissTime()) {
                mc.missTime = 10
            }
            SwingMode.DO_NOT_HIDE.swing(InteractionHand.MAIN_HAND)
            true
        }
    }

    // --- handlers ----------------------------------------------------------------------------

    /** The circle under the target, exactly what KillAura and Aimassist draw. It only renders. */
    @Suppress("unused")
    private val targetRendering = tree(TargetRenderer(this) { core.target })

    /** Friction: unused here (`Friction` is fixed to 0), kept for the shared engine. */
    @Suppress("unused")
    private val mouseHandler = handler<MouseRotationEvent> { core.onMouseRotation(it) }

    /** Attack synchronisation: a click is held until the rotation the server has is on the entity. */
    @Suppress("unused")
    private val attackHandler = handler<AttackEntityEvent> { event ->
        currentAdditionalRange = additionalRange.random()
        core.onAttack(event)
    }

    /**
     * Stop sprinting while a hit is being set up, when the criticals mode wants it — sprinting resets
     * the knockback a critical would otherwise carry. The base KillAura's `shouldBlockSprinting`.
     */
    private val shouldBlockSprinting
        get() = !ModuleElytraTarget.running && criticals.shouldStopSprinting(clicker, core.target)

    @Suppress("unused")
    private val sprintHandler = handler<SprintEvent> { event ->
        if (shouldBlockSprinting && (event.source == SprintEvent.Source.MOVEMENT_TICK ||
                    event.source == SprintEvent.Source.INPUT)
        ) {
            event.sprint = false
        }
    }

    /** The tick: re-draw the scan range, aim with the model, then hit — or whiff on purpose. */
    @Suppress("unused")
    private val tickHandler = handler<GameTickEvent> {
        KillAuraAIRange.update()
        core.tick()

        val seen = core.target
        val target = core.attackableTarget(range.interactionRange)?.takeIf { canAttackNow(it) }
        if (target == null) {
            // Seen but not hittable: out of interaction range, the aim still travelling, or a gate
            // (item, criticals, inventory) says no. A fail swing keeps the fight looking like one.
            if (seen != null) dealWithFailSwing(seen)
            return@handler
        }

        if (!clicker.isClickTick) return@handler
        // The base closes the inventory on the server for the tick of the attack instead of waiting.
        if (simulateInventoryClosing && isInventoryOpen) network.sendCloseInventory()
        clicker.click { core.swing(target, values.swing) }
    }

    /** Frame interpolation: the tick's step drawn slice by slice. */
    @Suppress("unused")
    private val renderHandler = handler<GameRenderEvent> { core.onRender() }

    override val tag: String
        get() = core.targetTag

    override fun onEnabled() {
        // These modules are the same engine: letting two write the rotation would double it.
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
