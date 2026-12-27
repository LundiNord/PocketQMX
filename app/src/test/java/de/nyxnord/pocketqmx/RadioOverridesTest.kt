package de.nyxnord.pocketqmx

import org.junit.Assert.*
import org.junit.Test

class RadioOverridesTest {
    private fun cmds(s: String) = s.split(';').filter { it.isNotEmpty() }

    /** Connects and answers like a radio whose own settings are [ss], [qb], [qc]. */
    private fun connected(ss: Int = 2, qb: Int = 0, qc: Int = 30) = RadioOverrides().also { o ->
        val r = o.connect(watchdog = true)
        o.confirmed(r)
        o.onReply("SS", "$ss"); o.onReply("QB", "$qb"); o.onReply("QC", "$qc")
    }

    @Test fun connectStopsATransmissionBeforeAnythingElse() {
        assertEquals("RX", cmds(RadioOverrides().connect(true).cmd).first())
        assertEquals("RX", cmds(RadioOverrides().connect(false).cmd).first())
    }

    @Test fun connectReadsTheOriginalsBeforeChangingThem() {
        val c = cmds(RadioOverrides().connect(true).cmd)
        assertTrue(c.indexOf("QB") in 0 until c.indexOf("QB1"))
        assertTrue(c.indexOf("QC") in 0 until c.indexOf("QC10"))
        assertFalse("QB1" in cmds(RadioOverrides().connect(false).cmd))
    }

    @Test fun cleanDisconnectRestoresEverything() {
        val o = connected()
        o.forceUsbAudio()
        o.beginTune(1, "FA00007074000;")
        val c = cmds(o.disconnectCmd())
        assertEquals("RX", c.first())
        assertTrue(c.containsAll(listOf("MD1", "FA00007074000", "SS2", "QC30", "QB0")))
        o.disconnected(delivered = true)
        assertEquals("RX;", o.disconnectCmd())
    }

    @Test fun nothingChangedMeansNothingRestored() {
        val o = RadioOverrides()
        o.confirmed(o.connect(watchdog = false))
        assertEquals("RX;", o.disconnectCmd())
    }

    @Test fun lostLinkInTuneIsRestoredOnReconnect() {
        val o = connected()
        o.beginTune(3)
        o.disconnected(delivered = false)
        val r = o.connect(true)
        assertTrue(r.cmd.startsWith("RX;"))
        assertTrue("MD3" in cmds(r.cmd))
        o.confirmed(r)
        assertEquals("", o.tuneRestore().cmd)
    }

    @Test fun lostLinkInPttDoesNotLearnOurOwnSource() {
        val o = connected(ss = 2)
        o.forceUsbAudio()
        o.disconnected(delivered = false)
        val r = o.connect(true)
        assertTrue("SS2" in cmds(r.cmd))
        // even if the radio's answer (still our SS0) arrives before the write is confirmed
        o.onReply("SS", "0")
        o.confirmed(r)
        o.forceUsbAudio()
        assertEquals("SS2;", o.usbAudioRestore().cmd)
    }

    @Test fun lostLinkDoesNotLearnOurOwnTimeout() {
        val o = connected(qb = 0, qc = 30)
        o.disconnected(delivered = false)
        val r = o.connect(true)
        assertFalse("QB" in cmds(r.cmd))
        o.confirmed(r)
        o.onReply("QB", "1"); o.onReply("QC", "10")
        assertTrue(o.disconnectCmd().endsWith("QC30;QB0;"))
    }

    @Test fun watchdogSwitchedOffWhileDisconnectedIsUndoneOnReconnect() {
        val o = connected(qb = 0, qc = 30)
        o.disconnected(delivered = false)
        val r = o.connect(watchdog = false)
        assertTrue(r.cmd.endsWith("QC30;QB0;"))
        assertFalse("QB1" in cmds(r.cmd))
    }

    @Test fun cleanReconnectReadsTheRadioAgain() {
        val o = connected(qb = 0, qc = 30)
        o.disconnected(delivered = true)
        o.confirmed(o.connect(true))
        o.onReply("QB", "1"); o.onReply("QC", "60")
        assertTrue(o.disconnectCmd().endsWith("QC60;QB1;"))
    }

    @Test fun unconfirmedReleaseIsStillPending() {
        val o = connected(ss = 2)
        o.forceUsbAudio()
        o.usbAudioRestore()                       // queued, but the write fails
        o.disconnected(delivered = false)
        assertTrue("SS2" in cmds(o.connect(true).cmd))
    }

    @Test fun lateConfirmationDoesNotForgetANewerPress() {
        val o = connected(ss = 2)
        o.forceUsbAudio()
        val first = o.usbAudioRestore()
        o.forceUsbAudio()                         // pressed again before the first release was written
        o.confirmed(first)
        assertEquals("SS2;", o.usbAudioRestore().cmd)
        o.confirmed(o.usbAudioRestore())
        assertEquals("", o.usbAudioRestore().cmd)
    }
}
