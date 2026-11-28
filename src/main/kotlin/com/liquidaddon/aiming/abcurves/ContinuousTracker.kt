package com.liquidaddon.aiming.abcurves

import kotlin.random.Random

/**
 * A tracking-mode [ContinuousPlannerPolicy]: the composition that turns the runtime's causal state
 * into 32 committed angular displacements, wiring together every slice ported so far. This is the
 * piece that makes the learned planner actually runnable — [ContinuousRuntime] can drive it directly.
 *
 * One `plan` call (mirroring `Planner._motor`, the mode-0 tracking branch):
 *
 *     features   = ContinuousFeatures.motorFeatures(causal state)        // slice 6
 *     motorOut   = ContinuousMotor.forward(features)                     // slice 3 -> coefficients[16,21,2]
 *     incoming   = history[-1]                                           // the last executed displacement
 *     decoded    = ContinuousDecoder.decode(coefficients, incoming)      // slice 4 -> per-head trajectories
 *     heads      = ContinuousSelector.decodeGeometry(coefficients, incoming)
 *     unary/pairs= ContinuousSelector.selectorInputs(encoded, heads, previous, position - origin)
 *     logits     = ContinuousSelector.choice(encoded, unary[:,96:], pairs, previousValid)   // slice 7
 *     chosen     = categorical(softmax(logits))                          // the coherent "same hand" pick
 *     action     = ContinuousDecoder.commitHead(decoded, chosen, 32)     // the committed 32 ms window
 *
 * The selector state (`previous` head, `origin`, `previousValid`) is carried across calls so each
 * window is chosen coherently with the last, exactly as the planner does; `reset` clears it and
 * reseeds the draw stream.
 *
 * Scope, honestly: this is **tracking mode only** (the planner's mode 0). ABCurves' full policy also
 * has a learned brake and a hold/stasis mode (modes 1-2) driven by the events/brake/hazard networks
 * and a stop/resume budget machine, which decide when to settle to a stop and when to restart; those
 * are a later slice. So this tracker always plans movement toward the target and never brakes to
 * stasis on its own. The head draw uses [kotlin.random.Random] (distributionally equivalent to
 * ABCurves' reference multinomial, not bit-identical for a given seed — see [ContinuousSelector]).
 *
 * Provenance/license: derived from ABCurves by Optima Manent, code MIT, datasets CC BY 4.0.
 */
class ContinuousTracker(
    weights: AbcurvesWeights,
    seed: Long = 7,
) : ContinuousPlannerPolicy {

    private val features = ContinuousFeatures()
    private val motor = ContinuousMotor(weights)
    private val decoder = ContinuousDecoder(weights)
    private val selector = ContinuousSelector(weights)

    private var rng: Random = Random(seed)
    private var previous: FloatArray? = null   // chosen head geometry [16*2]
    private var origin: DoubleArray? = null     // position at the previous plan [2]
    private var previousValid = false

    /** Number of plan() calls served since the last reset (a diagnostics hook). */
    var planCount = 0
        private set

    override fun reset(seed: Long) {
        rng = Random(seed)
        previous = null
        origin = null
        previousValid = false
        planCount = 0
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
        val feats = features.motorFeatures(history, position, target, available, valid, motionKnown, nowUs)
        val motorOut = motor.forward(feats.coarse, feats.fine, feats.dynamics)

        val last = (ContinuousRuntime.HISTORY_SAMPLES - 1) * 2
        val incoming = doubleArrayOf(history[last], history[last + 1])

        val decoded = decoder.decode(motorOut.coefficients, incoming)
        val heads = selector.decodeGeometry(motorOut.coefficients, incoming)
        val actualStep = origin?.let { doubleArrayOf(position[0] - it[0], position[1] - it[1]) }
        val (unary, pairs) = selector.selectorInputs(motorOut.encoded, heads, previous, actualStep)

        // unaryGeometry = unary[:, 96:] reshaped to [16,16]
        val unaryGeometry = FloatArray(ContinuousSelector.HEADS * 16)
        for (k in 0 until ContinuousSelector.HEADS) {
            for (j in 0 until 16) unaryGeometry[k * 16 + j] = unary[k * ContinuousSelector.UNARY_DIM + ContinuousSelector.ENCODED + j]
        }

        val logits = selector.choice(motorOut.encoded, unaryGeometry, pairs, previousValid)
        val probabilities = selector.softmax(logits)
        val chosen = selector.categorical(probabilities, rng)

        // carry the selector state forward
        previous = heads.copyOfRange(chosen * ContinuousSelector.MEAN_TIMES * ContinuousSelector.DOF,
            (chosen + 1) * ContinuousSelector.MEAN_TIMES * ContinuousSelector.DOF)
        origin = position.copyOf()
        previousValid = true
        planCount++

        return decoder.commitHead(decoded, chosen, ContinuousDecoder.COMMIT)
    }
}
