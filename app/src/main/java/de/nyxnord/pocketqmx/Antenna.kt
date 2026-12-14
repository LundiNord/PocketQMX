package de.nyxnord.pocketqmx

import kotlin.math.abs

/** Analysis of an SWR sweep for trimming an end-fed (e.g. EFHW) antenna. */
object Antenna {

    data class Point(val hz: Long, val swr: Double?)

    enum class Kind { OK, TOO_LONG, TOO_SHORT, BELOW_BAND, ABOVE_BAND, NO_RESONANCE, NO_DATA }

    data class Verdict(
        val kind: Kind,
        val resonanceHz: Long? = null,
        val minSwr: Double? = null,
        /** Positive: cut this much off. Negative: add this much. Null if no length was given. */
        val cutMetres: Double? = null,
    )

    /** Resonance within this fraction of the target counts as on target (0.5 % = 35 kHz on 40 m). */
    const val TOLERANCE = 0.005

    /** Above this, the dip is too shallow to call a resonance (matching or counterpoise problem). */
    const val MAX_USEFUL_SWR = 3.0

    fun analyze(points: List<Point>, targetHz: Long, lengthMetres: Double?): Verdict {
        val valid = points.filter { it.swr != null }.sortedBy { it.hz }
        if (valid.size < 3) return Verdict(Kind.NO_DATA)
        val i = valid.indices.minBy { valid[it].swr!! }
        val min = valid[i].swr!!
        val res = refine(valid, i)

        // Lowest SWR at the edge of the sweep: the real resonance is outside the band.
        if (i == 0) return Verdict(Kind.BELOW_BAND, res, min, null)
        if (i == valid.lastIndex) return Verdict(Kind.ABOVE_BAND, res, min, null)
        if (min > MAX_USEFUL_SWR) return Verdict(Kind.NO_RESONANCE, res, min, null)

        // Resonant frequency scales with 1/length: L_new = L * f_res / f_target.
        val cut = lengthMetres?.let { it - it * res.toDouble() / targetHz }
        val off = (res - targetHz).toDouble() / targetHz
        val kind = when {
            abs(off) <= TOLERANCE -> Kind.OK
            off < 0 -> Kind.TOO_LONG
            else -> Kind.TOO_SHORT
        }
        return Verdict(kind, res, min, cut)
    }

    /** Parabola through the minimum and its neighbours, for a resonance between sweep points. */
    private fun refine(p: List<Point>, i: Int): Long {
        if (i == 0 || i == p.lastIndex) return p[i].hz
        val x0 = p[i - 1].hz.toDouble(); val y0 = p[i - 1].swr!!
        val x1 = p[i].hz.toDouble(); val y1 = p[i].swr!!
        val x2 = p[i + 1].hz.toDouble(); val y2 = p[i + 1].swr!!
        val denom = (x0 - x1) * (x0 - x2) * (x1 - x2)
        if (denom == 0.0) return p[i].hz
        val a = (x2 * (y1 - y0) + x1 * (y0 - y2) + x0 * (y2 - y1)) / denom
        val b = (x2 * x2 * (y0 - y1) + x1 * x1 * (y2 - y0) + x0 * x0 * (y1 - y2)) / denom
        if (a <= 0) return p[i].hz
        val x = -b / (2 * a)
        return x.coerceIn(x0, x2).toLong()
    }

    /** Sweep frequencies across [low, high], rounded to 100 Hz. */
    fun sweepPoints(low: Long, high: Long, steps: Int): List<Long> =
        (0 until steps).map { k -> ((low + (high - low) * k / (steps - 1)) / 100) * 100 }
}
