package com.liquidaddon.modules

import com.liquidaddon.Categories
import com.liquidaddon.aiming.AimassistCore
import com.liquidaddon.aiming.BowDuelValues
import com.liquidaddon.modules.bowduel.ChargeRule
import com.liquidaddon.modules.bowduel.DuelMovement
import com.liquidaddon.modules.bowduel.Hold
import com.liquidaddon.modules.bowduel.ReleaseRule
import net.ccbluex.liquidbounce.event.events.GameRenderEvent
import net.ccbluex.liquidbounce.event.events.GameTickEvent
import net.ccbluex.liquidbounce.event.events.KeybindIsPressedEvent
import net.ccbluex.liquidbounce.event.events.MovementInputEvent
import net.ccbluex.liquidbounce.event.events.MouseRotationEvent
import net.ccbluex.liquidbounce.event.events.WorldChangeEvent
import net.ccbluex.liquidbounce.event.handler
import net.ccbluex.liquidbounce.features.module.ClientModule
import net.ccbluex.liquidbounce.features.module.modules.movement.autododge.ModuleAutoDodge
import net.ccbluex.liquidbounce.utils.aiming.RotationManager
import net.ccbluex.liquidbounce.utils.aiming.data.Rotation
import net.ccbluex.liquidbounce.utils.aiming.projectiles.SituationalProjectileAngleCalculator
import net.ccbluex.liquidbounce.utils.client.SilentHotbar
import net.ccbluex.liquidbounce.utils.client.chat
import net.ccbluex.liquidbounce.utils.combat.shouldBeAttacked
import net.ccbluex.liquidbounce.utils.inventory.Slots
import net.ccbluex.liquidbounce.utils.movement.DirectionalInput
import net.ccbluex.liquidbounce.utils.raytracing.hasLineOfSight
import net.ccbluex.liquidbounce.utils.render.trajectory.TrajectoryInfo
import net.minecraft.client.player.LocalPlayer
import net.minecraft.util.Util
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.item.ArrowItem
import net.minecraft.world.item.BowItem
import java.util.Random

