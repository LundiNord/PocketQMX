package de.nyxnord.pocketqmx

import de.nyxnord.pocketqmx.BandPlan.LicenceClass.*
import de.nyxnord.pocketqmx.BandPlan.Result
import org.junit.Assert.*
import org.junit.Test

class BandPlanTest {
    private fun r(hz: Long, mode: Int = 3, c: BandPlan.LicenceClass = A) = BandPlan.check(hz, mode, c)

    @Test fun insideBands() {
        assertTrue(r(14_074_000, 2) is Result.Inside)
        assertTrue(r(7_030_000) is Result.Inside)
        assertTrue(r(5_357_000, 2) is Result.Inside)
        assertTrue(r(50_313_000, 2) is Result.Inside)
    }
    @Test fun outside() {
        assertEquals(Result.Outside, r(7_250_000))       // 40 m ends at 7.200 in Germany
        assertEquals(Result.Outside, r(3_850_000))       // 80 m ends at 3.800
        assertEquals(Result.Outside, r(14_400_000))
        assertEquals(Result.Outside, r(5_360_000 - 10_000))
    }
    @Test fun bandEdges() {
        assertTrue(r(14_349_000, 2) is Result.NearEdge)  // USB 2.7 kHz crosses 14.350
        assertTrue(r(14_349_000, 1) is Result.Inside)    // LSB stays inside
        assertTrue(r(7_001_000, 1) is Result.NearEdge)   // LSB crosses 7.000
        assertTrue(r(7_000_500, 3) is Result.Inside)     // CW is narrow
    }
    @Test fun licenceClasses() {
        assertTrue(r(7_030_000, c = E) is Result.WrongClass)
        assertTrue(r(3_560_000, c = E) is Result.Inside)
        assertTrue(r(21_060_000, c = E) is Result.Inside)
        assertTrue(r(28_074_000, 2, N) is Result.Inside)
        assertTrue(r(14_074_000, 2, N) is Result.WrongClass)
    }
}
