package de.nyxnord.pocketqmx

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CwPacerTest {
    /** [gate] answers each "does the radio have room?" question: the test decides when and how. */
    private class Rig(scope: kotlinx.coroutines.CoroutineScope) {
        val gate = Channel<Boolean>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()
        var dropped = 0
        var questions = 0
        val pacer = CwPacer(
            scope,
            ready = { questions++; gate.receive() },
            transmit = { sent += it },
            onDropped = { dropped++ },
        )
    }

    @Test fun nothingIsSentUntilTheRadioHasRoom() = runTest {
        val r = Rig(backgroundScope)
        r.pacer.enqueue(listOf("KY A;", "KY B;"))
        runCurrent()
        assertEquals(emptyList<String>(), r.sent)
        r.gate.send(true); runCurrent()
        assertEquals(listOf("KY A;"), r.sent)          // the second chunk waits for its own answer
        r.gate.send(true); runCurrent()
        assertEquals(listOf("KY A;", "KY B;"), r.sent)
        assertEquals(2, r.questions)
    }

    @Test fun refusalDropsTheRestOfTheMessage() = runTest {
        val r = Rig(backgroundScope)
        r.pacer.enqueue(listOf("KY A;", "KY B;", "KY C;"))
        r.gate.send(true); r.gate.send(false); runCurrent()
        assertEquals(listOf("KY A;"), r.sent)
        assertEquals(1, r.dropped)
        // and the pacer is usable again afterwards
        r.pacer.enqueue(listOf("KY D;"))
        r.gate.send(true); runCurrent()
        assertEquals(listOf("KY A;", "KY D;"), r.sent)
    }

    @Test fun textQueuedWhileSendingIsAppendedInOrder() = runTest {
        val r = Rig(backgroundScope)
        r.pacer.enqueue(listOf("KY A;"))
        runCurrent()                                    // sender is now waiting for the radio
        r.pacer.enqueue(listOf("KY B;"))
        r.gate.send(true); r.gate.send(true); runCurrent()
        assertEquals(listOf("KY A;", "KY B;"), r.sent)
    }

    @Test fun clearCancelsPendingChunks() = runTest {
        val r = Rig(backgroundScope)
        r.pacer.enqueue(listOf("KY A;", "KY B;"))
        runCurrent()
        r.pacer.clear()
        r.gate.send(true); runCurrent()
        assertEquals(emptyList<String>(), r.sent)
        r.pacer.enqueue(listOf("KY C;"))
        runCurrent()
        assertEquals(listOf("KY C;"), r.sent)            // the earlier "true" answer is still queued in the gate
    }

    @Test fun emptyEnqueueDoesNothing() = runTest {
        val r = Rig(backgroundScope)
        r.pacer.enqueue(emptyList()); runCurrent()
        assertEquals(0, r.questions)
    }
}
