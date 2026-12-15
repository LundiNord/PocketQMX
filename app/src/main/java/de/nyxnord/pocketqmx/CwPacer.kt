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
