package com.liquidaddon.modules.triggerbot

import kotlin.random.Random

/**
 * The arithmetic of `TriggerBot`'s reaction delay: what is drawn, when the wait is over, and how long
 * the crosshair may lose the enemy before the encounter — and with it the delay already paid for —
 * is thrown away.
 *
 * Counted here instead of inside the tick handler for the same reason [ReachArithmetic] is: a rule
 * that can only run in a live client is a rule nobody can check, and the two invariants that matter
 * here are cheap to state and cheap to break — the draw has to stay inside the span the player
 * chose, and the wait has to end when the delay is up rather than when a clock that moved says so.
 * Both are asserted in `ReactionDelayTest`.
 *
 * Everything takes time as a parameter and returns a decision; nothing in here reads a clock, holds
 * state or attacks anything. The module owns the state, this owns the arithmetic.
 */
internal object ReactionDelay {

    /**
     * Ticks the crosshair may spend without an enemy before the encounter is over and the next
     * acquisition draws a fresh delay. Short on purpose — this is a *reaction*, so a genuine
     * disengage has to be paid for again — but not zero: one or two ticks of jitter are what
     * tracking a strafing enemy looks like, and re-drawing on those would mean paying the delay
     * over and over during a fight that never actually stopped.
     */
    const val LOST_GRACE = 3

    /**
     * One delay, drawn uniform over [span] with [random].
     *
     * A span that is empty or inverted (`5..3`, `0..0`) yields its first value instead of throwing:
     * `Random.nextInt` requires a non-empty interval, and a slider set to a single value has to mean
     * "always this", not "crash". `0..0` — the module's way of switching the delay off — draws `0`.
     */
    fun draw(span: IntRange, random: Random): Int =
        if (span.last <= span.first) span.first else random.nextInt(span.first, span.last + 1)

    /**
     * Where an encounter's wait is measured from, corrected for a wall clock that stepped backwards.
     *
     * The delay is measured against the wall clock, which is what the whole client measures time
     * with, and a wall clock can be set backwards — an NTP correction, a resumed laptop, a player
     * changing their system time. Left alone, `now - start` goes negative and the wait does not end
     * until the clock has caught back up, which for a one-hour step means an hour of a triggerbot
     * that sees an enemy under the crosshair and does nothing. Re-basing on the step bounds the wait
     * by the delay that was drawn, which is the most it can ever cost.
     */
    fun rebasedStart(startMs: Long, nowMs: Long): Long = if (nowMs < startMs) nowMs else startMs

    /**
     * Whether the drawn [delayMs] is up: the wait ends *at* the delay, not after it, so a delay of
     * `0` fires on the very millisecond the encounter opened.
     */
    fun hasReacted(startMs: Long, delayMs: Int, nowMs: Long): Boolean = nowMs - startMs >= delayMs

    /** Whether [lostTicks] ticks without an enemy have ended the encounter (see [LOST_GRACE]). */
    fun encounterOver(lostTicks: Int): Boolean = lostTicks > LOST_GRACE
}
