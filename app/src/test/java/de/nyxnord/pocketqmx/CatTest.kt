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
}
