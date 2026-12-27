package de.nyxnord.pocketqmx

/**
 * QMX CAT protocol helpers (Kenwood TS-480 subset + QRP Labs extensions),
 * per the "QMX CAT programming manual, firmware 1_04_004".
 *
 * Rules that matter:
 *  - Every command ends with ';'. Never send CR/LF: a carriage return switches
 *    the QMX serial port into terminal mode.
 *  - "?;" is the error reply.
 */
object Cat {

    enum class Mode(val code: Int, val label: String) {
        LSB(1, "LSB"), USB(2, "USB"), CW(3, "CW"), AM(5, "AM"),
        DIGI(6, "DIGI"), CWR(7, "CW-R"), DIGIR(9, "DIGI-R");

        companion object {
            fun of(code: Int): Mode? = entries.firstOrNull { it.code == code }
        }
    }

    /** Modes the app can put the radio back into (everything except SWR tune mode 8 and unknown codes). */
    fun isRestorableMode(code: Int) = Mode.of(code) != null

    /** Modes where a band button goes to the FT8 frequency instead of the CW one. */
    fun isDigitalMode(code: Int) = code == 1 || code == 2 || code == 6 || code == 9

    /** The band button whose legal range contains [hz] (ranges come from [BandPlan], the one band table). */
    fun bandOf(hz: Long): Band? = bands.firstOrNull { b ->
        BandPlan.germany.firstOrNull { it.name == "${b.name} m" }?.let { hz in it.lowHz..it.highHz } == true
    }

    /** Tuning range the app accepts for a typed or stepped frequency. */
    const val MIN_HZ = 100_000L
    const val MAX_HZ = 60_000_000L
    fun isTunable(hz: Long) = hz in MIN_HZ..MAX_HZ

    data class Band(val name: String, val cwHz: Long, val digiHz: Long)

    val bands = listOf(
        Band("160", 1_820_000, 1_840_000),
        Band("80", 3_560_000, 3_573_000),
        Band("60", 5_352_000, 5_357_000),
        Band("40", 7_030_000, 7_074_000),
        Band("30", 10_116_000, 10_136_000),
        Band("20", 14_060_000, 14_074_000),
        Band("17", 18_086_000, 18_100_000),
        Band("15", 21_060_000, 21_074_000),
        Band("12", 24_906_000, 24_915_000),
        Band("10", 28_060_000, 28_074_000),
        Band("6", 50_096_000, 50_313_000),
    )

    /** Parsed fields of the TS-480 style IF; reply. */
    data class Info(
        val freq: Long,
        val ritHz: Int,
        val ritOn: Boolean,
        val tx: Boolean,
        val mode: Int,
        val rxVfo: Int,
        val split: Boolean,
    )

    /**
     * Body is the reply without the "IF" prefix and ';'. Layout:
     * [0..10] freq, [11..15] spaces, [16..20] RIT (+0200), [21] RIT on, [22] XIT,
     * [23] bank, [24..25] memory, [26] TX, [27] mode, [28] RX VFO, [29] scan, [30] split ...
     */
    fun parseIf(body: String): Info? {
        if (body.length < 31) return null
        val freq = body.substring(0, 11).trim().toLongOrNull() ?: return null
        val rit = body.substring(16, 21).trim().replace("+", "").toIntOrNull() ?: 0
        return Info(
            freq = freq,
            ritHz = rit,
            ritOn = body[21] == '1',
            tx = body[26] == '1',
            mode = body[27].digitToIntOrNull() ?: 0,
            rxVfo = body[28].digitToIntOrNull() ?: 0,
            split = body[30] == '1',
        )
    }

    fun freqCmd(vfoB: Boolean, hz: Long) =
        (if (vfoB) "FB" else "FA") + hz.coerceIn(0, 99_999_999_999).toString().padStart(11, '0') + ";"

