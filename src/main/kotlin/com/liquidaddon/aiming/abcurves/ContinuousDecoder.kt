package com.liquidaddon.aiming.abcurves

import kotlin.random.Random

/**
 * The output side of the ABCurves Continuous motor: it turns the motor's sixteen candidate
 * coefficient sets into actual trajectories and commits one head's window — the "pick a plausible
 * human continuation and move" step. Ported from `continuous_model.py`'s `MotorBase.decode` and
 * `Motor.act`.
 *
 * The decode is float64 physical geometry (the source keeps "float32 neural; float64 physical
 * geometry"). For coefficients `q` of shape `[16, 21, 2]` and an `incoming` boundary step `[2]`:
 *
 *     raw[k]      = physical_transform · q[k]                       (the ProDMP weights w_g, [21,2])
 *     delta[k,h]  = velocity_basis[h] · q[k] + carry_velocity[h] * incoming   (h = 0..127)
 *     position[k] = cumsum_h delta[k]
 *
 * The key identity, verified to ~7e-11 against ABCurves' own `prodmp.py`: `delta[k]` is exactly
 * [ProDmp.generateDeltas] with `w_g = raw[k]`, `ydot_b = incoming`, `y_b = 0`, `goalMode = "learned"`,
 * duration 128. So this decoder is not a separate motion model — it is the slice-1 ProDMP generator
 * evaluated through the motor's precomputed QR-orthonormalized basis, which is what makes the learned
 * coefficients produce a genuine ProDMP trajectory. [ContinuousDecoderTest] asserts that equivalence
 * directly against the ported [ProDmp].
 *
 * Head selection mirrors `Motor.act`: a head is drawn uniformly from the caller's RNG (the caller
 * owns the only RNG) and the first `commit` steps of that head's forecast are emitted. The uniform
 * draw over sixteen plausible continuations is ABCurves' "same hand" mechanism — each commit window
 * may follow a slightly different human path toward the same target. The learned coherence selector
 * (`choice.onnx`) that biases this draw toward the previous head is a later slice; here it is uniform,
 * exactly as `Motor.act` does.
 *
 * Scope: decode + selection only. Computing the features that feed the motor, and the streaming
 * planner loop that maintains state across windows, are subsequent slices.
 */
class ContinuousDecoder(weights: AbcurvesWeights) {

    private val velocityBasis = weights.f64("motor.velocity_basis")        // [128, 21] row-major
    private val carryVelocity = weights.f64("motor.carry_velocity")        // [128]
    private val physicalTransform = weights.f64("motor.physical_transform") // [21, 21] row-major

    init {
        require(velocityBasis.size == FORECAST * WEIGHTS) { "velocity_basis must be $FORECAST*$WEIGHTS" }
        require(carryVelocity.size == FORECAST) { "carry_velocity must be $FORECAST" }
        require(physicalTransform.size == WEIGHTS * WEIGHTS) { "physical_transform must be $WEIGHTS*$WEIGHTS" }
    }

    /** The decoded forecast for all sixteen heads. */
    class Decoded(
        /** `[16][128][2]` flattened row-major: per-head per-step angular deltas. */
        val delta: DoubleArray,
        /** `[16][128][2]` flattened: cumulative-sum positions of each head's path. */
        val position: DoubleArray,
        /** `[16][21][2]` flattened: the ProDMP weights `w_g` per head. */
        val raw: DoubleArray,
    ) {
        init {
            require(delta.size == HEADS * FORECAST * DOF) { "delta size" }
            require(position.size == HEADS * FORECAST * DOF) { "position size" }
            require(raw.size == HEADS * WEIGHTS * DOF) { "raw size" }
        }

        /** Head `h`'s ProDMP weights as a `[21][2]` array, ready for [ProDmp]. */
        fun rawWeights(h: Int): Array<DoubleArray> =
            Array(WEIGHTS) { w -> DoubleArray(DOF) { d -> raw[h * WEIGHTS * DOF + w * DOF + d] } }

        /** Head `h`'s step `t` delta as (yaw, pitch). */
        fun deltaAt(h: Int, t: Int): Pair<Double, Double> =
            delta[h * FORECAST * DOF + t * DOF] to delta[h * FORECAST * DOF + t * DOF + 1]
    }

    /**
     * Decode motor coefficients (float32 `[16*21*2]`, as produced by [ContinuousMotor]) plus the
     * `incoming` boundary step `[2]` into the full sixteen-head forecast.
     */
    fun decode(coefficients: FloatArray, incoming: DoubleArray): Decoded {
        require(coefficients.size == HEADS * WEIGHTS * DOF) { "coefficients must be $HEADS*$WEIGHTS*$DOF" }
        require(incoming.size == DOF) { "incoming must be $DOF" }
        val q = DoubleArray(coefficients.size) { coefficients[it].toDouble() }

        val raw = DoubleArray(HEADS * WEIGHTS * DOF)
        for (k in 0 until HEADS) {
            for (u in 0 until WEIGHTS) {
                for (d in 0 until DOF) {
                    var acc = 0.0
                    for (v in 0 until WEIGHTS) acc += physicalTransform[u * WEIGHTS + v] * q[k * WEIGHTS * DOF + v * DOF + d]
                    raw[k * WEIGHTS * DOF + u * DOF + d] = acc
                }
            }
        }

        val delta = DoubleArray(HEADS * FORECAST * DOF)
        for (k in 0 until HEADS) {
            for (h in 0 until FORECAST) {
                val cvh = carryVelocity[h]
                for (d in 0 until DOF) {
                    var acc = cvh * incoming[d]
                    val qbase = k * WEIGHTS * DOF + d
                    for (w in 0 until WEIGHTS) acc += velocityBasis[h * WEIGHTS + w] * q[qbase + w * DOF]
                    delta[k * FORECAST * DOF + h * DOF + d] = acc
                }
            }
        }

        val position = DoubleArray(HEADS * FORECAST * DOF)
        for (k in 0 until HEADS) {
            for (d in 0 until DOF) {
                var acc = 0.0
                for (h in 0 until FORECAST) {
                    acc += delta[k * FORECAST * DOF + h * DOF + d]
                    position[k * FORECAST * DOF + h * DOF + d] = acc
                }
            }
        }
        return Decoded(delta, position, raw)
    }

    /** The first [commit] steps of head [head]'s forecast, flattened `[commit*2]`. */
    fun commitHead(decoded: Decoded, head: Int, commit: Int = COMMIT): DoubleArray {
        require(head in 0 until HEADS) { "head out of range: $head" }
        val n = commit.coerceIn(1, FORECAST)
        val out = DoubleArray(n * DOF)
        val base = head * FORECAST * DOF
        for (i in 0 until n * DOF) out[i] = decoded.delta[base + i]
        return out
    }

    /** Draw a head uniformly from [rng] — the caller owns the only RNG, as in ABCurves. */
    fun selectHead(rng: Random): Int = rng.nextInt(HEADS)

    companion object {
        const val HEADS = ContinuousMotor.HEADS      // 16
        const val WEIGHTS = ContinuousMotor.WEIGHTS  // 21
        const val DOF = ContinuousMotor.DOF          // 2
        const val FORECAST = 128
        /** ABCurves' continuous commit window (manifest motor_config.commit). */
        const val COMMIT = 32
    }
}
