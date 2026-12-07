package com.liquidaddon.modules

import com.liquidaddon.Categories
import com.liquidaddon.modules.triggerbot.ReactionDelay
import net.ccbluex.liquidbounce.event.events.GameTickEvent
import net.ccbluex.liquidbounce.event.handler
import net.ccbluex.liquidbounce.features.module.ClientModule
import net.ccbluex.liquidbounce.utils.aiming.data.Rotation
import net.ccbluex.liquidbounce.utils.block.SwingMode
import net.ccbluex.liquidbounce.utils.clicking.Clicker
import net.ccbluex.liquidbounce.utils.clicking.ItemCooldown
import net.ccbluex.liquidbounce.utils.client.mc
import net.ccbluex.liquidbounce.utils.combat.attackEntity
import net.ccbluex.liquidbounce.utils.combat.shouldBeAttacked
import net.ccbluex.liquidbounce.utils.raytracing.findEntityInCrosshair
import net.ccbluex.liquidbounce.utils.raytracing.hasLineOfSight
import net.minecraft.client.player.LocalPlayer
import net.minecraft.util.Util
import net.minecraft.world.entity.LivingEntity
import kotlin.random.Random

/**
 * TriggerBot — the plain triggerbot: an enemy under the crosshair gets hit, after a **random
 * reaction delay drawn once per encounter**.
 *
 * This is the small sibling of [ModuleTriggerBotPlus]. The Plus fires *before* the enemy is inside
 * your attack range: it owns an early-trigger cushion, a movement prediction, a server-side reach
 * model and a desync compensation. None of that is here. This module does exactly what a triggerbot
 * is — it ray-traces the crosshair, and when the ray lands on an attackable enemy it attacks — and
 * the one thing it adds is the delay, because a click on the very tick the crosshair arrives is the
 * single most machine-like thing a triggerbot does.
 *
 * **The delay, and why it is in milliseconds.** [randomDelay] is a two-handle slider in ms. When an
 * encounter begins ([beginEncounter]) one value is drawn from it and the module waits that long
 * before its first attack; the wait is measured against [Util.getMillis], the wall clock, not
 * against a tick counter. Two consequences worth knowing:
 *
 *  - a click can still only *land* on a tick boundary — Minecraft has no sub-tick input — so what
 *    the milliseconds buy is not a finer click, it is a finer **distribution**: because an encounter
 *    starts somewhere inside a tick, the same nominal delay falls on a different tick depending on
 *    that phase, and two encounters drawn 20 ms apart can end up a whole tick apart or on the same
 *    tick. A delay expressed in ticks cannot do that: it is the same wait every time;
 *  - the delay survives lag honestly. Under a stall the wall clock keeps running, so a 200 ms
 *    reaction stays a 200 ms reaction instead of turning into however many ticks the stall lasted.
 *
 * With `0..0` the module is an instant triggerbot and the delay is out of the way entirely.
 *
 * **One delay per encounter, not per click.** An encounter is a stretch of ticks in which the same
 * enemy stays under the crosshair. The delay is drawn when it opens and gates only the first attack;
 * every attack after that is paced by [clicker] alone, the way a hand that has already reacted keeps
 * swinging. The encounter closes when the crosshair leaves the enemy for more than [ReactionDelay.LOST_GRACE]
 * ticks (a tick or two of jitter while tracking does not count as leaving), when the crosshair moves
 * onto a *different* enemy (reacting to a new target is a new reaction), or when a pause applies.
 * Whatever closes it, the next one draws its own delay.
 *
 * **The click rate** is LiquidBounce's own [Clicker] — the class the base AutoClicker and the base
 * KillAura schedulers are built on — bound to *this* module, so `Technique` (`Human` / `Constant`),
 * `CPS`, `MaxPerTick`, `MissCooldown` and the item `Cooldown` group all come from the base and are
 * already tested. The attack itself is the base `attackEntity`, which fires the
 * [net.ccbluex.liquidbounce.event.events.AttackEntityEvent] other modules listen to.
 *
 * **Naming.** The base client has no module called `TriggerBot` — it is an *alias* of its
 * `AutoClicker`, and aliases take no part in module lookup (`ModuleManager[name]` matches names
 * only) or in the module set (ordered by name), so this name is free and both entries stay separate
 * in the ClickGUI: this one under **LiquidAddon**, the base AutoClicker under **Combat**.
 *
 * Do not run this together with [ModuleTriggerBotPlus] or with the base `AutoClicker`: all three
 * attack what is under the crosshair, and two schedulers clicking the same target is two hits where
 * one was wanted.
 */
object ModuleTriggerBot : ClientModule("TriggerBot", Categories.LIQUIDADDON) {

    // --- settings -----------------------------------------------------------------------------

    /** How far the crosshair ray sees, and therefore how far a hit is made. `3.0` is vanilla. */
    private val range by float("Range", 3.0f, 1.0f..6.0f, "blocks")

    /**
     * The reaction delay: one value is drawn from this span at the start of every encounter, in
     * milliseconds, and the first attack waits that long. `0..0` disables it. The default is a
     * plausible visual-reaction window — fast enough to still win trades, wide enough that no two
     * fights open the same way.
     */
    private val randomDelay by intRange("RandomDelay", 90..240, 0..1000, "ms")

