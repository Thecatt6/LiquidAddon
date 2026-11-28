package com.liquidaddon.aiming.abcurves

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * The event/brake/hazard side of the ABCurves Continuous planner, ported from `_continuous/kernels.py`
 * (`event_features`, `c2_path`) and the events networks of `_continuous/continuous_model.py`. Where the
 * motor answers "how does the hand keep moving", this answers "when does it brake to a stop, and is the
 * situation hazardous": the planner's modes 1 (braking) and 2 (holding) are driven from here.
 *
 * Three pieces, in one plan:
 *  - [eventFeatures]: the physical state (distance, speeds, target-change age, hold/innovation context)
 *    reduced to `raw[22]`, the network input `context[32]` (arcsinh-scaled, plus a local frame's extra
 *    10), and the `basis[2,2]` that rotates the world into the direction of the error.
 *  - [eventsForward]: the events networks — a shared encoder, then the brake head (per-head stop
 *    `duration` and C2 `coefficients`), the `frequency` head, and the `hazard` head.
 *  - [c2Path]: the finite C2 brake arc that, given a chosen head's duration/coefficients, produces the
 *    displacement path that settles the hand to a stop.
 *
 * Faithfulness: the networks are float32 with the source's stable sigmoid/SiLU; the geometry
 * (`event_features`, `c2_path`) is float64, matching "float32 neural; float64 physical geometry".
 * [eventFeatures] reproduces the NumPy reference exactly (including the `mode == 0` zeroing of the
 * hold features and the direction/basis fallbacks); [eventsForward] is validated against `events.onnx`
 * (sha256 cd839db3…) under ONNX Runtime; [c2Path] against the kernel's own output.
 *
 * Scope: this ports the *kernels and networks*; the stop/resume budget machine that switches modes
 * lives in the planner (a later slice). Provenance/license: ABCurves by Optima Manent, code MIT,
 * datasets CC BY 4.0.
 */
class ContinuousEvents(weights: AbcurvesWeights) {

    // Events network weights, float32, row-major.
    private val enc0W = weights.f32("events.encoder.0.weight")    // [96,32]
    private val enc0B = weights.f32("events.encoder.0.bias")      // [96]
    private val enc2W = weights.f32("events.encoder.2.weight")    // [96,96]
    private val enc2B = weights.f32("events.encoder.2.bias")      // [96]
    private val brakeW = weights.f32("events.brake.weight")       // [176,96]
    private val brakeB = weights.f32("events.brake.bias")         // [176]
    private val freqW = weights.f32("events.frequency.weight")    // [16,96]
    private val freqB = weights.f32("events.frequency.bias")      // [16]
    private val haz0W = weights.f32("events.hazard.0.weight")     // [64,32]
    private val haz0B = weights.f32("events.hazard.0.bias")       // [64]
    private val haz2W = weights.f32("events.hazard.2.weight")     // [32,64]
    private val haz2B = weights.f32("events.hazard.2.bias")       // [32]
    private val haz4W = weights.f32("events.hazard.4.weight")     // [2,32]
    private val haz4B = weights.f32("events.hazard.4.bias")       // [2]

    init {
        require(enc0W.size == 96 * 32 && enc2W.size == 96 * 96) { "events encoder shapes" }
        require(brakeW.size == 176 * 96 && brakeB.size == 176) { "brake must be 176x96 (+176)" }
        require(haz0W.size == 64 * 32 && haz2W.size == 32 * 64 && haz4W.size == 2 * 32) { "hazard shapes" }
    }

    /** raw[22] (float32), context[32] (float32), basis[2,2] row-major (float64). */
    data class EventFeatures(val raw: FloatArray, val context: FloatArray, val basis: DoubleArray)

    /** duration[16], coefficients[16*5*2] row-major, frequency[16], hazard[2] — all float32. */
    data class EventsOutput(
        val duration: FloatArray,
        val coefficients: FloatArray,
        val frequency: FloatArray,
        val hazard: FloatArray,
    ) {
        /** One head's C2 coefficients as a [5*2] row-major slice (float64, for [c2Path]). */
        fun coefficientsOf(head: Int): DoubleArray {
            val out = DoubleArray(BRAKE_COEFFS * DOF)
            for (i in 0 until BRAKE_COEFFS * DOF) out[i] = coefficients[head * BRAKE_COEFFS * DOF + i].toDouble()
            return out
        }
    }