/**
 * BowDuelAI — a bot that fights bow duels on its own: it picks an opponent, draws, aims the arc and
 * looses, and it moves while doing it.
 *
 * ## What is reused, and from where
 *
 * Nothing here re-implements something the base already answers:
 *
 *  - the **ballistics** are the base's own solver. [TrajectoryInfo.bowWithUsageDuration] turns a
 *    charge into the gravity-and-velocity pair of the shot, and
 *    `SituationalProjectileAngleCalculator.calculateAngleForEntity` answers the rotation that meets
 *    the target *where it will be* — the lead on a moving opponent is inside that call, via
 *    `PositionExtrapolation.getBestForEntity`;
 *  - the **aim** is [AimassistCore], the engine `Aimassist` and `AimbotAI` run, handed the solution
 *    through `forcedGoal` and the opponent through `forcedTarget`. The mouse-count lattice with its
 *    carried residual, `GcdDither`, `MouseNoise`, `Overshoot`, `StrengthSpread`, the per-tick pitch
 *    limit, the frame interpolation and `MousePatternGuard` all apply to a bow shot exactly as they
 *    do to a hit. There is no second way of turning in this file;
 *  - the **shot** is vanilla's. The use key is held through [KeybindIsPressedEvent] and let go for
 *    one tick, which is how `MultiPlayerGameMode.releaseUsingItem` is reached, so the arrow leaves
 *    with vanilla's own spread, power and enchantments. Nothing here sends a packet or fast-charges
 *    the bow — the base's `AutoBowFastChargeFeature` is deliberately left alone;
 *  - the **dodge** is the base's `AutoDodge`, which is only asked, never driven (see below).
 *
 * ## The charge is the hard part, and it is solved in `ChargeRule`
 *
 * A bow's solution is not one rotation: the arrow's speed depends on how long the bow has been
 * pulled, so the angle that hits changes *while the bow is being drawn*. Solved against the charge
 * of the current tick, the aim would chase a moving goal for the whole draw and still be wrong on
 * the tick the arrow leaves.
 *
 * So the charge is planned **once per engagement** ([ChargeRule.plannedCharge], with a gaussian
 * jitter so no two draws of a session last the same number of ticks), and the ballistics are solved
 * for [ChargeRule.chargeForBallistics] — the plan, or the charge already reached if the release is
 * being held. The aim therefore travels towards a goal that stays put, and if the shot goes late the
 * solution follows the charge vanilla will really use instead of the one that was hoped for.
 *
 * ## When the arrow leaves
 *
 * [ReleaseRule.hold] answers with a reason, or with nothing when the shot may go: a target, no dodge
 * in progress, range, line of sight, a solution that exists, the planned charge reached, the pause
 * between shots elapsed, and finally the rotation the **server** has within [aimThreshold] of the
 * solution. The server rotation is the one that matters: the arrow inherits the look the packets
 * already delivered, not the look the crosshair is animating towards.
 *
 * `VerifyHit` goes one step further and asks `VerifyHitResult`, which simulates the whole flight and
 * answers `null` unless the arrow really lands in the target's box — so an arrow is not spent on an
 * angle that only looks right.
 *
 * ## When nothing happens at all
 *
 * The engine aims only while this module hands it a target: `AimassistCore.tick` lets go on the tick
 * `forcedTarget` answers `null`, and it is [findTarget] that answers. So "the bot does not aim" is
 * almost never the aim's fault, it is the pick's — and the pick has four distinct refusals, each
 * needing a different fix: nothing loaded in the world, everything discarded by `shouldBeAttacked()`
 * (which is `ModuleAntiBot`'s opinion, and on duel servers that opinion is often wrong about real
 * players — see `RequireAttackable`), everything past `Range`, everything without a line.
 *
 * `Debug` prints which one every second, on a second line next to the angle between the look the
 * **server** has and the solution. A pick that names someone and a scarto that shrinks tick after
 * tick is a bot that is aiming; a pick that names nobody is a bot that never had a target to aim at.
 *
 * ## Movement, and the one module it yields to
 *
 * The bot holds a band of distance ([DuelMovement.walkInput], with hysteresis so it does not stutter
 * on a boundary) and circles the opponent, changing direction on the irregular clock of
 * [DuelMovement.nextFlipMs] rather than on a metronome: a strafe that flips every 900 ms is a sine
 * wave with legs, and the point of strafing is that the opponent cannot average where the bot will
 * be.
 *
 * `AutoDodge` writes the same `MovementInputEvent`, so last writer wins — which is why this module
 * asks it rather than competing with it. While `AutoDodge` is running and has an arrow to get out of
 * the way of, the bot **stops writing movement and holds the shot**. Holding the shot is not
 * courtesy: `TrajectoryInfo.BOW_FULL_PULL` copies the shooter's velocity, so an arrow loosed during
 * an evasion leaves at a speed the solution was never computed for. The query is made inside the
 * movement handler itself, on the same tick `AutoDodge` makes its own decision, so the two cannot
 * disagree about who is moving.
 *
 * Note that this depends on `AutoDodge`'s defaults: `Ignore` includes `USING_ITEM`, which is what
 * lets it keep dodging while the bow is drawn.
 *
 * ## Do not run it with the base's `AutoBow`
 *
 * Both hold the use key and both ask `RotationManager` for the same tick. This module aims through
 * its own engine on purpose (that is the whole point of `forcedGoal`), so two modules solving the
 * same shot is two answers fighting over one rotation.
 */
object ModuleBowDuelAI : ClientModule("BowDuelAI", Categories.LIQUIDADDON) {

    // --- settings -----------------------------------------------------------------------------

    /**
     * How far the bot looks for an opponent. Deliberately generous, because the real ceiling is not
     * this number:
     *
     *  - past a distance that depends on the charge, **no ballistic solution exists** — the arrow
     *    drops before it gets there — and `solveFor` answers `null`, which holds the shot. A target
     *    in range but out of arc reads as `nessun angolo raggiunge il bersaglio`, not as a miss;
     *  - past the client's entity-tracking distance there is no entity to pick at all.
     *
     * So raising this does not make the bot shoot farther; it stops the bot from *ignoring* an
     * opponent it could have reached. Lowering it is what a duel at a known distance wants.
     */
    private val range by float("Range", 512f, 4f..1024f, "blocks")