    /** Attack enemies you cannot actually see, through blocks. Off by default: it flags for reach. */
    private val throughWalls by boolean("ThroughWalls", false)

    /** How the attack is swung. */
    private val swing by enumChoice("Swing", SwingMode.DO_NOT_HIDE)

    /** Keep the sprint on the hit instead of letting Minecraft reset it. */
    private val keepSprint by boolean("KeepSprint", false)

    /** Do not fire while eating, drinking or pulling a bow. */
    private val pauseOnUse by boolean("PauseOnUse", true)

    /** Do not fire while a screen is open. */
    private val pauseOnScreen by boolean("PauseOnScreen", true)

    /**
     * The click scheduler, reused from the base: it owns the *rate* once the reaction delay has
     * passed, and ticks itself while this module is on.
     */
    private val clicker = tree(Clicker(this, mc.options.keyAttack, ItemCooldown()))

    // --- encounter state ----------------------------------------------------------------------

    /** The enemy of the open encounter, `null` when the crosshair is on nothing attackable. */
    private var currentTarget: LivingEntity? = null

    /** Wall-clock instant the open encounter began; the delay is measured from here. */
    private var encounterStartedAtMs = 0L

    /** The delay drawn for the open encounter, in ms. `0` when [randomDelay] is `0..0`. */
    private var reactionDelayMs = 0

    /** Ticks the crosshair has spent without an enemy, against [ReactionDelay.LOST_GRACE]. */
    private var lostTicks = 0

    /** Shows the delay drawn for the encounter in progress, so the randomness is visible in the HUD. */
    override val tag: String
        get() = if (currentTarget != null && reactionDelayMs > 0) "~${reactionDelayMs}ms" else ""

    override fun onEnabled() = resetEncounter()

    override fun onDisabled() = resetEncounter()

    @Suppress("unused")
    private val tickHandler = handler<GameTickEvent> { tick() }

    // --- one tick -----------------------------------------------------------------------------

    private fun tick() {
        val me = mc.player ?: return

        if (!mayFire(me)) {
            resetEncounter()
            return
        }

        val found = findTarget(me)
        if (found == null) {
            // A tick or two without a hit is jitter, not a disengage: keep the encounter, and with it
            // the delay already paid, so tracking an enemy does not cost a fresh reaction every tick.
            if (ReactionDelay.encounterOver(++lostTicks)) resetEncounter()
            return
        }
        lostTicks = 0

        // A different enemy is a new encounter: reacting to a target you just flicked onto is a
        // reaction, not the continuation of the one you already paid for.
        if (currentTarget !== found) beginEncounter(found)

        // The reaction delay gates the first attack of the encounter only. It is measured on the
        // wall clock, which can be set backwards; re-basing on that keeps the wait bounded by what
        // was drawn, instead of making the module wait for the clock to catch back up.
        val nowMs = Util.getMillis()
        encounterStartedAtMs = ReactionDelay.rebasedStart(encounterStartedAtMs, nowMs)
        if (!ReactionDelay.hasReacted(encounterStartedAtMs, reactionDelayMs, nowMs)) return

        if (!clicker.isClickTick) return

        val target = currentTarget ?: return
        clicker.click { attackEntity(target, swing, keepSprint) }
    }

    /**
     * The enemy under the crosshair, or `null`. The module's own ray at its own [range] — the game's
     * `hitResult` would do for a plain triggerbot, but owning the ray keeps the distance this module
     * triggers at independent of whatever else has rewritten the vanilla one (`Hitbox`, `Reach`).
     */
    private fun findTarget(me: LocalPlayer): LivingEntity? {
        val hit = findEntityInCrosshair(range.toDouble(), Rotation(me.yRot, me.xRot)) { entity ->
            entity is LivingEntity && entity.shouldBeAttacked()
        } ?: return null

        val target = hit.entity as? LivingEntity ?: return null
        if (!throughWalls && !hasLineOfSight(me.eyePosition, target.boundingBox.center, me)) return null
        return target
    }

    /** Opens an encounter and draws its delay — the only place [reactionDelayMs] is ever written. */
    private fun beginEncounter(target: LivingEntity) {
        currentTarget = target
        encounterStartedAtMs = Util.getMillis()
        reactionDelayMs = nextDelayMs()
    }

    /** A value from [randomDelay], uniform over the span, re-drawn on every encounter. */
    private fun nextDelayMs(): Int = ReactionDelay.draw(randomDelay, Random)

    private fun resetEncounter() {
        currentTarget = null
        encounterStartedAtMs = 0L
        reactionDelayMs = 0
        lostTicks = 0
    }

    private fun mayFire(me: LocalPlayer): Boolean {
        // In this Minecraft version the screen lives on the Gui, not on Minecraft itself.
        if (pauseOnScreen && mc.gui.screen() != null) return false
        if (pauseOnUse && me.isUsingItem) return false
        // Mining is a different job: swinging at an enemy while a block is breaking drops the dig.
        if (interaction.isDestroying) return false
        return true
    }
}
