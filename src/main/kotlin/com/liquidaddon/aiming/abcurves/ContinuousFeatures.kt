package com.liquidaddon.aiming.abcurves

import kotlin.math.ln
import kotlin.math.sinh
import kotlin.math.sqrt

/**
 * The physical feature kernel of the ABCurves Continuous planner, ported from `_continuous/kernels.py`
 * (`motor_features` + `motor_dynamics`, NumPy backend). It turns the runtime's causal state — 640 ms
 * of displacements, targets, receipt times and availability/motion masks, plus the current position —
 * into the exact fixed inputs the learned motor consumes: `coarse[70,9]`, `fine[54]`, `dynamics[8]`.
 *
 * This is the input side that was missing after slices 3-5: with it, a causal aim state can actually
 * drive [ContinuousMotor]. It is pure physical preprocessing (no learned layers); the deliberate
 * float32/float64 boundaries of the source are preserved — observation accumulation in float64, the
 * motor-facing arrays in float32, and the dynamics' error direction computed in float64 then cast.
 *
 * Faithfulness notes:
 * - `known[i] = valid[i] && available[i] <= cutUs + (i-639)*1000`: each slot is tested against its
 *   own physical time, so a target receipt only becomes visible once numerical time reaches it.
 * - `points` reconstructs past absolute positions backward from the current one
 *   (`position + cumsum(motion) - sum(motion)`), and `rel` is the asinh-scaled goal-minus-position
 *   error, zeroed where the slot is not both known and motion-known.
 * - `coarse` pools motion into 30×16-sample and 40×4-sample blocks, gathers `rel`/`tv`/`known` at the
 *   fixed 70-index set, and carries block coverage and width; `fine` is the last-16-sample detail.
 * - `dynamics` is MC-A's smooth physical-direction feature (current velocity, gated acceleration, and
 *   the relative/acceleration projections on the error direction and its normal).
 *
 * Validated in `ContinuousFeaturesTest` against `coarse`/`fine`/`dynamics` produced by ABCurves' own
 * `kernels.motor_features` on three causal states (prewarm, warm tracking, random masks).
 *
 * Provenance/license: derived from ABCurves by Optima Manent, code MIT, datasets CC BY 4.0.
 */
class ContinuousFeatures {

    /** The motor-facing feature bundle for one causal state. */
    class MotorFeatures(
        val coarse: FloatArray, // [70*9] row-major
        val fine: FloatArray,   // [54]
        val dynamics: FloatArray, // [8]
    ) {
        init {
            require(coarse.size == TOKENS * COARSE_DIM) { "coarse must be $TOKENS*$COARSE_DIM" }
            require(fine.size == FINE_DIM) { "fine must be $FINE_DIM" }
            require(dynamics.size == DYNAMICS_DIM) { "dynamics must be $DYNAMICS_DIM" }
        }
    }