    /** Require a clear line. An arrow does not go through a wall, so neither should the aim. */
    private val lineOfSight by boolean("LineOfSight", true)

    /**
     * Require the base's `shouldBeAttacked()` on the opponent: alive, not a friend, not the same
     * team, and **not a bot** — which is `ModuleAntiBot`'s opinion, and on duel and minigame servers
     * that opinion is often wrong about real players. Off means any living entity in the world is a
     * candidate, friends included, so it is a switch to reach for when `Debug` reports that every
     * entity was discarded by `shouldBeAttacked()` and the opponents are plainly people.
     */
    private val requireAttackable by boolean("RequireAttackable", true)

    /**
     * Simulate the whole flight before an arrow is spent on the angle. Costs one trajectory per
     * tick, and buys not shooting at the ground behind a target that stepped sideways.
     */
    private val verifyHit by boolean("VerifyHit", true)

    /** Ticks the bow is drawn for. `20` is where vanilla's power caps out. */
    private val charge by int("Charge", 20, ChargeRule.MIN_USEFUL_TICKS..ChargeRule.MAX_PLANNED_TICKS, "ticks")

    /** Spread around [charge], in standard deviations. `0` releases on the same tick every time. */
    private val chargeJitter by int("ChargeJitter", 3, 0..10, "ticks")

    /** How close the rotation the **server** has must be to the solution before the arrow leaves. */
    private val aimThreshold by float("AimThreshold", 1.5f, 0.1f..10f, "°")

    /** Pause between two shots. A bow is not a repeater, and a duelist is not either. */
    private val delayBetweenShots by float("DelayBetweenShots", 0.4f, 0f..5f, "s")

    /** Keep the duel inside a band of distance instead of standing where you are. */
    private val keepDistance by boolean("KeepDistance", true)
    private val nearDistance by float("NearDistance", 8f, 2f..40f, "blocks")
    private val farDistance by float("FarDistance", 18f, 4f..64f, "blocks")

    /** How far past an edge the walk goes on before it stops; the hysteresis of the band. */
    private val bandSlack by float("BandSlack", 1f, 0f..5f, "blocks")

    /** Circle the opponent while drawing and shooting. */
    private val strafe by boolean("Strafe", true)

    /** Scales the strafe-flip timings: below one the bot changes direction more often. */
    private val strafeTempo by float("StrafeTempo", 1f, 0.25f..4f, "x")

    /** Take the bow out of the hotbar, silently, when it is not in hand. */
    private val autoSelectBow by boolean("AutoSelectBow", true)

    /** Ticks the silent hotbar swap is held for, refreshed every tick while engaged. */
    private val slotReset by int("SlotReset", 2, 1..20, "ticks")

    /** Let `AutoDodge` have the movement, and hold the shot, when an arrow is coming at us. */
    private val yieldToAutoDodge by boolean("YieldToAutoDodge", true)

    private val chatLog by boolean("ChatLog", false)
    private val debug by boolean("Debug", false)

    // --- engine --------------------------------------------------------------------------------

    /** The aim engine's own settings, tuned for a shot that is an arc (see [BowDuelValues]). */
    private val values = BowDuelValues(this)

    /**
     * The engine, driven with the opponent as target and the ballistic solution as goal: it turns
     * the crosshair exactly as it turns one for a hit, and lets go the tick the goal goes `null`.
     */
    private val core = AimassistCore(
        owner = this,
        values = values,
        forcedTarget = { _ -> engagedTarget },
        forcedGoal = { _ -> solution },
    )

    /** One source of randomness for the whole bot: the charge jitter and the strafe timings. */
    private val random = Random()

    // --- state ----------------------------------------------------------------------------------