    /**
     * The physical event state. [history]/[target] are row-major `[640,2]`, [position]/[holdTarget]/
     * [holdPosition] are `[2]`, [available] is `[640]` microseconds, [valid]/[motionKnown] are `[640]`.
     * [mode] is the planner mode (0 tracking, 1 braking, 2 holding): mode 0 zeroes the hold features.
     */
    fun eventFeatures(
        history: DoubleArray,
        position: DoubleArray,
        target: DoubleArray,
        available: LongArray,
        valid: BooleanArray,
        motionKnown: BooleanArray,
        cutUs: Long,
        holdAge: Int,
        holdTarget: DoubleArray,
        holdPosition: DoubleArray,
        initialError: Double,
        innovationAge: Int,
        mode: Int,
    ): EventFeatures {
        val n = HISTORY
        val last = n - 1
        // known_context / known masks
        val knownContext = BooleanArray(n)
        val known = BooleanArray(n)
        for (i in 0 until n) {
            val kc = valid[i] && available[i] <= cutUs + offsetsUs(i)
            knownContext[i] = kc
            known[i] = kc && target[i * 2].isFinite() && target[i * 2 + 1].isFinite()
        }
        val latest = known[last]
        val goal = DoubleArray(2)
        if (latest) { goal[0] = target[last * 2]; goal[1] = target[last * 2 + 1] } else { goal[0] = position[0]; goal[1] = position[1] }
        val error = doubleArrayOf(goal[0] - position[0], goal[1] - position[1])
        val distance = norm(error)
        val axis = doubleArrayOf(error[0] / max(distance, 1e-8), error[1] / max(distance, 1e-8))

        val v1 = doubleArrayOf(history[last * 2], history[last * 2 + 1])
        val v8 = meanRange(history, n - 8, n)
        val v32 = meanRange(history, n - 32, n)
        val s1 = norm(v1); val s8 = norm(v8); val s32 = norm(v32)

        // tv[k] for k in 8,32,128
        val tv8 = targetVelocity(goal, target, known, last, latest, 8)
        val tv32 = targetVelocity(goal, target, known, last, latest, 32)
        val tv128 = targetVelocity(goal, target, known, last, latest, 128)
        val ts8 = norm(tv8); val ts32 = norm(tv32); val ts128 = norm(tv128)

        val prevPos = sumRange(history, n - 32, n)
        val previousPosition = doubleArrayOf(position[0] - prevPos[0], position[1] - prevPos[1])
        val growth = if (latest && known[last - 33]) {
            val g33 = doubleArrayOf(target[(last - 33) * 2], target[(last - 33) * 2 + 1])
            (distance - norm(doubleArrayOf(g33[0] - previousPosition[0], g33[1] - previousPosition[1]))) / 32.0
        } else 0.0
        val v16_8 = meanRange(history, n - 16, n - 8)
        val acceleration = doubleArrayOf((v8[0] - v16_8[0]) / 8.0, (v8[1] - v16_8[1]) / 8.0)

        // excursions over g[-128:], changes, age
        val start128 = n - 128
        var excursion = 0.0
        var lastChange = -1
        var knownCount128 = 0
        for (j in 0 until 128) {
            val idx = start128 + j
            val ex = norm(doubleArrayOf(target[idx * 2] - goal[0], target[idx * 2 + 1] - goal[1]))
            val ch = (ex > 1e-8) || !known[idx]
            if (ch) lastChange = j
            if (known[idx]) {
                knownCount128++
                if (ex > excursion) excursion = ex
            }
        }
        val age = if (lastChange >= 0) 127 - lastChange else 128

        var motionKnownSum = 0
        for (i in 0 until n) if (motionKnown[i]) motionKnownSum++

        val raw = FloatArray(RAW_DIM)
        raw[0] = distance.toFloat()
        raw[1] = s1.toFloat()
        raw[2] = s8.toFloat()
        raw[3] = s32.toFloat()
        raw[4] = (s8 / max(s32, 0.005)).toFloat()
        raw[5] = ts32.toFloat()
        raw[6] = ts128.toFloat()
        raw[7] = dot(v8, axis).toFloat()
        raw[8] = kotlin.math.abs(v8[0] * axis[1] - v8[1] * axis[0]).toFloat()
        raw[9] = growth.toFloat()
        raw[10] = (-dot(acceleration, v8) / max(s8, 0.005)).toFloat()
        raw[11] = excursion.toFloat()
        raw[12] = age.toFloat()
        raw[13] = (knownCount128 / 128.0).toFloat()
        raw[14] = if (latest) 1f else 0f
        raw[15] = (motionKnownSum.toDouble() / n).toFloat()
        raw[16] = min(holdAge.toDouble(), 4096.0).toFloat()
        raw[17] = norm(doubleArrayOf(goal[0] - holdTarget[0], goal[1] - holdTarget[1])).toFloat()
        raw[18] = norm(doubleArrayOf(position[0] - holdPosition[0], position[1] - holdPosition[1])).toFloat()
        raw[19] = ts8.toFloat()
        raw[20] = (dot(v8, tv32) / max(s8 * ts32, 1e-8)).toFloat()
        raw[21] = initialError.toFloat()
        if (mode == 0) {
            raw[17] = 0f; raw[18] = 0f; raw[21] = 0f
        }

        // context: like raw but hold_age capped at 256, plus the local-frame extra 10
        val contextRaw = raw.copyOf()
        contextRaw[16] = min(contextRaw[16].toDouble(), 256.0).toFloat()
        val contextGoal = if (knownContext[last]) doubleArrayOf(target[last * 2], target[last * 2 + 1])
                          else doubleArrayOf(position[0], position[1])
        val cError = doubleArrayOf(contextGoal[0] - position[0], contextGoal[1] - position[1])
        val cDistance = norm(cError)
        var direction: DoubleArray
        if (cDistance > 1e-6) {
            direction = doubleArrayOf(cError[0] / max(cDistance, 1e-9), cError[1] / max(cDistance, 1e-9))
        } else {
            direction = doubleArrayOf(v8[0] / max(s8, 1e-9), v8[1] / max(s8, 1e-9))
            if (cDistance <= 1e-6 && s8 <= 1e-6) direction = doubleArrayOf(1.0, 0.0)
        }
        val basis = doubleArrayOf(direction[0], -direction[1], direction[1], direction[0])
        val ctv32 = contextTargetVelocity(contextGoal, target, knownContext, last, 32)
        val ctv128 = contextTargetVelocity(contextGoal, target, knownContext, last, 128)
        val extra = DoubleArray(10)
        val v1b = matVec(basis, v1)
        extra[0] = v1b[0]; extra[1] = v1b[1]
        val ab = matVec(basis, acceleration)
        extra[2] = ab[0] * 8.0; extra[3] = ab[1] * 8.0
        val c0b = matVec(basis, ctv32)
        extra[4] = c0b[0]; extra[5] = c0b[1]
        val c1b = matVec(basis, ctv128)
        extra[6] = c1b[0]; extra[7] = c1b[1]
        val v8b = matVec(basis, v8)
        extra[8] = v8b[1]
        extra[9] = min(2048.0, innovationAge.toDouble()) / 128.0

        val context = FloatArray(CONTEXT_DIM)
        for (i in 0 until RAW_DIM) context[i] = asinh(contextRaw[i].toDouble() / SCALES[i]).toFloat()
        for (i in 0 until 10) context[RAW_DIM + i] = asinh(extra[i]).toFloat()
        return EventFeatures(raw, context, basis)
    }