    /**
     * @param history    640×2 chronological displacements (common counts), flattened row-major
     * @param position   current absolute position [2]
     * @param target     640×2 target history, flattened row-major
     * @param available  640 receipt timestamps (µs) per slot
     * @param valid      640 mask: a target was recorded at that slot
     * @param motionKnown 640 mask: motion was observed at that slot
     * @param cutUs      numerical time of the last slot
     */
    fun motorFeatures(
        history: DoubleArray,
        position: DoubleArray,
        target: DoubleArray,
        available: LongArray,
        valid: BooleanArray,
        motionKnown: BooleanArray,
        cutUs: Long,
    ): MotorFeatures {
        require(history.size == HISTORY * 2 && target.size == HISTORY * 2) { "history/target must be 640x2" }
        require(position.size == 2) { "position must be a pair" }
        require(available.size == HISTORY && valid.size == HISTORY && motionKnown.size == HISTORY) {
            "masks must be 640"
        }

        val known = BooleanArray(HISTORY)
        for (i in 0 until HISTORY) {
            known[i] = valid[i] && available[i] <= cutUs + offsetsUs[i]
        }
        val motion = DoubleArray(HISTORY * 2)
        val goal = DoubleArray(HISTORY * 2)
        for (i in 0 until HISTORY) {
            if (motionKnown[i]) {
                motion[i * 2] = history[i * 2]
                motion[i * 2 + 1] = history[i * 2 + 1]
            }
            if (known[i]) {
                goal[i * 2] = target[i * 2]
                goal[i * 2 + 1] = target[i * 2 + 1]
            }
        }
        // target velocity tv[i] = (goal[i]-goal[i-32])/32 where both known, else 0; tv[0..31]=0
        val tv = DoubleArray(HISTORY * 2)
        for (i in 32 until HISTORY) {
            if (known[i] && known[i - 32]) {
                tv[i * 2] = (goal[i * 2] - goal[(i - 32) * 2]) / 32.0
                tv[i * 2 + 1] = (goal[i * 2 + 1] - goal[(i - 32) * 2 + 1]) / 32.0
            }
        }
        // points[i] = position + cumsum(motion)[i] - sum(motion)
        val total0 = motion.filterIndexed { idx, _ -> idx % 2 == 0 }.sum()
        val total1 = motion.filterIndexed { idx, _ -> idx % 2 == 1 }.sum()
        val points = DoubleArray(HISTORY * 2)
        var run0 = 0.0
        var run1 = 0.0
        for (i in 0 until HISTORY) {
            run0 += motion[i * 2]
            run1 += motion[i * 2 + 1]
            points[i * 2] = position[0] + run0 - total0
            points[i * 2 + 1] = position[1] + run1 - total1
        }
        val rel = DoubleArray(HISTORY * 2)
        for (i in 0 until HISTORY) {
            if (known[i] && motionKnown[i]) {
                rel[i * 2] = asinh((goal[i * 2] - points[i * 2]) / POSITION_SCALE)
                rel[i * 2 + 1] = asinh((goal[i * 2 + 1] - points[i * 2 + 1]) / POSITION_SCALE)
            }
        }

        val coarse = FloatArray(TOKENS * COARSE_DIM)
        // cols 0:2 motion block means / velocity scale; col 7 coverage; col 8 width
        for (r in 0 until 30) {
            var s0 = 0.0; var s1 = 0.0; var mk = 0.0
            for (j in 0 until 16) {
                val slot = r * 16 + j
                s0 += motion[slot * 2]; s1 += motion[slot * 2 + 1]
                if (motionKnown[slot]) mk += 1.0
            }
            coarse[r * 9 + 0] = (s0 / 16.0 / VELOCITY_SCALE).toFloat()
            coarse[r * 9 + 1] = (s1 / 16.0 / VELOCITY_SCALE).toFloat()
            coarse[r * 9 + 7] = (mk / 16.0).toFloat()
            coarse[r * 9 + 8] = 1.0f
        }
        for (r in 30 until 70) {
            val b = r - 30
            var s0 = 0.0; var s1 = 0.0; var mk = 0.0
            for (j in 0 until 4) {
                val slot = 480 + b * 4 + j
                s0 += motion[slot * 2]; s1 += motion[slot * 2 + 1]
                if (motionKnown[slot]) mk += 1.0
            }
            coarse[r * 9 + 0] = (s0 / 4.0 / VELOCITY_SCALE).toFloat()
            coarse[r * 9 + 1] = (s1 / 4.0 / VELOCITY_SCALE).toFloat()
            coarse[r * 9 + 7] = (mk / 4.0).toFloat()
            coarse[r * 9 + 8] = 0.25f
        }
        // cols 2:6 gathered at the fixed index set
        for (t in 0 until TOKENS) {
            val idx = index[t]
            coarse[t * 9 + 2] = rel[idx * 2].toFloat()
            coarse[t * 9 + 3] = rel[idx * 2 + 1].toFloat()
            coarse[t * 9 + 4] = (tv[idx * 2] / VELOCITY_SCALE).toFloat()
            coarse[t * 9 + 5] = (tv[idx * 2 + 1] / VELOCITY_SCALE).toFloat()
            coarse[t * 9 + 6] = if (known[idx]) 1.0f else 0.0f
        }

        val fine = FloatArray(FINE_DIM)
        for (j in 0 until 16) {
            val slot = HISTORY - 16 + j
            fine[j * 2 + 0] = (motion[slot * 2] / VELOCITY_SCALE).toFloat()
            fine[j * 2 + 1] = (motion[slot * 2 + 1] / VELOCITY_SCALE).toFloat()
            fine[32 + j] = if (motionKnown[slot]) 1.0f else 0.0f
        }
        val last = HISTORY - 1
        if (known[last]) {
            fine[48] = asinh((goal[last * 2] - position[0]) / POSITION_SCALE).toFloat()
            fine[49] = asinh((goal[last * 2 + 1] - position[1]) / POSITION_SCALE).toFloat()
        }
        fine[50] = (tv[last * 2] / VELOCITY_SCALE).toFloat()
        fine[51] = (tv[last * 2 + 1] / VELOCITY_SCALE).toFloat()
        fine[52] = if (known[last]) 1.0f else 0.0f
        var mkSum = 0.0
        for (i in 0 until HISTORY) if (motionKnown[i]) mkSum += 1.0
        fine[53] = (mkSum / HISTORY).toFloat()

        return MotorFeatures(coarse, fine, motorDynamics(fine))
    }