    /** The opponent of this tick. Re-picked every tick: nearest, not locked. */
    private var engagedTarget: LivingEntity? = null

    /** The ballistic solution for the charge the arrow will leave at, `null` when there is none. */
    private var solution: Rotation? = null

    /** The charge planned for the current engagement, drawn once (see [ChargeRule]). */
    private var plannedCharge = ChargeRule.FULL_POWER_TICKS

    /** The opponent [plannedCharge] was drawn for; `null` forces a fresh draw. */
    private var plannedFor: LivingEntity? = null

    /** Distance to [engagedTarget], kept from the pick so the movement handler does not redo it. */
    private var targetDistance = 0.0

    /** Hold the use key down: the bow is being drawn. */
    private var drawing = false

    /** Let the use key up for one tick: vanilla releases the arrow. */
    private var releasing = false

    /** `AutoDodge` is moving us out of an arrow's way, so the bot has no movement and no shot. */
    private var dodging = false

    /** Wall-clock instant the last arrow left. */
    private var lastShotMs = -SHOT_PAUSE_MS

    /** Carried between ticks: the hysteresis of the distance band. */
    private var walk = DuelMovement.HOLD

    /** Which way the bot is circling, and when it changes its mind. */
    private var strafeLeft = true
    private var nextFlipMs = 0L

    private var arrowsShot = 0
    private var lastHold: Hold? = Hold.NO_TARGET
    private var lastNote = ""

    /** Why [findTarget] picked who it picked, or found nobody. The `Debug` line's second half. */
    private var pickReason = "—"
    private var debugTick = 0

    override val tag: String
        get() = if (arrowsShot == 0) "" else arrowsShot.toString()

    // --- handlers -------------------------------------------------------------------------------

    /** Friction is fixed to zero for this profile; the handler keeps the engine whole. */
    @Suppress("unused")
    private val mouseHandler = handler<MouseRotationEvent> { core.onMouseRotation(it) }

    /** The tick: pick and solve, then aim, then decide whether the arrow may leave. */
    @Suppress("unused")
    private val tickHandler = handler<GameTickEvent> {
        val me = mc.player ?: return@handler
        plan(me)
        core.tick()
        shoot(me)
        flipStrafe()
        debugLine()
    }

    /** Frame interpolation: the tick's step drawn slice by slice, when the camera is ours. */
    @Suppress("unused")
    private val renderHandler = handler<GameRenderEvent> { core.onRender() }

    /**
     * The use key. Held while [drawing], let go for the one tick [releasing] is set — which is the
     * tick vanilla sees the key up and calls `releaseUsingItem`, so the arrow leaves through the
     * game's own code with the game's own spread. While neither is set the player's own hand is
     * left exactly as it was.
     */
    @Suppress("unused")
    private val keyHandler = handler<KeybindIsPressedEvent> { event ->
        if (event.keyBinding != mc.options.keyUse) return@handler
        if (releasing) {
            event.isPressed = false
            return@handler
        }
        if (drawing) {
            event.isPressed = true
        }
    }

    /**
     * The movement. Written only when there is an opinion to have — an opponent, and at least one of
     * the two movement settings on — and never while `AutoDodge` is dodging: it writes this same
     * event, and the query is made here, on this tick, so the two cannot both move the player.
     */
    @Suppress("unused")
    private val inputHandler = handler<MovementInputEvent> { event ->
        val me = mc.player ?: return@handler
        val target = engagedTarget ?: return@handler
        if (!keepDistance && !strafe) return@handler
        if (yieldToAutoDodge && isDodging()) return@handler

        walk = if (keepDistance) {
            DuelMovement.walkInput(
                targetDistance,
                nearDistance.toDouble(),
                farDistance.toDouble(),
                bandSlack.toDouble(),
                walk,
            )
        } else {
            DuelMovement.HOLD
        }

        event.directionalInput = DirectionalInput(
            walk == DuelMovement.CLOSE_IN,
            walk == DuelMovement.BACK_OFF,
            strafe && strafeLeft,
            strafe && !strafeLeft,
        )
    }

