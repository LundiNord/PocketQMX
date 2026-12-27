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

    // ---- band lookup / modes
    @Test fun bandOfUsesTheLegalRanges() {
        assertEquals("40", Cat.bandOf(7_074_000)?.name)
        assertEquals("10", Cat.bandOf(29_500_000)?.name)   // upper 10 m used to be missed
        assertEquals("6", Cat.bandOf(51_000_000)?.name)    // upper 6 m used to be missed
        assertEquals("60", Cat.bandOf(5_357_000)?.name)
        assertNull(Cat.bandOf(7_250_000))                  // outside the German 40 m band
        assertNull(Cat.bandOf(0))
    }
    @Test fun fskReverseIsAKnownMode() {
        assertEquals(Cat.Mode.DIGIR, Cat.Mode.of(9))
        assertTrue(Cat.isDigitalMode(9)); assertTrue(Cat.isDigitalMode(6)); assertFalse(Cat.isDigitalMode(3))
        assertTrue(Cat.isRestorableMode(9))
        assertFalse(Cat.isRestorableMode(8))   // SWR tune mode is never a mode to go back to
        assertFalse(Cat.isRestorableMode(0))
    }

    // ---- frequency input
    @Test fun tunableRange() {
        assertTrue(Cat.isTunable(100_000)); assertTrue(Cat.isTunable(60_000_000))
        assertFalse(Cat.isTunable(99_999)); assertFalse(Cat.isTunable(60_000_001))
    }
    @Test fun userFreqBoundaries() {
        assertEquals(99_900_000L, Cat.parseUserFreq("99.9"))      // below 100: MHz
        assertEquals(100_000L, Cat.parseUserFreq("100"))          // 100 and up: kHz
        assertEquals(99_999_000L, Cat.parseUserFreq("99999"))
        assertEquals(100_000L, Cat.parseUserFreq("100000"))       // 100000 and up: Hz
        assertEquals(7_074_000L, Cat.parseUserFreq("7,074"))
        assertEquals(7_074_000L, Cat.parseUserFreq("7.074"))
        assertNull(Cat.parseUserFreq("0")); assertNull(Cat.parseUserFreq("-5")); assertNull(Cat.parseUserFreq(""))
    }
    @Test fun userFreqAcceptsTheDisplayFormat() {
        assertEquals(7_074_000L, Cat.parseUserFreq("7.074.000"))
        assertEquals(14_074_000L, Cat.parseUserFreq(" 14.074.000 "))
        assertEquals(135_700L, Cat.parseUserFreq("0.135.700"))
    }

    // ---- raw console / commands
    @Test fun rawCommandPrefixIsUppercased() {
        assertEquals("FA;", Cat.sanitizeRaw("fa;"))
        assertEquals("FA;", Cat.sanitizeRaw("fa"))
        // menu path and value keep their case
        assertEquals("MMaudio|agc settings|threshold s=5;", Cat.sanitizeRaw("mmaudio|agc settings|threshold s=5"))
        assertEquals("", Cat.sanitizeRaw(" \r\n"))
    }
    @Test fun ritAndKeyerCommands() {
        assertEquals("RC;RT1;RU050;", Cat.ritCmd(50))
        assertEquals("RC;RT1;RD050;", Cat.ritCmd(-50))
        assertEquals("RC;", Cat.ritCmd(0))
        assertEquals("RC;RT1;RU1234;", Cat.ritCmd(1234))
        assertEquals("KS022;", Cat.keyerSpeedCmd(22))
    }
    @Test fun commandsStayAsciiInAnyLocale() {
        val saved = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("hi-IN-u-nu-deva"))
            assertEquals("KS022;", Cat.keyerSpeedCmd(22))
            assertEquals("RC;RT1;RD005;", Cat.ritCmd(-5))
            assertEquals("7.074.000", Cat.formatFreq(7_074_000))
        } finally { java.util.Locale.setDefault(saved) }
    }
    @Test fun watchdogOff() {
        assertEquals("QB0;", Cat.watchdogOffCmd(null, null))          // unknown original: just disable
        assertEquals("QC60;QB1;", Cat.watchdogOffCmd(1, 60))          // put the radio's own values back
        assertEquals("QB0;", Cat.watchdogOffCmd(0, null))
        assertEquals("QB1;", Cat.watchdogOffCmd(1, null))
    }
    @Test fun placeholderCallsign() {
        assertTrue(Cat.hasPlaceholderCall("CQ CQ DE N0CALL N0CALL K"))
        assertTrue(Cat.hasPlaceholderCall("cq de n0call"))
        assertFalse(Cat.hasPlaceholderCall("CQ CQ DE DL1ABC K"))
    }

    // ---- reply parsing
    @Test fun tbReply() {
        assertEquals("HELLO", Cat.parseTb("005HELLO"))
        assertEquals(" HI ", Cat.parseTb("004 HI "))                       // spaces survive
        assertEquals("AB", Cat.parseTb("902ABCD"))                         // nn limits the text
        assertEquals("AB", Cat.parseTb("010AB"))                           // fewer characters than announced
        assertNull(Cat.parseTb("000"))
        assertNull(Cat.parseTb("0xxAB"))
        assertNull(Cat.parseTb("0"))
    }
    @Test fun framesSplitAcrossReads() {
        val b = Cat.FrameBuffer()
        assertEquals(emptyList<String>(), b.feed("FA0000".toByteArray()))
        assertEquals(listOf("FA00007074000", "IF"), b.feed("7074000;IF;".toByteArray()))
        assertEquals(emptyList<String>(), b.feed("SM00".toByteArray()))
        assertEquals(listOf("SM0042"), b.feed("42;".toByteArray()))
    }
    @Test fun framesIgnoreCrLfAndKeepSpaces() {
        val b = Cat.FrameBuffer()
        assertEquals(listOf("AB", "LC HELLO  WORLD"), b.feed("A\r\nB;LC HELLO  WORLD;".toByteArray()))
    }
    @Test fun overlongFragmentIsDiscarded() {
        val b = Cat.FrameBuffer(maxLen = 5)
        // terminal-mode garbage: the buffer resets once it exceeds the limit, then recovers
        assertEquals(listOf("GH"), b.feed("ABCDEFGH;".toByteArray()))
        assertEquals(listOf("IF"), b.feed("IF;".toByteArray()))
    }
    @Test fun emptyFrameIsReported() {
        assertEquals(listOf(""), Cat.FrameBuffer().feed(";".toByteArray()))   // "SW;" in receive has an empty body
    }

    // ---- keying
    @Test fun leavingTuneModeUnkeysAndUsesADocumentedMode() {
        assertEquals("RX;MD1;RX;", Cat.leaveTuneCmd(1))
        // unknown (0) or tune mode itself (8): go to CW, never "MD0" and never stay in tune mode
        assertEquals("RX;MD3;RX;", Cat.leaveTuneCmd(0))
        assertEquals("RX;MD3;RX;", Cat.leaveTuneCmd(8))
    }

    @Test fun unkeyIsRecognisedAsAWholeCommand() {
        assertTrue(Cat.unkeys("RX;"))
        assertTrue(Cat.unkeys("RX;SS2;IF;"))
        assertTrue(Cat.unkeys("KD0;"))
        assertFalse(Cat.unkeys("KY 73 TNX RX;"))
        assertFalse(Cat.unkeys("IF;SM;"))
    }

    @Test fun rawCommandsThatKeyTheRadio() {
        for (c in listOf("TX;", "tq1;", "KD1;", "MD8;", "KY CQ;", "FA;TX;")) assertTrue(c, Cat.canKey(c))
        for (c in listOf("RX;", "TQ0;", "TQ;", "KD0;", "MD3;", "KY;", "FA;", "MMTX;")) assertFalse(c, Cat.canKey(c))
    }

    @Test fun cwStop() {
        assertEquals("RX;", Cat.cwStopCmd(false))
        assertEquals("KY " + " ".repeat(24) + ";RX;", Cat.cwStopCmd(true))
    }

    @Test fun tbReportsWhetherTextIsBeingSent() {
        assertEquals(false, Cat.tbSending("000"))
        assertEquals(true, Cat.tbSending("902AB"))
        assertNull(Cat.tbSending(""))
    }
}
