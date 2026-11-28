package com.liquidaddon.aiming.abcurves

import kotlin.math.max

/**
 * The causal streaming harness for the ABCurves Continuous planner, ported from
 * `_continuous/runtime.py` (`MovementRuntime`). It serves a [ContinuousPlannerPolicy] as a stream of
 * absolute 1 ms position samples in common angular counts, enforcing the causality contract that
 * makes the movement honest:
 *
 * - A 640-sample history of displacements, targets, receipt times and availability masks is kept in
 *   *mirrored* rings, so any chronological 640-window is contiguous without shifting.
 * - The planner commits 32 one-millisecond displacements at a time (`COMMIT_SAMPLES`); a newly
 *   received target can affect the *next* uncommitted plan but never an existing commitment. This is
 *   exactly the reaction-latency behaviour: a target that moves mid-commit is picked up at the next
 *   32 ms boundary, not retroactively.
 * - Target receipts are timestamped and queued; they are installed into the history only once
 *   numerical time reaches their receipt time, so a future target is never exposed early.
 * - With no target, position is preserved and a known zero displacement is appended without
 *   consuming planner randomness.
 * - [advance] returns every newly closed endpoint up to its timestamp; a fractional-millisecond
 *   remainder carries into the next call.
 *
 * Coordinates are common angular counts (x right, y up), 1 count = [COMMON_RADIANS_PER_COUNT] rad;
 * time is an integer microsecond offset. This is numerical inference only — it does not pace output
 * or touch device IO. Single-stream, not thread-safe.
 *
 * Scope: this is the harness. The policy that turns the causal state into 32 displacements (the
 * feature kernel + motor + decode + head selection) is supplied via [ContinuousPlannerPolicy]; the
 * full ABCurves policy is a later slice. The harness itself is unit-tested against a stub policy in
 * `ContinuousRuntimeTest`.
 */
