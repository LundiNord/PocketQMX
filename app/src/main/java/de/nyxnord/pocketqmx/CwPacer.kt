package de.nyxnord.pocketqmx

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Feeds KY chunks to the radio one at a time. The QMX keeps only 80 characters of CW text and
 * rejects a message that would overflow, so each chunk is sent only once [ready] says the radio
 * has room. If it never does, the rest of the queue is dropped and [onDropped] is called.
 */
class CwPacer(
    private val scope: CoroutineScope,
    private val ready: suspend () -> Boolean,
    private val transmit: (String) -> Unit,
    private val onDropped: () -> Unit,
) {
    private val queue = ConcurrentLinkedQueue<String>()
    private var job: Job? = null

    /** Appends [chunks]; starts the sender if it is idle. Call from one thread (the main thread). */
    fun enqueue(chunks: List<String>) {
        if (chunks.isEmpty()) return
        queue.addAll(chunks)
        if (job?.isActive != true) job = scope.launch { pump() }
    }

    /** Drops everything not yet sent. */
    fun clear() {
        queue.clear()
        job?.cancel()
        job = null
    }

    private suspend fun pump() {
        while (true) {
            val chunk = queue.poll() ?: return
            if (!ready()) {
                queue.clear()
                onDropped()
                return
            }
            transmit(chunk)
        }
    }
}

/** Answer to a `TB;KY;` query. [sending]: whether TB says a KY message is in progress, null if unknown. */
data class KyStatus(val reply: String, val sending: Boolean?)

enum class KyRoom { READY, NO_REPLY, WRONG_COMPAT }

/**
 * Waits until the radio can take another KY chunk. A radio that answers "busy" is waited for as long
 * as it takes (70 characters last over half a minute at 20 WPM); only silence is given up on.
 *
 * With the app's TS-480 setting not matching the radio's, "room" would never be reported:
 *  - app on, radio off: the radio answers 2, which TS-480 mode does not have.
 *  - app off, radio on: the radio answers 0 ("busy" to us) although TB says it is not sending.
 */
suspend fun awaitKyRoom(ts480Compat: Boolean, query: suspend () -> KyStatus?, pause: suspend () -> Unit): KyRoom {
    var silent = 0
    var idleBusy = 0
    while (true) {
        val s = query()
        if (s == null) {
            if (++silent >= KY_MAX_SILENT) return KyRoom.NO_REPLY
        } else {
            silent = 0
            if (Cat.kyReady(s.reply, ts480Compat)) return KyRoom.READY
            if (ts480Compat && s.reply.trim() == "2") return KyRoom.WRONG_COMPAT
            idleBusy = if (!ts480Compat && s.sending == false) idleBusy + 1 else 0
            if (idleBusy >= KY_MAX_IDLE_BUSY) return KyRoom.WRONG_COMPAT
        }
        pause()
    }
}

const val KY_MAX_SILENT = 4
/** At one query per 250 ms about 5 s: longer than any single character, even at 5 WPM. */
const val KY_MAX_IDLE_BUSY = 20
