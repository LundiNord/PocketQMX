package de.nyxnord.pocketqmx

import de.nyxnord.pocketqmx.Antenna.Kind
import de.nyxnord.pocketqmx.Antenna.Point
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class AntennaTest {
    /** V-shaped SWR curve with its dip at [resHz] across 40 m. */
    private fun sweep(resHz: Long, minSwr: Double = 1.2) =
        Antenna.sweepPoints(7_002_000, 7_198_000, 21).map { f ->
            Point(f, minSwr + abs(f - resHz) / 40_000.0)
        }

    @Test fun onTarget() {
        val v = Antenna.analyze(sweep(7_100_000), 7_100_000, 20.0)
        assertEquals(Kind.OK, v.kind)
        assertEquals(7_100_000.0, v.resonanceHz!!.toDouble(), 2_000.0)
    }

    @Test fun resonanceLowMeansTooLong() {
        val v = Antenna.analyze(sweep(7_040_000), 7_150_000, 20.0)
        assertEquals(Kind.TOO_LONG, v.kind)
        // 20 m * (1 - 7.040/7.150) = ~0.31 m to cut
        assertEquals(0.31, v.cutMetres!!, 0.03)
    }

    @Test fun resonanceHighMeansTooShort() {
        val v = Antenna.analyze(sweep(7_170_000), 7_050_000, 20.0)
        assertEquals(Kind.TOO_SHORT, v.kind)
        assertTrue(v.cutMetres!! < 0)
    }

    @Test fun dipBelowBand() {
        val pts = Antenna.sweepPoints(7_002_000, 7_198_000, 21).map { Point(it, 1.5 + (it - 7_000_000) / 20_000.0) }
        assertEquals(Kind.BELOW_BAND, Antenna.analyze(pts, 7_100_000, null).kind)
    }

    @Test fun dipAboveBand() {
        val pts = Antenna.sweepPoints(7_002_000, 7_198_000, 21).map { Point(it, 1.5 + (7_200_000 - it) / 20_000.0) }
        assertEquals(Kind.ABOVE_BAND, Antenna.analyze(pts, 7_100_000, null).kind)
    }

    @Test fun shallowDip() = assertEquals(Kind.NO_RESONANCE, Antenna.analyze(sweep(7_100_000, 4.0), 7_100_000, null).kind)

    @Test fun noData() {
        val pts = listOf(Point(7_000_000, null), Point(7_100_000, null), Point(7_200_000, 2.0))
        assertEquals(Kind.NO_DATA, Antenna.analyze(pts, 7_100_000, null).kind)
    }

    @Test fun pointsRounded() {
        val p = Antenna.sweepPoints(7_002_000, 7_198_000, 21)
        assertEquals(21, p.size); assertEquals(7_002_000, p.first()); assertEquals(7_198_000, p.last())
        assertTrue(p.all { it % 100 == 0L })
    }
}
