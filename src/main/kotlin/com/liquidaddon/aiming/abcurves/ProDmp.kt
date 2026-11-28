package com.liquidaddon.aiming.abcurves

import kotlin.math.abs
import kotlin.math.exp

/**
 * The ProDMP trajectory generator, ported faithfully from ABCurves' `prodmp.py`.
 *
 * Provenance and license: derived from [ABCurves](https://github.com/optima-manent/ABCurves)
 * by Optima Manent, MIT License (the code) with movement datasets under CC BY 4.0. The
 * representation is ProDMP — *A Unified Perspective on Dynamic and Probabilistic Movement
 * Primitives*, Li et al., arXiv:2210.01531. Changes from the original: this is a Kotlin/JVM
 * transliteration of the **generation** path only (the imitation/fit path is training-side and
 * is not ported), with `double` standing in for the original `float64`.
 *
 * What this slice is, and is not. This is the motion-primitive core of the ABCurves aim port:
 * given a boundary state `(y_b, ydot_b)`, a per-DoF weight vector `w_g` (the forcing weights
 * plus a goal coefficient) and a duration, it returns the position path
 *
 *     y(t) = xi1(t) * y_b + xi2(t) * ydot_b + H(t) . w_g,      t = 1 .. duration, tau = duration
 *
 * a critically-damped (beta = alpha / 4) spring whose shape `H` is a fixed RBF basis and whose
 * endpoint converges to the goal carried in the last row of `w_g`. With `goalMode = "target"`
 * that last row is overwritten by a supplied goal, so the path homes to a known target — a
 * human-like, decelerating approach — **without** any neural network. That makes this class the
 * testable foundation of "the way of aiming": the learned GRU motor that *proposes* `w_g`, the
 * planner loop, the 1 kHz streaming and the Minecraft hand-mode wiring are later slices and are
 * **not** here.
 *
 * The basis is precomputed once on a normalized-time grid and sampled by linear interpolation,
 * exactly as the original does, so the numbers match the reference to float64 rounding (see
 * `ProDmpTest`, cross-checked against ABCurves' own `prodmp.py`).
 */
class ProDmpConfig(
    val nBasis: Int = 20,
    val alpha: Double = 25.0,
    val alphaPhase: Double = 3.0,
    val basisWidthScale: Double = 1.0,
    val gridPoints: Int = 2000,
) {
    init {
        require(nBasis >= 2) { "nBasis must be >= 2" }
        require(alpha > 0 && alphaPhase > 0) { "alpha and alphaPhase must be positive" }
        require(gridPoints >= 16) { "gridPoints must be >= 16" }
    }
}

class ProDmp(val config: ProDmpConfig = ProDmpConfig()) {

    private val nBasis = config.nBasis
    private val alpha = config.alpha
    private val halfAlpha = alpha / 2.0

    /** Length of `w_g` per DoF: the forcing weights plus the goal coefficient. */
    val nWeights: Int get() = nBasis + 1

    // Precomputed normalized-time grids, [G][nWeights].
    private val sGrid: DoubleArray
    private val phiGrid: Array<DoubleArray>
    private val dphiGrid: Array<DoubleArray>

