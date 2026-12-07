package com.liquidaddon.modules.killauraai

import net.ccbluex.liquidbounce.features.module.MinecraftShortcuts
import net.ccbluex.liquidbounce.utils.kotlin.random
import net.ccbluex.liquidbounce.utils.range.RangeValueGroup

/**
 * The range group of `KillAuraAI`: LiquidBounce's own [RangeValueGroup], the class the base KillAura's
 * `KillAuraRange` is built on, with the same split between the range a hit is *made* at and the range
 * a target is *seen* at.
 *
 * Reused, not re-implemented: [RangeValueGroup] is public and `open`, so the addon instantiates it
 * with the same arguments the base uses (`"Range"`, `1f` of extra attack range, `3f` through walls)
 * and inherits [interactionRange] — the player's own `ENTITY_INTERACTION_RANGE` attribute plus the
 * configured increase, so a reach modifier moves it the way it does in vanilla — and
 * [interactionThroughWallsRange].
 *
 * Two ranges, two jobs, exactly as in the base KillAura:
 *  - [scanRange] is how far the engine *looks* for a target (the wider interaction range plus a
 *    randomised extra, re-drawn every tick by [update]). It is what `KillAuraAI` feeds the aim
 *    engine's scan, so a target is picked up a hair before it can be hit — and no further, because a
 *    scan that reaches well past the attack range is a scan that aims at somebody it can never hit;
 *  - [interactionRange] is how far a hit actually lands. [com.liquidaddon.modules.ModuleKillAuraAI]
 *    attacks only inside it, which is what makes `FailSwing` possible later: seen but not reachable.
 *
 * The base `KillAuraRange` object cannot be reused — it is a singleton owned by the base module, and
 * its `scanRange` is `internal` to LiquidBounce, so it is not visible from this add-on at all.
 */
object KillAuraAIRange : RangeValueGroup("Range", 1f, 3f), MinecraftShortcuts {

    /** How far the scan looks: the wider interaction range, plus the randomised extra of this tick. */
    val scanRange: Float
        get() = maxOf(interactionRange, interactionThroughWallsRange) + currentScanRangeAddition

    /**
     * Extra blocks the scan reaches past the interaction range, drawn from this span. Randomised
     * per tick ([update]) so the distance at which targets are picked up is not a constant.
     *
     * Half a block, not the two-to-three it used to be. Attacks are gated on [interactionRange]
     * (`AimassistCore.attackableTarget` is called with it), so every block this adds past that is a
     * band in which the module rotates towards an enemy it cannot hit: at the old default the scan
     * reached 6 to 7 blocks against a 4-block attack, which is aiming at more than half again the
     * distance a swing can travel. The span still goes up to 7 for anybody who wants that behaviour
     * back knowingly.
     */
    private var scanRangeIncrease by floatRange(
        "ScanRangeIncrease",
        0.0f..0.5f,
        0.0f..7.0f,
        "blocks",
    ).onChanged { range ->
        currentScanRangeAddition = range.random()
    }

    private var currentScanRangeAddition: Float = scanRangeIncrease.random()

    /** Re-draws the randomised extra scan range; the base KillAura calls this once a tick. */
    fun update() {
        currentScanRangeAddition = scanRangeIncrease.random()
    }
}