    /** The events networks: context[32] -> duration[16], coefficients[16,5,2], frequency[16], hazard[2]. */
    fun eventsForward(context: FloatArray): EventsOutput {
        require(context.size == CONTEXT_DIM) { "context must be $CONTEXT_DIM" }
        // encoder: SiLU(enc0 @ context) then SiLU(enc2 @ .)
        val h0 = FloatArray(96)
        for (c in 0 until 96) {
            var acc = enc0B[c]
            for (i in 0 until 32) acc += enc0W[c * 32 + i] * context[i]
            h0[c] = silu(acc)
        }
        val h = FloatArray(96)
        for (c in 0 until 96) {
            var acc = enc2B[c]
            for (i in 0 until 96) acc += enc2W[c * 96 + i] * h0[i]
            h[c] = silu(acc)
        }
        // brake: q[176] -> (16,11); duration = exp(clamp(q0)); coefficients = q[1:]*64 reshaped (5,2)
        val duration = FloatArray(HEADS)
        val coefficients = FloatArray(HEADS * BRAKE_COEFFS * DOF)
        for (k in 0 until HEADS) {
            var q0 = brakeB[k * 11]
            for (i in 0 until 96) q0 += brakeW[(k * 11) * 96 + i] * h[i]
            val clamped = q0.coerceIn(DURATION_MIN.toFloat(), DURATION_MAX.toFloat())
            duration[k] = exp(clamped)
            for (j in 0 until BRAKE_COEFFS * DOF) {
                var qv = brakeB[k * 11 + 1 + j]
                for (i in 0 until 96) qv += brakeW[(k * 11 + 1 + j) * 96 + i] * h[i]
                coefficients[k * BRAKE_COEFFS * DOF + j] = qv * 64f
            }
        }
        // frequency[16]
        val frequency = FloatArray(HEADS)
        for (k in 0 until HEADS) {
            var acc = freqB[k]
            for (i in 0 until 96) acc += freqW[k * 96 + i] * h[i]
            frequency[k] = acc
        }
        // hazard: SiLU(haz0 @ context) -> SiLU(haz2 @ .) -> haz4 @ .
        val z0 = FloatArray(64)
        for (c in 0 until 64) {
            var acc = haz0B[c]
            for (i in 0 until 32) acc += haz0W[c * 32 + i] * context[i]
            z0[c] = silu(acc)
        }
        val z1 = FloatArray(32)
        for (c in 0 until 32) {
            var acc = haz2B[c]
            for (i in 0 until 64) acc += haz2W[c * 64 + i] * z0[i]
            z1[c] = silu(acc)
        }
        val hazard = FloatArray(2)
        for (o in 0 until 2) {
            var acc = haz4B[o]
            for (i in 0 until 32) acc += haz4W[o * 32 + i] * z1[i]
            hazard[o] = acc
        }
        return EventsOutput(duration, coefficients, frequency, hazard)
    }