    init {
        val g = config.gridPoints + 1
        val n = nBasis
        sGrid = DoubleArray(g) { it.toDouble() / config.gridPoints }
        val phase = DoubleArray(g) { exp(-alphaPhaseGrid(it)) }
        val centers = DoubleArray(n) { exp(-config.alphaPhase * (it.toDouble() / (n - 1))) }
        val widths = DoubleArray(n)
        for (j in 0 until n - 1) {
            val sp = centers[j + 1] - centers[j]
            widths[j] = 1.0 / maxOf(sp * sp, EPS)
        }
        widths[n - 1] = widths[n - 2]
        for (j in 0 until n) widths[j] *= config.basisWidthScale

        // forcing[i][j] = phase[i] * normalized-RBF[i][j]
        val forcing = Array(g) { DoubleArray(n) }
        for (i in 0 until g) {
            var sum = 0.0
            val rbf = DoubleArray(n)
            for (j in 0 until n) {
                val d = phase[i] - centers[j]
                rbf[j] = exp(-widths[j] * d * d)
                sum += rbf[j]
            }
            if (sum < EPS) sum = EPS
            for (j in 0 until n) forcing[i][j] = phase[i] * (rbf[j] / sum)
        }

        val ea = DoubleArray(g) { exp(halfAlpha * sGrid[it]) }
        val em = DoubleArray(g) { exp(-halfAlpha * sGrid[it]) }
        val p1 = cumulativeTrapezoid(g, n) { i, j -> (sGrid[i] * ea[i]) * forcing[i][j] }
        val p2 = cumulativeTrapezoid(g, n) { i, j -> ea[i] * forcing[i][j] }

        phiGrid = Array(g) { DoubleArray(nWeights) }
        dphiGrid = Array(g) { DoubleArray(nWeights) }
        for (i in 0 until g) {
            val s = sGrid[i]
            for (j in 0 until n) {
                phiGrid[i][j] = (s * em[i]) * p2[i][j] - em[i] * p1[i][j]
                dphiGrid[i][j] = em[i] * ((1.0 - halfAlpha * s) * p2[i][j] + halfAlpha * p1[i][j])
            }
            phiGrid[i][n] = 1.0 - em[i] * (1.0 + halfAlpha * s)
            dphiGrid[i][n] = (halfAlpha * halfAlpha) * s * em[i]
        }
    }

    private fun alphaPhaseGrid(i: Int) = config.alphaPhase * sGrid[i]

    /** Linear interpolation of every grid column at the normalized times [s] (np.interp semantics). */
    private fun basisAt(s: DoubleArray): Pair<Array<DoubleArray>, Array<DoubleArray>> {
        val phi = Array(s.size) { DoubleArray(nWeights) }
        val dphi = Array(s.size) { DoubleArray(nWeights) }
        for (i in s.indices) {
            for (j in 0 until nWeights) {
                phi[i][j] = interp(s[i], sGrid, phiGrid, j)
                dphi[i][j] = interp(s[i], sGrid, dphiGrid, j)
            }
        }
        return phi to dphi
    }

    /**
     * Positions at times `t = 1 .. duration` for weights [wG] of shape `[nWeights][dof]`.
     *
     * @param goalMode `"target"` overwrites the goal coefficient (last row of [wG]) with [goal],
     *   so the path homes to a known target; `"learned"` keeps the supplied last row.
     * @param yB boundary position at `t = 0`; `null` is the zero vector.
     */
    fun generate(
        wG: Array<DoubleArray>,
        ydotB: DoubleArray,
        duration: Int,
        yB: DoubleArray? = null,
        goal: DoubleArray? = null,
        goalMode: String = "learned",
    ): Array<DoubleArray> {
        val dof = wG[0].size
        val w = Array(nWeights) { r -> wG[r].copyOf() }
        require(w.size == nWeights) { "w_g must have $nWeights rows, got ${w.size}" }
        if (goalMode == "target") {
            requireNotNull(goal) { "goalMode='target' requires a goal vector" }
            w[nWeights - 1] = asDof(goal, dof)
        }
        val tau = duration.toDouble()
        val t = DoubleArray(duration) { (it + 1).toDouble() }
        val yBv = if (yB == null) DoubleArray(dof) else asDof(yB, dof)
        val ydotBv = asDof(ydotB, dof)
        return evaluate(t, w, tau, ydotBv, yBv, 0.0)
    }

    /** The B-relative delta stream; its cumulative sum reproduces [generate]. */
    fun generateDeltas(
        wG: Array<DoubleArray>,
        ydotB: DoubleArray,
        duration: Int,
        yB: DoubleArray? = null,
        goal: DoubleArray? = null,
        goalMode: String = "learned",
    ): Array<DoubleArray> {
        val pos = generate(wG, ydotB, duration, yB, goal, goalMode)
        val dof = pos[0].size
        val start = if (yB == null) DoubleArray(dof) else asDof(yB, dof)
        val out = Array(duration) { DoubleArray(dof) }
        for (i in 0 until duration) {
            for (k in 0 until dof) {
                val prev = if (i == 0) start[k] else pos[i - 1][k]
                out[i][k] = pos[i][k] - prev
            }
        }
        return out
    }

