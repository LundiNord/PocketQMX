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

    @Test fun flatLowSwrIsNotAnEdgeResonance() {
        // dummy load: every reading identical; used to come out as "much too long"
        val pts = Antenna.sweepPoints(7_002_000, 7_198_000, 21).map { Point(it, 1.0) }
        assertEquals(Kind.FLAT, Antenna.analyze(pts, 7_100_000, 20.0).kind)
    }

    @Test fun flatHighSwrIsFlat() {
        val pts = Antenna.sweepPoints(7_002_000, 7_198_000, 21).map { Point(it, 9.0 + (it % 200) / 10_000.0) }
        assertEquals(Kind.FLAT, Antenna.analyze(pts, 7_100_000, null).kind)
    }

    @Test fun tiedMinimaUseTheMiddleOfThePlateau() {
        val f = Antenna.sweepPoints(7_002_000, 7_198_000, 21)
        // flat 1.10 bottom over points 8..12 (centre = 10), rising steeply on both sides
        val pts = f.mapIndexed { i, hz -> Point(hz, if (i in 8..12) 1.10 else 1.10 + 0.5 * minOf(abs(i - 8), abs(i - 12))) }
        val v = Antenna.analyze(pts, f[10], null)
        assertEquals(Kind.OK, v.kind)
        assertEquals(f[10].toDouble(), v.resonanceHz!!.toDouble(), 150.0)
    }

    @Test fun tiesAtTheEdgeStillMeanOutsideTheBand() {
        val f = Antenna.sweepPoints(7_002_000, 7_198_000, 21)
        val pts = f.mapIndexed { i, hz -> Point(hz, if (i <= 1) 1.2 else 1.2 + 0.3 * (i - 1)) }
        assertEquals(Kind.BELOW_BAND, Antenna.analyze(pts, 7_100_000, null).kind)
    }

    @Test fun incompleteSweepGivesNoVerdict() {
        val full = Antenna.sweepPoints(7_002_000, 7_198_000, 21)
        // user pressed Stop after 8 points while the SWR was still falling towards the dip
        val partial = full.take(8).mapIndexed { i, hz -> Point(hz, 4.0 - 0.3 * i) }
        // analyze() alone would call this "resonance above the band"
        assertEquals(Kind.ABOVE_BAND, Antenna.analyze(partial, 7_100_000, null).kind)
        assertNull(Antenna.analyzeSweep(partial, expected = 21, targetHz = 7_100_000, lengthMetres = null))
    }

    @Test fun completeSweepGivesVerdict() {
        val pts = sweep(7_100_000)
        assertEquals(Kind.OK, Antenna.analyzeSweep(pts, expected = pts.size, targetHz = 7_100_000, lengthMetres = 20.0)!!.kind)
    }

    @Test fun abortReasonWinsOverMissingReadings() {
        val none = listOf(Antenna.Point(7_002_000, null))
        assertEquals("tripped", Antenna.sweepMessage("tripped", none))
        assertTrue(Antenna.sweepMessage(null, none)!!.contains("did not report SWR"))
        assertNull(Antenna.sweepMessage(null, listOf(Antenna.Point(7_002_000, 1.5))))
    }
}