    /** Characters the QMX keyer can send; ';' would end the command early. */
    fun cleanCwText(text: String): String =
        text.uppercase().filter { it != ';' && it != '\r' && it != '\n' && it.code in 32..126 }

    /**
     * Build KY command(s). In TS-480 compatibility mode each message is exactly
     * 24 characters, space padded; otherwise free length (80-char buffer).
     */
    fun kyCommands(text: String, ts480Compat: Boolean): List<String> {
        val t = cleanCwText(text)
        if (t.isEmpty()) return emptyList()
        return if (ts480Compat) t.chunked(24).map { "KY " + it.padEnd(24, ' ') + ";" }
        else t.chunked(70).map { "KY $it;" }
    }

    /**
     * Sanitize a user-typed raw command: strip CR/LF, upper-case the two-letter command
     * (the radio rejects "fa;"; menu paths and values after it are left as typed), ensure ';'.
     */
    fun sanitizeRaw(input: String): String {
        val s = input.replace("\r", "").replace("\n", "").trim()
        if (s.isEmpty()) return ""
        val cmd = s.take(2).uppercase() + s.drop(2)
        return if (cmd.endsWith(";")) cmd else "$cmd;"
    }

    /** RIT set sequence. RC clears first so it is correct in both "CAT RU and RD" modes (absolute/relative). */
    fun ritCmd(target: Int): String = when {
        target > 0 -> "RC;RT1;RU${pad3(target)};"
        target < 0 -> "RC;RT1;RD${pad3(-target)};"
        else -> "RC;"
    }

    /**
     * Stops SWR tune mode (MD8) and goes back to [mode]. There is no "mode 0" in the CAT manual, so
     * leaving means RX plus a real mode; RX on both sides because it must end keyed off either way.
     * With an unknown previous mode, CW is used rather than staying in tune mode.
     */
    fun leaveTuneCmd(mode: Int) = "RX;MD${if (isRestorableMode(mode)) mode else Mode.CW.code};RX;"

    /** Ends CW text sending. In TS-480 mode an all-blank message stops it. */
    fun cwStopCmd(ts480Compat: Boolean) = (if (ts480Compat) "KY ${" ".repeat(24)};" else "") + "RX;"

    /** Whether [cmd] ends a transmission. Compares whole commands: "KY TNX RX;" is only text. */
    fun unkeys(cmd: String): Boolean = cmd.split(';').any { it == "RX" || it == "KD0" }

    /** Whether a raw command (possibly several, ';'-separated) can make the radio transmit. */
    fun canKey(cmd: String): Boolean = cmd.split(';').map { it.trim().uppercase() }.any {
        it == "TX" || it == "TQ1" || it == "KD1" || it == "MD8" || it.startsWith("KY ")
    }

    fun keyerSpeedCmd(wpm: Int) = "KS${pad3(wpm)};"

    // Locale.ROOT: the default locale may use non-ASCII digits, which must never reach the radio.
    private fun pad3(n: Int) = String.format(java.util.Locale.ROOT, "%03d", n)

    /** Command that undoes the CAT-timeout watchdog: the radio's own QC/QB values, or QB0 if they are unknown. */
    fun watchdogOffCmd(originalQb: Int?, originalQc: Int?): String =
        if (originalQb == null) "QB0;"
        else (originalQc?.let { "QC$it;" } ?: "") + "QB$originalQb;"

    /** Whether a TB reply body says a KY message is being sent (its first character is not 0). */
    fun tbSending(body: String): Boolean? = body.firstOrNull()?.digitToIntOrNull()?.let { it != 0 }

    /** Text of a TB reply body ("tnns": t = KY state, nn = count, s = decoded text), or null if empty/malformed. */
    fun parseTb(body: String): String? {
        if (body.length < 3) return null
        val n = body.substring(1, 3).toIntOrNull() ?: return null
        return body.drop(3).take(n).takeIf { it.isNotEmpty() }
    }