    @Suppress("unused")
    private val worldHandler = handler<WorldChangeEvent> { reset() }

    override fun onEnabled() {
        core.onEnable()
        reset()
        super.onEnabled()
        chat(
            "§7[BowDuelAI] §aattivo §7- bersaglio il più vicino fino a ${range.toInt()} blocchi, " +
                "carica $charge tick ±$chargeJitter, mira " + values.engine.tag
        )
    }

    override fun onDisabled() {
        drawing = false
        releasing = false
        // A drawn bow cannot be un-drawn: vanilla looses it when the use key goes up. Dropping the
        // slot here is what keeps the hotbar from being left modified after the module is off.
        SilentHotbar.resetSlot(this)
        core.onDisable()
        super.onDisabled()
    }

    // --- the tick -------------------------------------------------------------------------------

    /** Picks the opponent, draws the charge plan if this is a new engagement, solves the arc. */
    private fun plan(me: LocalPlayer) {
        val target = findTarget(me)
        engagedTarget = target

        if (target == null) {
            solution = null
            drawing = false
            return
        }

        // A new opponent — or a shot that has just left — gets its own charge, so the length of the
        // draw varies across a session instead of repeating one number.
        if (plannedFor !== target) {
            plannedFor = target
            plannedCharge = ChargeRule.plannedCharge(charge, chargeJitter, random.nextGaussian())
        }

        targetDistance = target.distanceTo(me).toDouble()
        solution = solveFor(me, target)
    }

    /** Decides whether the arrow leaves, and holds the use key in the meantime. */
    private fun shoot(me: LocalPlayer) {
        // The tick after a release: the key stays up so vanilla finishes letting go, and nothing is
        // decided until the draw can start again.
        if (releasing) {
            releasing = false
            drawing = false
            return
        }

        // Someone else's item is in use — a meal, a shield. Taking the use key from it would swallow
        // the meal rather than loose an arrow, so the bot waits.
        if (me.isUsingItem && me.activeItem.item !is BowItem) {
            drawing = false
            return
        }

        val target = engagedTarget
        val goal = solution
        dodging = yieldToAutoDodge && isDodging()

        val hold = ReleaseRule.hold(
            hasTarget = target != null,
            dodging = dodging,
            inRange = target != null && targetDistance <= range,
            hasLine = !lineOfSight ||
                (target != null && hasLineOfSight(me.eyePosition, target.boundingBox.center, me)),
            hasSolution = goal != null,
            ticksUsingItem = me.ticksUsingItem,
            plannedCharge = plannedCharge,
            sinceLastShotMs = Util.getMillis() - lastShotMs,
            minBetweenShotsMs = (delayBetweenShots * 1000).toLong(),
            aimDeltaDeg = if (goal == null) STRAIGHT_BEHIND else RotationManager.serverRotation.directionAngleTo(goal),
            aimThresholdDeg = aimThreshold,
        )
        lastHold = hold

        // The bow has to be in hand before the use key means anything: without it the key would eat,
        // block or place instead of drawing.
        val bowReady = target != null && readyToDraw(me)
        drawing = bowReady && !dodging && goal != null

        if (hold == null) {
            drawing = false
            releasing = true
            lastShotMs = Util.getMillis()
            arrowsShot++
            // The next engagement draws its own charge.
            plannedFor = null

            if (chatLog && target != null) {
                chat(
                    "§7[BowDuelAI] §afreccia §7a ${"%.1f".format(targetDistance)} blocchi, " +
                        "carica ${ChargeRule.chargeForBallistics(plannedCharge, me.ticksUsingItem)} tick"
                )
            }
        } else if (hold != Hold.NOT_CHARGED && hold != Hold.AIM_OFF && hold != Hold.COOLDOWN) {
            note(describe(hold))
        }
    }

    /** When the strafe changes direction: on an irregular clock, never on a period. */
    private fun flipStrafe() {
        val now = Util.getMillis()
        if (now < nextFlipMs) return
        strafeLeft = !strafeLeft
        nextFlipMs = now + DuelMovement.nextFlipMs(random.nextFloat(), strafeTempo)
    }

