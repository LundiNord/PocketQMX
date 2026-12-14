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
        DIGI(6, "DIGI"), CWR(7, "CW-R");

        companion object {
            fun of(code: Int): Mode? = entries.firstOrNull { it.code == code }
        }
    }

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

    /** Sanitize a user-typed raw command: strip CR/LF, ensure ';' terminator. */
    fun sanitizeRaw(input: String): String {
        val s = input.replace("\r", "").replace("\n", "").trim()
        if (s.isEmpty()) return ""
        return if (s.endsWith(";")) s else "$s;"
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
        return "%d.%03d.%03d".format(mhz, khz, h)
    }

    /** Accepts "7074", "7074.5" (kHz) or "7.074" (MHz) or "7074000" (Hz). */
    fun parseUserFreq(s: String): Long? {
        val v = s.trim().replace(",", ".").toDoubleOrNull() ?: return null
        val hz = when {
            v <= 0 -> return null
            v < 100 -> v * 1_000_000         // MHz
            v < 100_000 -> v * 1_000         // kHz
            else -> v                        // Hz
        }
        return Math.round(hz)
    }
}