    /** The default CW memory contains a placeholder callsign that must not go on air. */
    fun hasPlaceholderCall(text: String) = text.uppercase().contains("N0CALL")

    /**
     * Splits the serial byte stream into replies. CR/LF are dropped, ';' ends a reply, and an
     * over-long fragment (the radio in terminal mode) is discarded.
     */
    class FrameBuffer(private val maxLen: Int = 512) {
        private val sb = StringBuilder()

        @Synchronized
        fun feed(data: ByteArray): List<String> {
            val frames = mutableListOf<String>()
            for (b in data) {
                val c = (b.toInt() and 0xFF).toChar()
                if (c == ';') {
                    frames += sb.toString(); sb.setLength(0)
                } else if (c != '\r' && c != '\n') {
                    sb.append(c)
                    if (sb.length > maxLen) sb.setLength(0)
                }
            }
            return frames
        }

        @Synchronized
        fun clear() = sb.setLength(0)
    }

    /**
     * Whether the QMX can take another KY chunk, from the reply body of a `KY;` query.
     * TS-480 mode: 0 = buffer available. Normal mode: 2 = nothing being sent (buffer empty),
     * which is the only state in which a full chunk is guaranteed to fit the 80-char buffer.
     */
    fun kyReady(replyBody: String, ts480Compat: Boolean): Boolean =
        replyBody.trim() == if (ts480Compat) "0" else "2"

    /** Firmware version as reported by VN, e.g. "1_04_004QMX" -> 1.4.4. */
    data class Firmware(val major: Int, val minor: Int, val patch: Int) : Comparable<Firmware> {
        override fun compareTo(other: Firmware) =
            compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

        override fun toString() = "%d_%02d_%03d".format(java.util.Locale.ROOT, major, minor, patch)
    }

    /** The firmware the command set in this app is written for (README, CAT manual 1_04_004). */
    val MIN_FIRMWARE = Firmware(1, 4, 4)

    fun parseFirmware(vnBody: String): Firmware? {
        val m = Regex("""(\d+)_(\d+)_(\d+)""").find(vnBody) ?: return null
        val (a, b, c) = m.destructured
        return Firmware(a.toIntOrNull() ?: return null, b.toIntOrNull() ?: return null, c.toIntOrNull() ?: return null)
    }

    /**
     * Command that puts the SSB transmit source (SS) back after the app forced it to USB (SS0).
     * Empty when nothing was overridden, the original is unknown, or it already was USB.
     */
    fun ssRestoreCmd(original: Int?, overridden: Boolean): String =
        if (overridden && original != null && original in 1..2) "SS$original;" else ""

    /** Leading integer in a reply body, e.g. "063" -> 63, "0091" -> 91. */
    fun int(body: String): Int? = body.trim().takeWhile { it.isDigit() || it == '-' || it == '+' }
        .replace("+", "").toIntOrNull()

    fun formatFreq(hz: Long): String {
        if (hz <= 0) return "--.---.---"
        val mhz = hz / 1_000_000
        val khz = (hz / 1_000) % 1_000
        val h = hz % 1_000
        return String.format(java.util.Locale.ROOT, "%d.%03d.%03d", mhz, khz, h)
    }

    /** Accepts "7074", "7074.5" (kHz) or "7.074" (MHz) or "7074000" (Hz). */
    fun parseUserFreq(s: String): Long? {
        var t = s.trim()
        // "7.074.000" (the display format): dots are digit groups, not a decimal point.
        if (Regex("""\d{1,3}(\.\d{3}){2,}""").matches(t)) t = t.replace(".", "")
        val v = t.replace(",", ".").toDoubleOrNull() ?: return null
        val hz = when {
            v <= 0 -> return null
            v < 100 -> v * 1_000_000         // MHz
            v < 100_000 -> v * 1_000         // kHz
            else -> v                        // Hz
        }
        return Math.round(hz)
    }
}
