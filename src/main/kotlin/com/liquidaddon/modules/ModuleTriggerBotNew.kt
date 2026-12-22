package com.liquidaddon.modules

import com.liquidaddon.Categories
import com.liquidaddon.modules.triggerbot.ReactionDelay
import net.ccbluex.liquidbounce.event.events.GameTickEvent
import net.ccbluex.liquidbounce.event.handler
import net.ccbluex.liquidbounce.features.module.ClientModule
import net.ccbluex.liquidbounce.utils.aiming.data.Rotation
import net.ccbluex.liquidbounce.utils.clicking.Clicker
import net.ccbluex.liquidbounce.utils.client.mc
import net.ccbluex.liquidbounce.utils.combat.shouldBeAttacked
import net.ccbluex.liquidbounce.utils.raytracing.findEntityInCrosshair
import net.ccbluex.liquidbounce.utils.raytracing.hasLineOfSight
import net.minecraft.client.KeyMapping
import net.minecraft.client.player.LocalPlayer
import net.minecraft.util.Util
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.phys.EntityHitResult
import kotlin.random.Random

/**
 * TriggerBot — the plain triggerbot: an enemy under the crosshair gets **the attack key pressed**,
 * after a random reaction delay drawn once per encounter.
 *
 * This is the small sibling of [ModuleTriggerBotPlus]. The Plus fires *before* the enemy is inside
 * your attack range: it owns an early-trigger cushion, a movement prediction, a server-side reach
 * model and a desync compensation. None of that is here. This module does exactly what a triggerbot
 * is — it ray-traces the crosshair, and when the ray lands on an attackable enemy it clicks — and
 * the one thing it adds is the delay, because a click on the very tick the crosshair arrives is the
 * single most machine-like thing a triggerbot does.
 *
 * **The click is a key press, not a packet.** [clicker] is built with `simulateAttackKeyDown`, and the
 * click queues `KeyMapping.click(mc.options.keyAttack.key)` — the two together are exactly how the
 * base `AutoClicker` delivers its attack, so the press goes in through the game's own input and
 * **Minecraft performs the attack**: the swing, the item cooldown, criticals, sweep, the sprint
 * reset, and `MultiPlayerGameMode.attack`. Nothing here sends an attack packet or calls
 * `attackEntity`. That also means nothing here decides *how* the hit looks, which is why this module
 * has no `Swing` and no `KeepSprint` setting: those belong to vanilla and to the base `KeepSprint`
 * now. Other modules still see the hit — `AttackEntityEvent` is fired by a mixin at the head of
 * `MultiPlayerGameMode.attack`, so a key press produces it just like a direct attack does.
 *
 * **Which is why the press is gated twice.** A queued key press is resolved by vanilla against *its*
 * hit result, not against the target this module chose, and `Minecraft.startAttack` attacks whatever
 * it finds there. So the press is only queued when `mc.hitResult` is the very enemy the module
 * picked: on a **block** the same click would become `START_DESTROY_BLOCK` — digging at click rate,
 * which is what a nuker check counts; on **another entity** it would attack that one, and vanilla
 * picks boats, minecarts and armour stands as readily as players; on **air** it is a whiff that
 * spends the miss cooldown for nothing. Two rays have to agree before the key moves: this module's,
 * which decides *who* to react to and at what honest distance, and vanilla's, which decides what a
 * press actually hits. The intersection is also what keeps vanilla's inflated pick box from reaching
 * a little farther than the server accepts.
 *
 * For the same reason there is no `ThroughWalls` setting. A key press cannot go through a wall —
 * vanilla will not attack what its own ray did not find — so line of sight is not a preference here,
 * it is a fact, and it is checked rather than offered.
 *
 * **The delay, and why it is in milliseconds.** [randomDelay] is a two-handle slider in ms. When an
 * encounter begins ([beginEncounter]) one value is drawn from it and the module waits that long
 * before its first press; the wait is measured against [Util.getMillis], the wall clock, not against
 * a tick counter. Two consequences worth knowing:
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
 * enemy stays under the crosshair. The delay is drawn when it opens and gates only the first press;
 * every press after that is paced by [clicker] alone, the way a hand that has already reacted keeps
 * swinging. The encounter closes when the crosshair leaves the enemy for more than
 * [ReactionDelay.LOST_GRACE] ticks (a tick or two of jitter while tracking does not count as
 * leaving), when the crosshair moves onto a *different* enemy (reacting to a new target is a new
 * reaction), or when a pause applies. Whatever closes it, the next one draws its own delay.
 *
 * **The rate** is LiquidBounce's own [Clicker] — the class the base AutoClicker and the base KillAura
 * schedulers are built on — bound to *this* module, so `Technique` (`Human` / `Constant`), `CPS`,
 * `MaxPerTick`, `MissCooldown` and the item `Cooldown` group all come from the base and are already
 * tested. `MissCooldown` matters more here than in a module that attacks directly: a press queued
 * while vanilla is still in its miss cooldown is swallowed, so the scheduler refusing to spend one is
 * what keeps the clicks that do go out from being late.
 *
 * **Naming.** The base client has no module called `TriggerBot` — it is an *alias* of its
 * `AutoClicker`, and aliases take no part in module lookup (`ModuleManager[name]` matches names
 * only) or in the module set (ordered by name), so this name is free and both entries stay separate
 * in the ClickGUI: this one under **LiquidAddon**, the base AutoClicker under **Combat**.
 *
 * Do not run this together with [ModuleTriggerBotPlus] or with the base `AutoClicker`: all three
 * press the same key at what is under the crosshair, and two schedulers doing it is two hits where
 * one was wanted.
 */