    // --- the pieces ------------------------------------------------------------------------------

    /**
     * The nearest opponent inside [range], or `null`. Re-picked every tick, never locked.
     *
     * It also records *why* it came back empty, in [pickReason]. "The bot does not aim" has four
     * different causes here — nothing loaded, everything discarded by `shouldBeAttacked()`,
     * everything too far, everything without a line — and each needs a different fix, so `Debug`
     * names the one that applies instead of leaving it to be guessed from the outside.
     */
    private fun findTarget(me: LocalPlayer): LivingEntity? {
        when {
            mc.gameMode == null -> return noPick("nessun gameMode")
            me.isSpectator -> return noPick("spettatore")
            mc.gui.screen() != null -> return noPick("una schermata è aperta")
        }

        val limit = range.toDouble()
        var best: LivingEntity? = null
        var bestDistance = Double.MAX_VALUE
        var seen = 0
        var discarded = 0
        var tooFar = 0
        var noLine = 0
        var nearestSeen = Double.MAX_VALUE

        for (entity in world.entitiesForRendering()) {
            if (entity === me || entity !is LivingEntity || !entity.isAlive) continue
            seen++

            if (requireAttackable && !entity.shouldBeAttacked()) {
                discarded++
                continue
            }

            val distance = entity.distanceTo(me).toDouble()
            if (distance < nearestSeen) nearestSeen = distance
            if (distance > limit) {
                tooFar++
                continue
            }
            if (lineOfSight && !hasLineOfSight(me.eyePosition, entity.boundingBox.center, me)) {
                noLine++
                continue
            }
            if (distance >= bestDistance) continue

            bestDistance = distance
            best = entity
        }

        if (best != null) {
            pickReason = "${best.name.string} a ${"%.1f".format(bestDistance)} blocchi"
            return best
        }

        return noPick(
            when {
                seen == 0 -> "nessuna entità viva caricata nel mondo"
                discarded == seen ->
                    "$seen entità, tutte scartate da shouldBeAttacked() (AntiBot, amico o stessa " +
                        "squadra): prova RequireAttackable off"
                tooFar > 0 ->
                    "$tooFar entità oltre ${range.toInt()} blocchi (la più vicina a " +
                        "${"%.0f".format(nearestSeen)})"
                noLine > 0 -> "$noLine entità in vista bloccata"
                else -> "$seen entità, nessuna selezionabile"
            }
        )
    }

    /** Records why the pick came back empty, and returns the `null` the caller wanted. */
    private fun noPick(reason: String): LivingEntity? {
        pickReason = reason
        return null
    }

    /**
     * The rotation that puts the arrow on the target, for the charge the arrow will really leave at
     * — see [ChargeRule]. `null` when no angle reaches, which is an answer, not a failure: the bot
     * holds the shot instead of loosing one into the ground.
     */
    private fun solveFor(me: LocalPlayer, target: LivingEntity): Rotation? {
        val ticks = ChargeRule.chargeForBallistics(plannedCharge, me.ticksUsingItem)

        // `null` below a power of 0.1: too soft a draw for the base to build a trajectory for.
        val info = TrajectoryInfo.bowWithUsageDuration(ticks) ?: return null

        // The lead on a moving opponent is inside `calculateAngleForEntity`, which extrapolates with
        // `PositionExtrapolation.getBestForEntity`. This is why the engine's own `Predict` is zero.
        return if (verifyHit) {
            SituationalProjectileAngleCalculator.VerifyHitResult.calculateAngleForEntity(info, target)
        } else {
            SituationalProjectileAngleCalculator.calculateAngleForEntity(info, target)
        }
    }

