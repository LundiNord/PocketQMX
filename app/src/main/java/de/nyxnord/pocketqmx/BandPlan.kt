package de.nyxnord.pocketqmx

/**
 * German amateur radio frequency ranges up to 54 MHz, per
 * Amateurfunkverordnung (AFuV) Anlage 1, BGBl. 2024 I Nr. 175.
 *
 * Only frequency limits are checked: not power limits (e.g. 60 m 9.14 W ERP,
 * 2200 m / 630 m 1 W ERP), bandwidth limits, or band-plan segments.
 * This is a convenience notice, not legal advice: the licence holder is
 * responsible for operating within their licence.
 */
object BandPlan {

    enum class LicenceClass(val label: String) { A("Class A"), E("Class E"), N("Class N") }

    data class Range(val name: String, val lowHz: Long, val highHz: Long, val classes: Set<LicenceClass>)

    private val AEN = setOf(LicenceClass.A, LicenceClass.E, LicenceClass.N)
    private val AE = setOf(LicenceClass.A, LicenceClass.E)
    private val A = setOf(LicenceClass.A)

    val germany = listOf(
        Range("2200 m", 135_700, 137_800, A),
        Range("630 m", 472_000, 479_000, A),
        Range("160 m", 1_810_000, 2_000_000, AE),
        Range("80 m", 3_500_000, 3_800_000, AE),
        Range("60 m", 5_351_500, 5_366_500, A),
        Range("40 m", 7_000_000, 7_200_000, A),
        Range("30 m", 10_100_000, 10_150_000, A),
        Range("20 m", 14_000_000, 14_350_000, A),
        Range("17 m", 18_068_000, 18_168_000, A),
        Range("15 m", 21_000_000, 21_450_000, AE),
        Range("12 m", 24_890_000, 24_990_000, A),
        Range("10 m", 28_000_000, 29_700_000, AEN),
        Range("6 m", 50_000_000, 52_000_000, A),
    )

    /**
     * Frequencies the transmitted signal occupies, relative to the dial frequency.
     * SSB/digital: 2.7 kHz on one side (AFuV bandwidth limit on HF); AM: ±3 kHz; CW: ±100 Hz.
     */
    fun occupied(dialHz: Long, mode: Int): LongRange = when (mode) {
        1 -> (dialHz - 2_700)..dialHz            // LSB
        2, 6 -> dialHz..(dialHz + 2_700)         // USB, DIGI (audio tones above the dial)
        9 -> (dialHz - 2_700)..dialHz            // FSK reverse
        5 -> (dialHz - 3_000)..(dialHz + 3_000)  // AM
        else -> (dialHz - 100)..(dialHz + 100)   // CW, CW-R, unknown
    }

    sealed interface Result {
        data class Inside(val band: Range) : Result
        /** Dial is in the band but the signal crosses the band edge. */
        data class NearEdge(val band: Range) : Result
        /** In a German amateur band, but not one this licence class may use. */
        data class WrongClass(val band: Range) : Result
        data object Outside : Result
    }

    fun check(dialHz: Long, mode: Int, licence: LicenceClass): Result {
        val band = germany.firstOrNull { dialHz in it.lowHz..it.highHz } ?: return Result.Outside
        if (licence !in band.classes) return Result.WrongClass(band)
        val occ = occupied(dialHz, mode)
        return if (occ.first < band.lowHz || occ.last > band.highHz) Result.NearEdge(band) else Result.Inside(band)
    }
}

/** Which sideband amateur voice conventionally uses on a frequency. */
object Sideband {

    sealed interface Hint {
        /** Using [current] where the convention is [recommended] (mode codes: 1 LSB, 2 USB). */
        data class Wrong(val bandName: String, val current: Int, val recommended: Int) : Hint
        /** SSB does not fit this band at all (AFuV: max 800 Hz bandwidth). */
        data class NoSsb(val bandName: String) : Hint
    }

    private val sixtyMetres = 5_250_000L..5_450_000L

    /** 1 = LSB, 2 = USB. LSB below 10 MHz except 60 m; USB from 10 MHz up. */
    fun recommended(hz: Long): Int = if (hz < 10_000_000 && hz !in sixtyMetres) 1 else 2

    /** Hint for the dial frequency in SSB [mode] (1 or 2), or null if it matches or does not apply. */
    fun hint(hz: Long, mode: Int): Hint? {
        if (hz <= 0 || (mode != 1 && mode != 2)) return null
        val band = BandPlan.germany.firstOrNull { hz in it.lowHz..it.highHz }
        val name = band?.name ?: if (hz < 10_000_000) "below 10 MHz" else "above 10 MHz"
        if (band != null && band.name in setOf("2200 m", "630 m", "30 m")) return Hint.NoSsb(band.name)
        val rec = recommended(hz)
        return if (rec != mode) Hint.Wrong(name, mode, rec) else null
    }
}