class ContinuousRuntime(
    private val planner: ContinuousPlannerPolicy,
    initialXy: DoubleArray = DoubleArray(2),
    history: DoubleArray? = null,
    val seed: Long = 7,
    private val clockNs: () -> Long = System::nanoTime,
) {
    private val initialXy = checkPosition(initialXy)
    private val initialHistory = checkHistory(history)

    // Mirrored rings: slot `at` and `at + HISTORY_SAMPLES` always hold the same value.
    private val historyRing = DoubleArray(2 * HISTORY_SAMPLES * 2)
    private val targetRing = DoubleArray(2 * HISTORY_SAMPLES * 2)
    private val availableRing = LongArray(2 * HISTORY_SAMPLES)
    private val validRing = BooleanArray(2 * HISTORY_SAMPLES)
    private val motionKnownRing = BooleanArray(2 * HISTORY_SAMPLES)

    private val actions = DoubleArray(COMMIT_SAMPLES * 2)
    private val actionPoints = DoubleArray(COMMIT_SAMPLES * 2)
    private val position = DoubleArray(2)
    private val events = ArrayDeque<Pair<Long, DoubleArray>>()

    private var cursor = 0
    private var pendingIndex = COMMIT_SAMPLES
    private var nowUs = 0L
    private var requestedUs = 0L
    private var lastReceiptUs = -1L
    private var receiptUs = 0L
    private var target: DoubleArray? = null
    private var observed = false
    private var clockOriginNs = 0L

    var freshDecisions = 0
        private set
    var failed = false
        private set

    init {
        reset()
    }

    /** Restart numerical time at zero and repeat/reset the random stream. */
    fun reset(initialXy: DoubleArray? = null, history: DoubleArray? = null, seed: Long? = null) {
        val pos = if (initialXy == null) this.initialXy else checkPosition(initialXy)
        val warm = if (history == null) this.initialHistory else checkHistory(history)
        val rs = seed ?: this.seed
        planner.reset(rs)
        clockOriginNs = clockNs()
        nowUs = 0
        requestedUs = 0
        lastReceiptUs = -1
        receiptUs = 0
        events.clear()
        target = null
        position[0] = pos[0]
        position[1] = pos[1]
        cursor = 0

        historyRing.fill(0.0)
        for (i in 0 until WARM_HISTORY_SAMPLES) {
            val slot = HISTORY_SAMPLES - WARM_HISTORY_SAMPLES + i
            historyRing[slot * 2] = warm[i * 2]
            historyRing[slot * 2 + 1] = warm[i * 2 + 1]
        }
        mirrorHistory()
        targetRing.fill(0.0)
        availableRing.fill(0)
        validRing.fill(false)
        motionKnownRing.fill(false)
        for (i in 0 until WARM_HISTORY_SAMPLES) motionKnownRing[HISTORY_SAMPLES - WARM_HISTORY_SAMPLES + i] = true
        for (slot in 0 until HISTORY_SAMPLES) motionKnownRing[slot + HISTORY_SAMPLES] = motionKnownRing[slot]

        pendingIndex = COMMIT_SAMPLES
        observed = false
        freshDecisions = 0
        failed = false
    }

    private fun mirrorHistory() {
        for (slot in 0 until HISTORY_SAMPLES) {
            historyRing[(slot + HISTORY_SAMPLES) * 2] = historyRing[slot * 2]
            historyRing[(slot + HISTORY_SAMPLES) * 2 + 1] = historyRing[slot * 2 + 1]
        }
    }

    private fun time(value: Long?): Long {
        val v = value ?: ((clockNs() - clockOriginNs) / 1000)
        require(v >= 0) { "time must be a nonnegative microsecond offset" }
        return v
    }

    /** Queue a target and its receipt time, without advancing movement. */
    fun updateTarget(xy: DoubleArray, timestampUs: Long? = null) {
        val at = time(timestampUs)
        require(xy.size == 2 && xy.all { it.isFinite() }) { "target must be a finite pair in common counts" }
        require(at >= max(nowUs, lastReceiptUs)) {
            "target receipts must be monotonic and not precede committed movement"
        }
        events.addLast(at to xy.copyOf())
        lastReceiptUs = at
    }

    private fun arrive() {
        if (events.isEmpty() || events.first().first > nowUs) return
        while (events.isNotEmpty() && events.first().first <= nowUs) {
            val (r, t) = events.removeFirst()
            receiptUs = r
            target = t
        }
        val tg = target ?: return
        val at = (cursor + HISTORY_SAMPLES - 1) % HISTORY_SAMPLES
        setTargetSlot(at, tg, receiptUs, true)
    }

    private fun setTargetSlot(at: Int, value: DoubleArray?, avail: Long, valid: Boolean) {
        val mirror = at + HISTORY_SAMPLES
        val x = value?.get(0) ?: 0.0
        val y = value?.get(1) ?: 0.0
        targetRing[at * 2] = x; targetRing[at * 2 + 1] = y
        targetRing[mirror * 2] = x; targetRing[mirror * 2 + 1] = y
        availableRing[at] = avail; availableRing[mirror] = avail
        validRing[at] = valid; validRing[mirror] = valid
    }

    private fun append(delta: DoubleArray?) {
        val at = cursor
        val mirror = at + HISTORY_SAMPLES
        val dx = delta?.get(0) ?: 0.0
        val dy = delta?.get(1) ?: 0.0
        historyRing[at * 2] = dx; historyRing[at * 2 + 1] = dy
        historyRing[mirror * 2] = dx; historyRing[mirror * 2 + 1] = dy
        setTargetSlot(at, target, if (target == null) 0 else receiptUs, target != null)
        motionKnownRing[at] = true; motionKnownRing[mirror] = true
        cursor = (at + 1) % HISTORY_SAMPLES
    }

    private fun initializeObservation() {
        for (i in 0 until HISTORY_SAMPLES - WARM_HISTORY_SAMPLES) {
            val slot = (cursor + i) % HISTORY_SAMPLES
            val mirror = slot + HISTORY_SAMPLES
            historyRing[slot * 2] = 0.0; historyRing[slot * 2 + 1] = 0.0
            historyRing[mirror * 2] = 0.0; historyRing[mirror * 2 + 1] = 0.0
            targetRing[slot * 2] = 0.0; targetRing[slot * 2 + 1] = 0.0
            targetRing[mirror * 2] = 0.0; targetRing[mirror * 2 + 1] = 0.0
            availableRing[slot] = 0; availableRing[mirror] = 0
            validRing[slot] = false; validRing[mirror] = false
            motionKnownRing[slot] = false; motionKnownRing[mirror] = false
        }
        observed = true
    }

    private fun plan() {
        if (!observed) initializeObservation()
        val start = cursor
        val end = cursor + HISTORY_SAMPLES
        val action = planner.plan(
            historyRing.copyOfRange(start * 2, end * 2),
            position.copyOf(),
            targetRing.copyOfRange(start * 2, end * 2),
            availableRing.copyOfRange(start, end),
            validRing.copyOfRange(start, end),
            motionKnownRing.copyOfRange(start, end),
            nowUs,
        )
        require(action.size == COMMIT_SAMPLES * 2 && action.all { it.isFinite() }) {
            "policy returned a nonfinite or incomplete action"
        }
        action.copyInto(actions)
        // Rebase absolute positions on each 8 ms public slice, as the reference does, to avoid drift.
        var ox = position[0]
        var oy = position[1]
        var offset = 0
        while (offset < COMMIT_SAMPLES) {
            var cx = 0.0
            var cy = 0.0
            for (i in 0 until 8) {
                cx += actions[(offset + i) * 2]
                cy += actions[(offset + i) * 2 + 1]
                actionPoints[(offset + i) * 2] = ox + cx
                actionPoints[(offset + i) * 2 + 1] = oy + cy
            }
            ox = actionPoints[(offset + 7) * 2]
            oy = actionPoints[(offset + 7) * 2 + 1]
            offset += 8
        }
        require(actionPoints.all { it.isFinite() }) { "nonfinite absolute action path" }
        pendingIndex = 0
        freshDecisions++
    }

    /**
     * Return every newly closed 1 ms endpoint up to [timestampUs] (or elapsed monotonic time if
     * null). A call needing a fresh plan computes it synchronously before returning its first point.
     */
    fun advance(timestampUs: Long? = null): AdvanceResult {
        check(!failed) { "runtime has failed; reset before advancing" }
        val until = time(timestampUs)
        require(until >= requestedUs) { "advance clock must be monotonic" }
        requestedUs = until
        val count = ((until - nowUs) / SAMPLE_US).toInt()
        val points = DoubleArray(count * 2)
        val times = LongArray(count) { nowUs + (it + 1) * SAMPLE_US }
        arrive()
        for (outputAt in 0 until count) {
            if (pendingIndex == COMMIT_SAMPLES) {
                if (target == null) {
                    append(null)
                    nowUs += SAMPLE_US
                    arrive()
                    points[outputAt * 2] = position[0]
                    points[outputAt * 2 + 1] = position[1]
                    continue
                }
                try {
                    plan()
                } catch (e: Exception) {
                    failed = true
                    throw RuntimeFailure("policy action failed: ${e.message}", nowUs,
                        times.copyOf(outputAt), points.copyOf(outputAt * 2), e)
                }
            }
            val at = pendingIndex
            position[0] = actionPoints[at * 2]
            position[1] = actionPoints[at * 2 + 1]
            append(doubleArrayOf(actions[at * 2], actions[at * 2 + 1]))
            pendingIndex++
            nowUs += SAMPLE_US
            arrive()
            points[outputAt * 2] = position[0]
            points[outputAt * 2 + 1] = position[1]
        }
        return AdvanceResult(times, points)
    }

    /** An independent copy of the latest committed absolute position. */
    fun currentXy(): DoubleArray = position.copyOf()

    /**
     * Reconcile the planner's own position with a rotation that was actually executed — for instance
     * after the aim engine clamped a step to MaxSpeed or snapped it to the mouse-count lattice, so the
     * real camera no longer sits exactly where the plan intended. Only where the planner believes it
     * stands is updated; the causal ring and the clock are untouched, so the next plan continues from
     * the real rotation while the history still records what was actually executed. Mirrors
     * [ProDmpAimDriver.syncTo].
     */
    fun reconcile(x: Double, y: Double) {
        require(x.isFinite() && y.isFinite()) { "reconcile position must be finite (in common counts)" }
        position[0] = x
        position[1] = y
    }

    /** The runtime's current causal clock, in microseconds since the last [reset]. */
    val timeUs: Long get() = nowUs

    /** Whether the next emitted point requires a fresh policy decision. */
    fun needsPlan(): Boolean {
        val hasTarget = target != null || (events.isNotEmpty() && events.first().first <= nowUs)
        return pendingIndex == COMMIT_SAMPLES && hasTarget
    }

    /** Alias for [freshDecisions] (32 ms plans, excluding buffer reads). */
    fun decisions(): Int = freshDecisions

    companion object {
        const val COMMON_RADIANS_PER_COUNT = 0.0003509487083280618
        const val SAMPLE_US = 1000L
        const val COMMIT_SAMPLES = 32
        const val HISTORY_SAMPLES = 640
        const val WARM_HISTORY_SAMPLES = 160

        fun checkPosition(value: DoubleArray): DoubleArray {
            require(value.size == 2 && value.all { it.isFinite() }) { "position must be a finite pair in common counts" }
            return value.copyOf()
        }

        fun checkHistory(value: DoubleArray?): DoubleArray {
            val h = value ?: DoubleArray(WARM_HISTORY_SAMPLES * 2)
            require(h.size == WARM_HISTORY_SAMPLES * 2 && h.all { it.isFinite() }) {
                "history must contain 160 finite displacement pairs"
            }
            return h.copyOf()
        }
    }
}