    /** Whether a shot can be prepared at all: a bow to hold and arrows to loose. */
    private fun readyToDraw(me: LocalPlayer): Boolean {
        if (!hasArrows()) {
            note("no frecce")
            return false
        }
        if (autoSelectBow) {
            val slot = Slots.Hotbar.findSlot { it.item is BowItem }
            if (slot == null) {
                note("nessun arco nell'hotbar")
                return false
            }
            // Refreshed every tick, so the swap does not expire in the middle of a draw.
            return SilentHotbar.selectSlotSilently(this, slot, slotReset)
        }
        if (me.mainHandItem.item !is BowItem) {
            note("l'arco non è in mano")
            return false
        }
        return true
    }

    private fun hasArrows(): Boolean = Slots.All.findSlot { it.item is ArrowItem } != null

    /** `AutoDodge` is running and has an arrow to get out of the way of. */
    private fun isDodging(): Boolean =
        ModuleAutoDodge.running && ModuleAutoDodge.findAvoidingArrowPosition() != null

    // --- saying things ----------------------------------------------------------------------------

    /** What a hold means, in the words the chat line uses. */
    private fun describe(hold: Hold?): String = when (hold) {
        Hold.NO_TARGET -> "nessun bersaglio"
        Hold.DODGING -> "schivata di AutoDodge in corso"
        Hold.OUT_OF_RANGE -> "bersaglio oltre ${range.toInt()} blocchi"
        Hold.NO_LINE -> "nessuna linea di vista"
        Hold.NO_SOLUTION -> "nessun angolo raggiunge il bersaglio"
        Hold.NOT_CHARGED -> "arco in carica"
        Hold.COOLDOWN -> "pausa fra i tiri"
        Hold.AIM_OFF -> "la mira non è sulla soluzione"
        null -> "tiro"
    }

    /** One line per distinct reason: a repeated note would flood the chat. */
    private fun note(text: String) {
        if (text == lastNote) return
        lastNote = text
        if (debug) chat("§7[BowDuelAI] §c$text")
    }

    private fun debugLine() {
        if (!debug) return
        if (debugTick++ % DEBUG_EVERY != 0) return

        val target = engagedTarget
        val tension = mc.player?.ticksUsingItem ?: 0
        val goal = solution
        chat(
            "§7[BowDuelAI] §f" + (target?.name?.string ?: "—") +
                " §7d=${"%.1f".format(targetDistance)}" +
                " §ftensione=$tension/$plannedCharge" +
                " §7balistica=${ChargeRule.chargeForBallistics(plannedCharge, tension)}" +
                " §7stato=${describe(lastHold)}"
        )

        // The second line is the one that separates the causes. `scelta` says who was picked or why
        // nobody was; `scarto` is the angle between the look the **server** has and the solution,
        // which is the number the release gate compares to AimThreshold -- a scarto that shrinks is
        // an aim that is converging, one that does not is an aim that is not being applied at all.
        val goalText = if (goal == null) "—" else "%.1f/%.1f".format(goal.yaw, goal.pitch)
        val deltaText = if (goal == null) {
            "—"
        } else {
            "%.2f° su %.1f°".format(RotationManager.serverRotation.directionAngleTo(goal), aimThreshold)
        }
        chat("§7[BowDuelAI] §7scelta=§f$pickReason §7goal=§f$goalText §7scarto=§f$deltaText")
    }

    private fun reset() {
        engagedTarget = null
        plannedFor = null
        solution = null
        plannedCharge = ChargeRule.FULL_POWER_TICKS
        targetDistance = 0.0
        drawing = false
        releasing = false
        dodging = false
        walk = DuelMovement.HOLD
        strafeLeft = true
        nextFlipMs = 0L
        arrowsShot = 0
        lastShotMs = -SHOT_PAUSE_MS
        lastHold = Hold.NO_TARGET
        lastNote = ""
        pickReason = "—"
        debugTick = 0
    }

    // --- constants -------------------------------------------------------------------------------

    /** Stand-in for "nowhere near": an aim delta no threshold accepts, used when there is no goal. */
    private const val STRAIGHT_BEHIND = 180f

    /** How often `Debug` speaks, in ticks. */
    private const val DEBUG_EVERY = 20

    /** The pause the cooldown is measured against before any shot has left. */
    private const val SHOT_PAUSE_MS = 1_000_000L
}