    /** MC-A's smooth physical-direction feature, including the source's float32 boundaries. */
    fun motorDynamics(fine: FloatArray): FloatArray {
        require(fine.size == FINE_DIM) { "fine must be $FINE_DIM" }
        val vs = VELOCITY_SCALE.toFloat()
        val current0 = fine[30]
        val current1 = fine[31]
        var a0 = 0f; var a1 = 0f
        for (k in 12..15) { a0 += fine[k * 2]; a1 += fine[k * 2 + 1] }
        a0 /= 4f; a1 /= 4f
        var b0 = 0f; var b1 = 0f
        for (k in 8..11) { b0 += fine[k * 2]; b1 += fine[k * 2 + 1] }
        b0 /= 4f; b1 /= 4f
        var acc0 = (a0 - b0) * vs / 4f
        var acc1 = (a1 - b1) * vs / 4f
        var allKnown = true
        for (i in 40..47) if (!(fine[i] > 0.5f)) allKnown = false
        if (!allKnown) { acc0 = 0f; acc1 = 0f }
        acc0 /= 0.25f; acc1 /= 0.25f

        val e0 = sinh(fine[48].toDouble()) * POSITION_SCALE
        val e1 = sinh(fine[49].toDouble()) * POSITION_SCALE
        val norm = sqrt(e0 * e0 + e1 * e1 + 100.0)
        var dir0 = (e0 / norm).toFloat()
        var dir1 = (e1 / norm).toFloat()
        if (fine[52] <= 0.5f) { dir0 = 0f; dir1 = 0f }
        val nor0 = -dir1
        val nor1 = dir0
        val rel0 = current0 - fine[50]
        val rel1 = current1 - fine[51]

        val out = FloatArray(DYNAMICS_DIM)
        out[0] = current0; out[1] = current1
        out[2] = acc0; out[3] = acc1
        out[4] = rel0 * dir0 + rel1 * dir1
        out[5] = rel0 * nor0 + rel1 * nor1
        out[6] = acc0 * dir0 + acc1 * dir1
        out[7] = acc0 * nor0 + acc1 * nor1
        return out
    }

    /** Stable asinh, matching NumPy's arcsinh to float64 rounding. */
    private fun asinh(x: Double): Double =
        if (x >= 0.0) ln(x + sqrt(x * x + 1.0)) else -ln(-x + sqrt(x * x + 1.0))

    companion object {
        const val HISTORY = ContinuousRuntime.HISTORY_SAMPLES // 640
        const val TOKENS = 70
        const val COARSE_DIM = 9
        const val FINE_DIM = 54
        const val DYNAMICS_DIM = 8
        const val VELOCITY_SCALE = 1.1982087601807259
        const val POSITION_SCALE = 81.73350722609987

        /** Slot i's physical time is cutUs + offsetsUs[i]; the last slot is at cutUs. */
        private val offsetsUs = LongArray(HISTORY) { (it - (HISTORY - 1)).toLong() * 1000L }

        /** The fixed 70-index gather set: arange(15,480,16) ++ arange(483,640,4). */
        private val index = IntArray(TOKENS).also {
            var p = 0
            var v = 15
            while (v < 480) { it[p++] = v; v += 16 }
            v = 483
            while (v < 640) { it[p++] = v; v += 4 }
        }
    }
}
