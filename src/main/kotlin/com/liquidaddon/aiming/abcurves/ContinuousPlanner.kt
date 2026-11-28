package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The complete ABCurves Continuous planner policy: the three-mode machine of `_continuous/planner.py`
 * (`Planner.plan`), ported as a [ContinuousPlannerPolicy] a [ContinuousRuntime] can drive. Where
 * [ContinuousTracker] is tracking only, this adds the learned brake and hold, so the aim settles to a
 * stop like a hand and restarts on a real innovation — the full "way of aiming" ABCurves encodes.
 *
 * Modes: **0 tracking** (the motor + coherence selector author 32 ms of human reach), **1 braking**
 * (a finite C2 arc from the events brake head settles the hand to rest), **2 holding** (no motion until
 * an innovation resumes tracking). Transitions are driven by a hazard-gated integral against an
 * exponential budget, exactly as the source:
 *  - tracking → braking when `stop_integral` (accumulating `-log(1 - hazard[0])` while a target is
 *    known) crosses `stop_budget`;
 *  - holding → tracking when an *innovation* (the target moved, the hand drifted, or the error is large)
 *    and `resume_integral` (accumulating `-log(1 - hazard[1])`) cross `resume_budget`.
 *
 * Faithfulness and honest deviations. The geometry (`event_features`, `c2_path`, decode) and the
 * networks (motor, selector, events) are the bit-validated ports from the previous slices. Two
 * deliberate, documented simplifications, neither of which changes what the aim does:
 *  1. **RNG**: the source uses three NumPy MT19937 streams (`seed`, `seed^0x5397A1`, `seed^0x1763B4`)
 *     with word-exact prefetch and `discard_categorical` to keep future seeds aligned. This port uses
 *     three [kotlin.random.Random] streams with the same split seeds; the draws are distributionally
 *     identical (uniform, softmax/categorical via the exponential race) but not bit-identical, so a
 *     given seed does not reproduce ABCurves' exact head/brake sequence. All sixteen heads and all
 *     brake arcs are plausible human continuations, so the behaviour is the same family.
 *  2. **skip_unused**: the source skips the unused networks and consumes their RNG words to stay
 *     aligned. Since (1) already gives up word-alignment, this port always runs [ContinuousEvents.eventsForward]
 *     (it returns duration/coefficients/frequency/hazard together) and uses the parts each mode needs;
 *     the `discard_categorical` calls are omitted. Same outputs, simpler control flow.
 *
 * Provenance/license: ABCurves by Optima Manent, code MIT, datasets CC BY 4.0.
 */