    private fun evaluate(
        t: DoubleArray,
        wG: Array<DoubleArray>,
        tau: Double,
        ydotB: DoubleArray,
        yB: DoubleArray,
        tB: Double,
    ): Array<DoubleArray> {
        val dof = yB.size
        val (xi1, xi2, h) = components(t, tau, tB)
        val out = Array(t.size) { DoubleArray(dof) }
        for (i in t.indices) {
            for (k in 0 until dof) {
                var acc = xi1[i] * yB[k] + xi2[i] * ydotB[k]
                for (j in 0 until nWeights) acc += h[i][j] * wG[j][k]
                out[i][k] = acc
            }
        }
        return out
    }

    private data class Components(val xi1: DoubleArray, val xi2: DoubleArray, val h: Array<DoubleArray>)

    private fun components(t: DoubleArray, tau: Double, tB: Double): Components {
        val a = alpha / (2.0 * tau)
        // boundary scalars at t_b
        val eb = exp(-a * tB)
        val y1b = eb
        val y2b = tB * eb
        val yd1b = -a * eb
        val yd2b = eb * (1.0 - a * tB)
        var det = y1b * yd2b - y2b * yd1b
        if (abs(det) < EPS) det = if (det >= 0) EPS else -EPS

        val s = DoubleArray(t.size) { t[it] / tau }
        val (phiT, _) = basisAt(s)
        val (phiB, dphiB) = basisAt(doubleArrayOf(tB / tau))
        val xi1 = DoubleArray(t.size)
        val xi2 = DoubleArray(t.size)
        val h = Array(t.size) { DoubleArray(nWeights) }
        for (i in t.indices) {
            val e = exp(-a * t[i])
            val y1 = e
            val y2 = t[i] * e
            xi1[i] = (yd2b * y1 - yd1b * y2) / det
            xi2[i] = (y1b * y2 - y2b * y1) / det
            val xi3 = -xi1[i]
            val xi4 = -xi2[i]
            for (j in 0 until nWeights) {
                h[i][j] = phiT[i][j] + xi3 * phiB[0][j] + xi4 * (dphiB[0][j] / tau)
            }
        }
        return Components(xi1, xi2, h)
    }

    private fun asDof(value: DoubleArray, dof: Int): DoubleArray {
        val v = value.copyOf()
        require(v.size == dof || v.size == 1) { "expected $dof DoF, got ${v.size}" }
        return if (v.size == 1) DoubleArray(dof) { v[0] } else v
    }

    private fun cumulativeTrapezoid(g: Int, n: Int, y: (Int, Int) -> Double): Array<DoubleArray> {
        val out = Array(g) { DoubleArray(n) }
        for (j in 0 until n) {
            var acc = 0.0
            var prevY = y(0, j)
            out[0][j] = 0.0
            for (i in 1 until g) {
                val dx = sGrid[i] - sGrid[i - 1]
                val curY = y(i, j)
                acc += 0.5 * (curY + prevY) * dx
                out[i][j] = acc
                prevY = curY
            }
        }
        return out
    }

    private fun interp(x: Double, xs: DoubleArray, ys: Array<DoubleArray>, col: Int): Double {
        val last = xs.size - 1
        if (x <= xs[0]) return ys[0][col]
        if (x >= xs[last]) return ys[last][col]
        var lo = 0
        var hi = last
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (xs[mid] <= x) lo = mid else hi = mid
        }
        val span = xs[hi] - xs[lo]
        val frac = if (span == 0.0) 0.0 else (x - xs[lo]) / span
        return ys[lo][col] + (ys[hi][col] - ys[lo][col]) * frac
    }

    companion object {
        private const val EPS = 1e-9
    }
}