/** The internal boundary between streaming and the stateful planner. Inputs are chronological windows. */
interface ContinuousPlannerPolicy {
    fun reset(seed: Long)

    /**
     * @param history  640×2 chronological displacements (common counts), flattened row-major
     * @param position current absolute position [2]
     * @param target   640×2 target history, flattened row-major
     * @param available 640 receipt timestamps (µs) per target slot
     * @param valid     640 mask: a target was known at that slot
     * @param motionKnown 640 mask: motion was observed at that slot
     * @param nowUs     current numerical time
     * @return exactly 32 one-millisecond displacements, flattened [32*2]
     */
    fun plan(
        history: DoubleArray,
        position: DoubleArray,
        target: DoubleArray,
        available: LongArray,
        valid: BooleanArray,
        motionKnown: BooleanArray,
        nowUs: Long,
    ): DoubleArray
}

/** One [ContinuousRuntime.advance] result: closed endpoint times and absolute positions. */
class AdvanceResult(val timeUs: LongArray, val xy: DoubleArray) {
    val count: Int get() = timeUs.size
    fun point(i: Int): Pair<Double, Double> = xy[i * 2] to xy[i * 2 + 1]
}

/** A failed plan plus the complete output committed before the failure. */
class RuntimeFailure(
    message: String,
    val atUs: Long,
    val partialTimeUs: LongArray,
    val partialXy: DoubleArray,
    cause: Throwable?,
) : RuntimeException(message, cause)