class ContinuousPlanner(
    weights: AbcurvesWeights,
    seed: Long = 7,
) : ContinuousPlannerPolicy {

    private val features = ContinuousFeatures()
    private val motor = ContinuousMotor(weights)
    private val decoder = ContinuousDecoder(weights)
    private val selector = ContinuousSelector(weights)
    private val events = ContinuousEvents(weights)

    private var rngMotor = Random(seed)
    private var rngSelector = Random(seed xor SELECTOR_SPLIT)
    private var rngBrake = Random(seed xor BRAKE_SPLIT)

    // mode machine (-1 == uninitialized, mirroring the source's None)
    private var mode = -1
    private var age = 0.0
    private var duration = 64.0
    private var brakeV = DoubleArray(2)
    private var brakeA = DoubleArray(2)
    private var coeff = DoubleArray(10)          // [5,2] row-major
    private var holdGoal = DoubleArray(2)
    private var holdPosition = DoubleArray(2)
    private var holdError = 0.0
    private var changed = false
    private var innovAt = Double.NaN
    private var resumeIntegral = 0.0
    private var stopIntegral = 0.0
    private var resumeBudget = 0f
    private var stopBudget = 0f

    // selector state (the "same hand" carry across windows)
    private var previous: FloatArray? = null
    private var origin: DoubleArray? = null
    private var previousValid = false

    /** Diagnostics: how many plans and how many motor evaluations since the last reset. */
    var decisionCount = 0
        private set
    var motorEvaluations = 0
        private set

    /** The planner's current mode (0 tracking, 1 braking, 2 holding, -1 before the first plan). */
    val currentMode: Int get() = mode

    override fun reset(seed: Long) {
        rngMotor = Random(seed)
        rngSelector = Random(seed xor SELECTOR_SPLIT)
        rngBrake = Random(seed xor BRAKE_SPLIT)
        mode = -1
        previous = null
        origin = null
        previousValid = false
        decisionCount = 0
        motorEvaluations = 0
    }

    override fun plan(
        history: DoubleArray,
        position: DoubleArray,
        target: DoubleArray,
        available: LongArray,
        valid: BooleanArray,
        motionKnown: BooleanArray,
        nowUs: Long,
    ): DoubleArray {
        val n = ContinuousRuntime.HISTORY_SAMPLES
        val last = n - 1
        val known = valid[last] && available[last] <= nowUs
        val goal = if (known) doubleArrayOf(target[last * 2], target[last * 2 + 1]) else position.copyOf()
        if (mode < 0) initialize(history, position, goal, nowUs)
        val old = mode

        if (old != 0) {
            previousValid = false
            // a target change in the last 32 ms marks an innovation, dated to the first changed sample
            var firstChange = -1
            for (j in 0 until 32) {
                val idx = (n - 32) + j
                val recentKnown = valid[idx] && available[idx] <= nowUs + (j - 31) * 1000L
                if (recentKnown) {
                    val dx = target[idx * 2] - holdGoal[0]
                    val dy = target[idx * 2 + 1] - holdGoal[1]
                    if (sqrt(dx * dx + dy * dy) > 1e-7) { firstChange = j; break }
                }
            }
            if (firstChange >= 0) {
                changed = true
                if (innovAt.isNaN()) innovAt = nowUs / 1000.0 - 31 + firstChange
            }
        }
        val innovationAge = if (innovAt.isNaN()) 0.0 else max(0.0, nowUs / 1000.0 - innovAt)

        val ef = events.eventFeatures(
            history, position, target, available, valid, motionKnown, nowUs,
            holdAge = age, holdTarget = holdGoal, holdPosition = holdPosition,
            initialError = holdError, innovationAge = innovationAge, mode = old,
        )
        val innovation = old == 2 &&
            (changed || sqrt(sq(position[0] - holdPosition[0]) + sq(position[1] - holdPosition[1])) > 1e-5 || ef.raw[0] > 10f)

        val ev = events.eventsForward(ef.context)
        val probabilities = floatArrayOf(
            sigmoid(clip(ev.hazard[0], -40f, 40f)),
            sigmoid(clip(ev.hazard[1], -40f, 40f)),
        )
        require(probabilities.all { it.isFinite() }) { "nonfinite event probabilities" }
        val draw0 = rngSelector.nextDouble().toFloat()
        val draw1 = rngSelector.nextDouble().toFloat()

        if (old == 0) {
            if (known) stopIntegral += -ln(max(1e-8f, 1f - probabilities[0]))
            if (stopIntegral >= stopBudget && known) {
                val brakeHead = selector.categorical(selector.softmax(ev.frequency), rngBrake)
                mode = 1
                age = 0.0
                brakeV = doubleArrayOf(history[last * 2], history[last * 2 + 1])
                val v8 = meanRange(history, n - 8, n)
                val v16_8 = meanRange(history, n - 16, n - 8)
                brakeA = doubleArrayOf((v8[0] - v16_8[0]) / 8.0, (v8[1] - v16_8[1]) / 8.0)
                duration = ev.duration[brakeHead].toDouble()
                coeff = rotateCoefficients(ev.coefficientsOf(brakeHead), ef.basis)
                holdGoal = goal.copyOf()
                holdError = ef.raw[0].toDouble()
                changed = false
                innovAt = Double.NaN
            }
        } else if (old == 2) {
            if (innovation && known) resumeIntegral += -ln(max(1e-8f, 1f - probabilities[1]))
            if (innovation && resumeIntegral >= resumeBudget && known) {
                mode = 0
                age = 0.0
                changed = false
                innovAt = Double.NaN
                stopIntegral = 0.0
                stopBudget = -ln(max(draw0, 1e-8f))
            }
        }

        val latent: DoubleArray? = if (mode == 0) {
            motorStep(history, position, target, available, valid, motionKnown, nowUs)
        } else null

        val actual: DoubleArray
        if (mode == 1) {
            val times = DoubleArray(33) { age + it }
            val curve = events.c2Path(brakeV, brakeA, duration, coeff, times) // [33,2]
            actual = DoubleArray(64)
            for (i in 0 until 32) {
                actual[i * 2] = curve[(i + 1) * 2] - curve[i * 2]
                actual[i * 2 + 1] = curve[(i + 1) * 2 + 1] - curve[i * 2 + 1]
            }
            age += 32.0
            if (age >= duration) {
                mode = 2
                age = max(0.0, age - duration)
                var sx = 0.0; var sy = 0.0
                for (i in 0 until 32) { sx += actual[i * 2]; sy += actual[i * 2 + 1] }
                holdPosition = doubleArrayOf(position[0] + sx, position[1] + sy)
                holdGoal = goal.copyOf()
                holdError = sqrt(sq(goal[0] - holdPosition[0]) + sq(goal[1] - holdPosition[1]))
                changed = false
                innovAt = Double.NaN
                resumeIntegral = 0.0
                resumeBudget = -ln(max(draw1, 1e-8f))
            }
        } else if (mode == 2) {
            actual = DoubleArray(64)
            age += 32.0
        } else {
            actual = latent ?: DoubleArray(64)
            age += 32.0
        }

        if (mode != 0) previousValid = false
        require(actual.all { it.isFinite() } && actual.maxOf { abs(it) } <= 1e5) { "invalid finite primitive" }
        decisionCount++
        return actual
    }

    private fun initialize(history: DoubleArray, position: DoubleArray, goal: DoubleArray, nowUs: Long) {
        val n = ContinuousRuntime.HISTORY_SAMPLES
        var maxAbs = 0.0
        for (i in (n - 32) until n) {
            maxAbs = max(maxAbs, abs(history[i * 2]))
            maxAbs = max(maxAbs, abs(history[i * 2 + 1]))
        }
        mode = if (maxAbs <= 1e-12) 2 else 0
        age = 160.0
        duration = 64.0
        brakeV = DoubleArray(2)
        brakeA = DoubleArray(2)
        coeff = DoubleArray(10)
        holdGoal = goal.copyOf()
        holdPosition = position.copyOf()
        holdError = sqrt(sq(goal[0] - position[0]) + sq(goal[1] - position[1]))
        changed = holdError > 1e-7
        innovAt = if (changed) nowUs / 1000.0 else Double.NaN
        resumeIntegral = 0.0
        stopIntegral = 0.0
        resumeBudget = -ln(max(rngSelector.nextDouble().toFloat(), 1e-8f))
        stopBudget = -ln(max(rngBrake.nextDouble().toFloat(), 1e-8f))
    }

    /** The tracking branch: motor + coherence selector + committed head, exactly as `Planner._motor`. */
    private fun motorStep(
        history: DoubleArray,
        position: DoubleArray,
        target: DoubleArray,
        available: LongArray,
        valid: BooleanArray,
        motionKnown: BooleanArray,
        nowUs: Long,
    ): DoubleArray {
        val n = ContinuousRuntime.HISTORY_SAMPLES
        val last = n - 1
        val feats = features.motorFeatures(history, position, target, available, valid, motionKnown, nowUs)
        val motorOut = motor.forward(feats.coarse, feats.fine, feats.dynamics)
        val incoming = doubleArrayOf(history[last * 2], history[last * 2 + 1])
        val decoded = decoder.decode(motorOut.coefficients, incoming)
        val heads = selector.decodeGeometry(motorOut.coefficients, incoming)
        val prev = if (previousValid) previous else null
        val actualStep = origin?.let { doubleArrayOf(position[0] - it[0], position[1] - it[1]) } ?: DoubleArray(2)
        val (unary, pairs) = selector.selectorInputs(motorOut.encoded, heads, prev, actualStep)
        val unaryGeometry = FloatArray(ContinuousSelector.HEADS * 16)
        for (k in 0 until ContinuousSelector.HEADS)
            for (j in 0 until 16)
                unaryGeometry[k * 16 + j] = unary[k * ContinuousSelector.UNARY_DIM + ContinuousSelector.ENCODED + j]
        val logits = selector.choice(motorOut.encoded, unaryGeometry, pairs, previousValid)
        val probabilities = selector.softmax(logits)
        val chosen = selector.categorical(probabilities, rngMotor)
        previous = heads.copyOfRange(
            chosen * ContinuousSelector.MEAN_TIMES * ContinuousSelector.DOF,
            (chosen + 1) * ContinuousSelector.MEAN_TIMES * ContinuousSelector.DOF,
        )
        origin = position.copyOf()
        previousValid = true
        motorEvaluations++
        return decoder.commitHead(decoded, chosen, ContinuousDecoder.COMMIT)
    }

    /** coefficients[brake_head] @ basis^T, as a [5,2] row-major array (basis is row-major [2,2]). */
    private fun rotateCoefficients(c: DoubleArray, basis: DoubleArray): DoubleArray {
        // basis = [[b0,b1],[b2,b3]] row-major; basis^T = [[b0,b2],[b1,b3]]
        val out = DoubleArray(10)
        for (i in 0 until 5) {
            val c0 = c[i * 2]; val c1 = c[i * 2 + 1]
            out[i * 2] = c0 * basis[0] + c1 * basis[2]
            out[i * 2 + 1] = c0 * basis[1] + c1 * basis[3]
        }
        return out
    }

    private fun meanRange(history: DoubleArray, from: Int, to: Int): DoubleArray {
        var sx = 0.0; var sy = 0.0
        for (i in from until to) { sx += history[i * 2]; sy += history[i * 2 + 1] }
        val c = (to - from).toDouble()
        return doubleArrayOf(sx / c, sy / c)
    }

    private fun sq(x: Double): Double = x * x
    private fun max(a: Double, b: Double): Double = if (a > b) a else b
    private fun clip(x: Float, lo: Float, hi: Float): Float = if (x < lo) lo else if (x > hi) hi else x
    private fun sigmoid(x: Float): Float {
        val z = exp(-abs(x))
        val d = 1.0f + z
        return if (x >= 0.0f) 1.0f / d else z / d
    }

    companion object {
        /** The source's stream-split constants: selector = seed ^ 0x5397A1, brake = seed ^ 0x1763B4. */
        const val SELECTOR_SPLIT = 0x5397A1L
        const val BRAKE_SPLIT = 0x1763B4L
    }
}
