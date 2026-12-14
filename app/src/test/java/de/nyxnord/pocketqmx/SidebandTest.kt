package de.nyxnord.pocketqmx

import de.nyxnord.pocketqmx.Sideband.Hint
import org.junit.Assert.*
import org.junit.Test

class SidebandTest {
    @Test fun matchingSidebandNoHint() {
        assertNull(Sideband.hint(7_150_000, 1))   // 40 m LSB
        assertNull(Sideband.hint(3_700_000, 1))   // 80 m LSB
        assertNull(Sideband.hint(14_200_000, 2))  // 20 m USB
        assertNull(Sideband.hint(28_500_000, 2))  // 10 m USB
        assertNull(Sideband.hint(5_357_000, 2))   // 60 m is USB
    }
    @Test fun wrongSideband() {
        assertEquals(Hint.Wrong("40 m", 2, 1), Sideband.hint(7_150_000, 2))
        assertEquals(Hint.Wrong("20 m", 1, 2), Sideband.hint(14_200_000, 1))
        assertEquals(Hint.Wrong("60 m", 1, 2), Sideband.hint(5_357_000, 1))
        assertEquals(Hint.Wrong("above 10 MHz", 1, 2), Sideband.hint(14_400_000, 1))
    }
    @Test fun noSsbOn30m() = assertEquals(Hint.NoSsb("30 m"), Sideband.hint(10_120_000, 2))
    @Test fun notSsbMode() {
        assertNull(Sideband.hint(7_150_000, 3))   // CW
        assertNull(Sideband.hint(7_074_000, 6))   // DIGI
    }
}
