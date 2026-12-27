package de.nyxnord.pocketqmx

/**
 * Remembers what the app has changed on the radio (SWR tune mode, SSB source, CAT timeout) and how
 * to put it back. An override is only forgotten once the restoring command was really written: when
 * the link drops first, the radio still has our values, so they are restored on the next connect
 * instead of being read back and mistaken for the radio's own settings.
 */
class RadioOverrides {

    /** A command that undoes overrides. Pass it to [confirmed] once it has been written. */
    class Restore internal constructor(val cmd: String, internal val tokens: List<Any>)

    private class Tune(val restoreCmd: String)

    private var tune: Tune? = null

    private var ssOriginal: Int? = null
    private var ssForced: Any? = null

    private var qbOriginal: Int? = null
    private var qcOriginal: Int? = null
    /** QB/QC were queried on this connection before the app changed them, so replies are the originals. */
    private var readingTimeout = false
    private var watchdogApplied = false

    /** Call before keying SWR tune mode. [freqCmd] puts back the frequency if it will be changed too. */
    @Synchronized
    fun beginTune(mode: Int, freqCmd: String = "") {
        tune = Tune(Cat.leaveTuneCmd(mode) + freqCmd)
    }

    @Synchronized
    fun tuneRestore() = Restore(tune?.restoreCmd ?: "", listOfNotNull(tune))

    /** SSB transmit audio from USB (the phone). */
    @Synchronized
    fun forceUsbAudio(): String {
        ssForced = Any()
        return "SS0;"
    }

    @Synchronized
    fun usbAudioRestore() = Restore(Cat.ssRestoreCmd(ssOriginal, ssForced != null), listOfNotNull(ssForced))

    /** [r] was written. Overrides made again since [r] was created are kept. */
    @Synchronized
    fun confirmed(r: Restore) {
        if (r.tokens.any { it === tune }) tune = null
        if (r.tokens.any { it === ssForced }) ssForced = null
    }

    @Synchronized
    fun setWatchdog(on: Boolean): String {
        watchdogApplied = on
        return if (on) WATCHDOG_ON else Cat.watchdogOffCmd(qbOriginal, qcOriginal)
    }

    /**
     * First command of a connection. Starts with RX: if the link dropped while transmitting, the
     * radio is still keyed, and our polling would keep its CAT timeout from ever ending that.
     */
    @Synchronized
    fun connect(watchdog: Boolean): Restore {
        val back = tuneRestore()
        val ss = usbAudioRestore()
        val timeout = if (watchdogApplied) {
            // The radio still has our timeout from a lost connection: keep the originals we know.
            readingTimeout = false
            setWatchdog(watchdog)
        } else {
            qbOriginal = null
            qcOriginal = null
            readingTimeout = true
            "QB;QC;" + if (watchdog) setWatchdog(true) else ""
        }
        return Restore("RX;" + back.cmd + ss.cmd + "VN;FA;FB;IF;AG;RG;KS;SS;" + timeout, back.tokens + ss.tokens)
    }

    /** Last command of a connection: never leave the rig transmitting or with our settings. */
    @Synchronized
    fun disconnectCmd(): String =
        "RX;" + tuneRestore().cmd + usbAudioRestore().cmd +
            if (watchdogApplied) Cat.watchdogOffCmd(qbOriginal, qcOriginal) else ""

    /** The connection ended; [delivered]: [disconnectCmd] was written. */
    @Synchronized
    fun disconnected(delivered: Boolean) {
        if (!delivered) return
        tune = null
        ssForced = null
        watchdogApplied = false
    }

    @Synchronized
    fun onReply(cmd: String, body: String) {
        val v = Cat.int(body) ?: return
        when (cmd) {
            "SS" -> if (ssForced == null) ssOriginal = v
            "QB" -> if (readingTimeout && qbOriginal == null) qbOriginal = v
            "QC" -> if (readingTimeout && qcOriginal == null) qcOriginal = v
        }
    }

    private companion object {
        const val WATCHDOG_ON = "QC10;QB1;"
    }
}
