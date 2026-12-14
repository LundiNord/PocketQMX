package de.nyxnord.pocketqmx

import org.junit.Assert.*
import org.junit.Test

class CatTest {
    @Test fun parsesIfReply() {
        // FA 7.030 MHz, RIT +200 on, TX, CW, VFO A, split on
        val body = "00007030000" + "     " + "+0200" + "1" + "0" + "0" + "00" + "1" + "3" + "0" + "0" + "1" + "0" + "00" + " "
        val i = Cat.parseIf(body)!!
        assertEquals(7_030_000L, i.freq)
        assertEquals(200, i.ritHz)
        assertTrue(i.ritOn); assertTrue(i.tx); assertTrue(i.split)
        assertEquals(3, i.mode); assertEquals(0, i.rxVfo)
    }
    @Test fun negativeRit() {
        val body = "00014074000     -0150" + "00000" + "0" + "2" + "0" + "0" + "0" + "0" + "00" + " "
        val i = Cat.parseIf(body)!!
        assertEquals(-150, i.ritHz); assertFalse(i.tx); assertEquals(2, i.mode)
    }
    @Test fun shortIfIgnored() = assertNull(Cat.parseIf("0000703"))
    @Test fun freqCommand() {
        assertEquals("FA00007074000;", Cat.freqCmd(false, 7_074_000))
        assertEquals("FB00014060000;", Cat.freqCmd(true, 14_060_000))
    }
    @Test fun kyCommands() {
        assertEquals(listOf("KY CQ TEST;"), Cat.kyCommands("cq test;", false))
        val c = Cat.kyCommands("HELLO", true).single()
        assertEquals("KY " + "HELLO".padEnd(24) + ";", c)
        assertEquals(2, Cat.kyCommands("A".repeat(30), true).size)
    }
    @Test fun rawNeverHasCr() {
        assertEquals("FA;", Cat.sanitizeRaw("FA\r\n"))
        assertEquals("VN;", Cat.sanitizeRaw("VN;"))
    }
    @Test fun ints() {
        assertEquals(91, Cat.int("0091")); assertEquals(63, Cat.int("063")); assertNull(Cat.int(""))
    }
    @Test fun userFreq() {
        assertEquals(7_074_000L, Cat.parseUserFreq("7074"))
        assertEquals(7_074_500L, Cat.parseUserFreq("7074.5"))
        assertEquals(14_074_000L, Cat.parseUserFreq("14.074"))
        assertEquals(7_074_000L, Cat.parseUserFreq("7074000"))
        assertNull(Cat.parseUserFreq("abc"))
    }
    @Test fun formatFreq() = assertEquals("7.074.000", Cat.formatFreq(7_074_000))

    // ---- KY pacing
    @Test fun kyReadyNormalMode() {
        assertTrue(Cat.kyReady("2", false))     // buffer empty: a full chunk fits
        assertFalse(Cat.kyReady("0", false))    // still sending: chunk could overflow the 80-char buffer
        assertFalse(Cat.kyReady("1", false))
        assertFalse(Cat.kyReady("", false))
    }
    @Test fun kyReadyTs480Mode() {
        assertTrue(Cat.kyReady("0", true))
        assertFalse(Cat.kyReady("1", true))
    }
    @Test fun kyChunksNeverExceedBuffer() {
        for (compat in listOf(false, true)) {
            val chunks = Cat.kyCommands("A".repeat(200), compat)
            assertTrue(chunks.size > 1)
            // the text part of each chunk must fit the QMX's 80-character KY buffer on its own
            assertTrue(chunks.all { it.removePrefix("KY ").removeSuffix(";").length <= 80 })
        }
    }

    // ---- firmware
    @Test fun parsesFirmware() {
        assertEquals(Cat.Firmware(1, 4, 4), Cat.parseFirmware("1_04_004QMX"))
        assertEquals(Cat.Firmware(1, 0, 21), Cat.parseFirmware("1_00_021QMX"))
        assertNull(Cat.parseFirmware(""))
        assertNull(Cat.parseFirmware("garbage"))
    }
    @Test fun comparesFirmware() {
        val old = Cat.parseFirmware("1_03_000QMX")!!
        assertTrue(old < Cat.MIN_FIRMWARE)
        assertTrue(Cat.parseFirmware("1_04_004QMX")!! >= Cat.MIN_FIRMWARE)
        assertTrue(Cat.parseFirmware("1_10_000QMX")!! > Cat.MIN_FIRMWARE)   // numeric, not lexical
        assertEquals("1_04_004", Cat.MIN_FIRMWARE.toString())
    }
    @Test fun radioStateFlagsOldFirmware() {
        assertTrue(RadioState(firmware = "1_03_000QMX").firmwareTooOld)
        assertFalse(RadioState(firmware = "1_04_004QMX").firmwareTooOld)
        assertFalse(RadioState(firmware = "").firmwareTooOld)           // not known yet: no warning
        assertFalse(RadioState(firmware = "weird").firmwareTooOld)
    }

    // ---- SSB source restore
    @Test fun ssRestore() {
        assertEquals("SS2;", Cat.ssRestoreCmd(2, true))     // external mic was selected
        assertEquals("SS1;", Cat.ssRestoreCmd(1, true))
        assertEquals("", Cat.ssRestoreCmd(0, true))         // was already USB
        assertEquals("", Cat.ssRestoreCmd(null, true))      // unknown: leave alone
        assertEquals("", Cat.ssRestoreCmd(2, false))        // never overridden
    }
}
