package com.liquidaddon.modules.triggerbot

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReactionDelayTest {

    /** The module's default span, used throughout: 90..240 ms. */
    private val span = 90..240

    @Test
    fun `a draw never leaves the span the player chose`() {
        val random = Random(7)

        repeat(20_000) {
            val drawn = ReactionDelay.draw(span, random)
            assertTrue(drawn in span, "drew $drawn, outside $span")
        }
    }

    @Test
    fun `both ends of the span are reachable, so it is a span and not a value with noise`() {
        val draws = List(20_000) { ReactionDelay.draw(span, Random(it.toLong())) }

        assertEquals(span.first, draws.min())
        assertEquals(span.last, draws.max())
    }

    @Test
    fun `the draw is spread over the span, not clustered`() {
        val draws = List(20_000) { ReactionDelay.draw(span, Random(it.toLong())) }

        // 151 possible values: a uniform draw over 20 000 samples hits essentially all of them.
        assertTrue(draws.toSet().size > 140, "only ${draws.toSet().size} distinct values")

        // Uniform over 90..240 means 165 on average; the standard error of 20 000 samples is ~0.3 ms.
        val mean = draws.average()
        assertTrue(abs(mean - 165.0) < 2.0, "mean was $mean")
    }

    @Test
    fun `a single-valued span always draws that value`() {
        val random = Random(3)

        repeat(50) {
            assertEquals(0, ReactionDelay.draw(0..0, random), "0..0 is how the delay is switched off")
            assertEquals(120, ReactionDelay.draw(120..120, random))
            assertEquals(1000, ReactionDelay.draw(1000..1000, random))
        }
    }

    @Test
    fun `an inverted span draws its first value instead of throwing`() {
        // Random.nextInt requires a non-empty interval; a span the slider cannot produce still must
        // not take the module down with it.
        assertEquals(5, ReactionDelay.draw(5..3, Random(1)))
        assertEquals(240, ReactionDelay.draw(240..90, Random(1)))
    }

    @Test
    fun `the wait ends at the delay, not after it`() {
        val start = 10_000L

        assertEquals(false, ReactionDelay.hasReacted(start, 200, start + 199))
        assertEquals(true, ReactionDelay.hasReacted(start, 200, start + 200))
        assertEquals(true, ReactionDelay.hasReacted(start, 200, start + 201))
    }

    @Test
    fun `a delay of zero fires on the millisecond the encounter opened`() {
        assertEquals(true, ReactionDelay.hasReacted(10_000L, 0, 10_000L))
        assertEquals(true, ReactionDelay.hasReacted(10_000L, 0, 10_001L))
    }

    @Test
    fun `a clock moving forwards is simply time passing`() {
        assertEquals(10_000L, ReactionDelay.rebasedStart(10_000L, 12_500L))
        assertEquals(10_000L, ReactionDelay.rebasedStart(10_000L, 10_000L))
    }

    @Test
    fun `a clock stepping backwards re-bases, so the wait stays bounded by the delay`() {
        val start = 10_000L
        val delay = 200
        // An NTP correction put the wall clock two seconds behind the encounter it is measuring.
        val steppedBack = 8_000L

        // Left alone the elapsed time is negative, so the wait would not end until the clock had
        // climbed all the way back past start + delay -- two seconds and two hundred milliseconds of
        // a triggerbot looking at an enemy and doing nothing.
        assertEquals(false, ReactionDelay.hasReacted(start, delay, steppedBack))
        assertEquals(false, ReactionDelay.hasReacted(start, delay, start + delay - 1))

        // Re-based on the step, the same delay costs what it was drawn to cost, and no more.
        val rebased = ReactionDelay.rebasedStart(start, steppedBack)
        assertEquals(steppedBack, rebased)
        assertEquals(false, ReactionDelay.hasReacted(rebased, delay, steppedBack + delay - 1))
        assertEquals(true, ReactionDelay.hasReacted(rebased, delay, steppedBack + delay))
    }

    @Test
    fun `crosshair jitter keeps the encounter, a disengage ends it`() {
        // Tracking a strafing enemy loses the hitbox for a tick or two; that is not a new encounter,
        // so the reaction already paid for is not paid twice.
        assertEquals(false, ReactionDelay.encounterOver(0))
        assertEquals(false, ReactionDelay.encounterOver(1))
        assertEquals(false, ReactionDelay.encounterOver(ReactionDelay.LOST_GRACE))

        // Past the grace the enemy is gone: the next acquisition has to react again.
        assertEquals(true, ReactionDelay.encounterOver(ReactionDelay.LOST_GRACE + 1))
        assertEquals(true, ReactionDelay.encounterOver(40))
    }
}
