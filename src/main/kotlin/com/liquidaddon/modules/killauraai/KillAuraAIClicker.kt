package com.liquidaddon.modules.killauraai

import com.liquidaddon.modules.ModuleKillAuraAI
import net.ccbluex.liquidbounce.utils.client.mc
import net.ccbluex.liquidbounce.utils.clicking.Clicker
import net.ccbluex.liquidbounce.utils.clicking.ItemCooldown

/**
 * The click scheduler of `KillAuraAI`: LiquidBounce's own [Clicker] — the very class the base
 * KillAura's scheduler is built on — bound to *this* module instead of the base one.
 *
 * It is reused, not re-implemented: [Clicker] is a public, generic `ValueGroup` (`Clicker<T> where
 * T : EventListener`), so the addon instantiates it with [ModuleKillAuraAI] as its parent and gets
 * the whole base behaviour for free — `Technique` (`Human` / `Constant`), the `CPS` range, `MaxPerTick`,
 * `MissCooldown` (Minecraft's cooldown after a whiffed hit), the item `Cooldown` group, and a
 * [net.ccbluex.liquidbounce.utils.clicking.ClickPlan] that plans presses in milliseconds and batches
 * them into ticks so clicks can be predicted ahead ([Clicker.willClickAt], [Clicker.ticksUntilClick]).
 *
 * The base `KillAuraClicker` object cannot be reused: it is a singleton constructed with the base
 * `ModuleKillAura` as its parent, so its settings would attach to that module's tree and its state
 * would be shared with it. This one is the same class with this module as the parent.
 *
 * The scheduler ticks itself: [Clicker] registers a `GameTickEvent` handler whose `parent()` is this
 * module, so the plan advances only while `KillAuraAI` is enabled.
 */
object KillAuraAIClicker : Clicker<ModuleKillAuraAI>(
    ModuleKillAuraAI,
    mc.options.keyAttack,
    ItemCooldown(),
)