    /**
     * The finite C2 brake arc (float64): the displacement path over [times] (microseconds offsets) that
     * settles the hand to a stop, given the incoming [velocity]/[acceleration], the chosen head's
     * [duration] (ms) and [coefficients] (`[5,2]` row-major: row 0 is the goal term, rows 1-4 the
     * residual basis). Returns `[times.size, 2]` row-major.
     */
    fun c2Path(
        velocity: DoubleArray,
        acceleration: DoubleArray,
        duration: Double,
        coefficients: DoubleArray,
        times: DoubleArray,
    ): DoubleArray {
        require(coefficients.size == BRAKE_COEFFS * DOF) { "coefficients must be $BRAKE_COEFFS*$DOF" }
        val out = DoubleArray(times.size * 2)
        for (i in times.indices) {
            val s = (times[i] / duration).coerceIn(0.0, 1.0)
            val z = 2 * s - 1
            val s2 = s * s; val s3 = s2 * s
            val om = 1 - s; val om3 = om * om * om
            val envelope = 64.0 * s3 * om3
            val r0 = envelope
            val r1 = envelope * z
            val r2 = envelope * (3 * z * z - 1) / 2
            val r3 = envelope * (5 * z * z * z - 3 * z) / 2
            val carry = s - 6 * s3 + 8 * s3 * s - 3 * s3 * s2
            val acc = 0.5 * s2 * om3
            val goal = 10 * s3 - 15 * s3 * s + 6 * s3 * s2
            val d2 = duration * duration
            for (d in 0 until 2) {
                var residual = r0 * coefficients[(1 + 0) * 2 + d] +
                               r1 * coefficients[(1 + 1) * 2 + d] +
                               r2 * coefficients[(1 + 2) * 2 + d] +
                               r3 * coefficients[(1 + 3) * 2 + d]
                out[i * 2 + d] = carry * duration * velocity[d] +
                                 acc * d2 * acceleration[d] +
                                 goal * coefficients[0 * 2 + d] + residual
            }
        }
        return out
    }