object ModuleTriggerBotNew : ClientModule("TriggerBot 1.21+", Categories.LIQUIDADDON) {

    // --- settings -----------------------------------------------------------------------------

    /**
     * How far the crosshair ray looks for an enemy to react to. `3.0` is vanilla's reach, and raising
     * it does **not** make hits land farther: the press is resolved by vanilla against its own hit
     * result, so a target past vanilla's reach is a target the module reacts to, pays the delay for,
     * and then cannot press.
     */
    private val range by float("Range", 3.0f, 1.0f..6.0f, "blocks")

    /**
     * The reaction delay: one value is drawn from this span at the start of every encounter, in
     * milliseconds, and the first press waits that long. `0..0` disables it. The default is a
     * plausible visual-reaction window — fast enough to still win trades, wide enough that no two
     * fights open the same way.
     */
    private val randomDelay by intRange("RandomDelay", 90..240, 0..1000, "ms")

    /** Do not press while eating, drinking or pulling a bow. */
    private val pauseOnUse by boolean("PauseOnUse", true)

    /** Do not press while a screen is open. */
    private val pauseOnScreen by boolean("PauseOnScreen", true)

    /**
     * The click scheduler, reused from the base and built the way the base `AutoClicker` builds its
     * own: `simulateAttackKeyDown` makes the game see the attack key as down while the plan has
     * presses left, so vanilla runs the attack logic itself instead of this module sending one. It
     * owns the *rate* once the reaction delay has passed, and ticks itself while this module is on.
     */
    private val clicker = tree(Clicker(this, mc.options.keyAttack, simulateAttackKeyDown = true))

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

        // The reaction delay gates the first press of the encounter only. It is measured on the wall
        // clock, which can be set backwards; re-basing on that keeps the wait bounded by what was
        // drawn, instead of making the module wait for the clock to catch back up.
        val nowMs = Util.getMillis()
        encounterStartedAtMs = ReactionDelay.rebasedStart(encounterStartedAtMs, nowMs)
        if (!ReactionDelay.hasReacted(encounterStartedAtMs, reactionDelayMs, nowMs)) return

        if (!clicker.isClickTick) return

        val target = currentTarget ?: return
        // Vanilla resolves the press against its own hit result, so the key is only queued when that
        // result IS the enemy this module chose. On a block the same press would start digging it, on
        // another entity it would attack that one, and on air it is a whiff that spends the miss
        // cooldown. See the class KDoc.
        if ((mc.hitResult as? EntityHitResult)?.entity !== target) return

        clicker.click {
            KeyMapping.click(mc.options.keyAttack.key)
            true
        }
    }

    /**
     * The enemy under the crosshair, or `null`. The module's own ray at its own [range] — the game's
     * `hitResult` alone would do for choosing *who* to react to, but owning the ray keeps the
     * distance this module reacts at independent of whatever else has rewritten the vanilla one
     * (`Hitbox`, `Reach`), and vanilla's pick inflates the hitbox a little past what the server
     * accepts. The press itself is still gated on the two agreeing (see [tick]).
     *
     * Line of sight is required outright: a key press cannot reach an enemy behind a wall, so
     * tracking one would only spend a reaction delay on a target that can never be pressed.
     */
    private fun findTarget(me: LocalPlayer): LivingEntity? {
        val hit = findEntityInCrosshair(range.toDouble(), Rotation(me.yRot, me.xRot)) { entity ->
            entity is LivingEntity && entity.shouldBeAttacked()
        } ?: return null

        val target = hit.entity as? LivingEntity ?: return null
        if (!hasLineOfSight(me.eyePosition, target.boundingBox.center, me)) return null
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
        // Mining is a different job: a press while a block is breaking is answered by vanilla as
        // another dig action, not as an attack.
        if (interaction.isDestroying) return false
        return true
    }
}