    // ---- helpers ----
    private fun targetVelocity(goal: DoubleArray, target: DoubleArray, known: BooleanArray, last: Int, latest: Boolean, k: Int): DoubleArray {
        return if (latest && known[last - k]) {
            doubleArrayOf((goal[0] - target[(last - k) * 2]) / k, (goal[1] - target[(last - k) * 2 + 1]) / k)
        } else doubleArrayOf(0.0, 0.0)
    }

    private fun contextTargetVelocity(goal: DoubleArray, target: DoubleArray, knownContext: BooleanArray, last: Int, k: Int): DoubleArray {
        return if (knownContext[last] && knownContext[last - k]) {
            doubleArrayOf((goal[0] - target[(last - k) * 2]) / k, (goal[1] - target[(last - k) * 2 + 1]) / k)
        } else doubleArrayOf(0.0, 0.0)
    }

    /** basis (row-major 2x2) applied to a 2-vector, as `v @ basis`: [v0*b00+v1*b10, v0*b01+v1*b11]. */
    private fun matVec(basis: DoubleArray, v: DoubleArray): DoubleArray =
        doubleArrayOf(v[0] * basis[0] + v[1] * basis[2], v[0] * basis[1] + v[1] * basis[3])

    private fun meanRange(history: DoubleArray, from: Int, to: Int): DoubleArray {
        var sx = 0.0; var sy = 0.0
        for (i in from until to) { sx += history[i * 2]; sy += history[i * 2 + 1] }
        val c = (to - from).toDouble()
        return doubleArrayOf(sx / c, sy / c)
    }

    private fun sumRange(history: DoubleArray, from: Int, to: Int): DoubleArray {
        var sx = 0.0; var sy = 0.0
        for (i in from until to) { sx += history[i * 2]; sy += history[i * 2 + 1] }
        return doubleArrayOf(sx, sy)
    }

    private fun norm(v: DoubleArray): Double = sqrt(v[0] * v[0] + v[1] * v[1])
    private fun dot(a: DoubleArray, b: DoubleArray): Double = a[0] * b[0] + a[1] * b[1]
    private fun max(a: Double, b: Double): Double = if (a > b) a else b
    private fun min(a: Double, b: Double): Double = if (a < b) a else b

    private fun silu(x: Float): Float {
        val z = exp(-abs(x))
        val d = 1.0f + z
        val s = if (x >= 0.0f) 1.0f / d else z / d
        return x * s
    }

    private fun abs(x: Float): Float = if (x >= 0f) x else -x

    private fun asinh(x: Double): Double =
        if (x >= 0.0) ln(x + sqrt(x * x + 1.0)) else -ln(-x + sqrt(x * x + 1.0))

    companion object {
        const val HISTORY = ContinuousRuntime.HISTORY_SAMPLES   // 640
        const val RAW_DIM = 22
        const val CONTEXT_DIM = 32
        const val HEADS = 16
        const val BRAKE_COEFFS = 5
        const val DOF = 2
        /** The brake duration clamp bounds (ln(4 ms) .. ln(192 ms)); the head exponentiates inside. */
        const val DURATION_MIN = 1.3862943611198906
        const val DURATION_MAX = 5.2574953720277815
        val SCALES = doubleArrayOf(
            10.0, 0.1, 0.1, 0.1, 1.0, 0.1, 0.1, 0.1, 0.1, 0.1, 0.01,
            10.0, 128.0, 1.0, 1.0, 1.0, 128.0, 10.0, 10.0, 0.1, 1.0, 10.0,
        )
        fun offsetsUs(i: Int): Long = (i - 639) * 1000L
    }
}
