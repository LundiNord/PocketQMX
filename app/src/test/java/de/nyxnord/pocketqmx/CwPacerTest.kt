package de.nyxnord.pocketqmx

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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

    // ---- waiting for room, against a simulated radio

    /** 80-character KY buffer emptied at [msPerChar]; answers and overflows like the CAT manual says. */
    private class FakeRadio(val scope: TestScope, val compat: Boolean, val msPerChar: Long = 520) {
        var sent = ""
        var overflows = 0
        private var emptyAt = 0L
        private val now get() = scope.testScheduler.currentTime
        private val left get() = ((emptyAt - now).coerceAtLeast(0) + msPerChar - 1) / msPerChar

        fun key(cmd: String) {
            val text = cmd.removePrefix("KY ").removeSuffix(";")
            if (left + text.length > 80) { overflows++; return }
            emptyAt = maxOf(now, emptyAt) + text.length * msPerChar
            sent += text
        }

        fun status() = KyStatus(
            when {
                compat -> if (left + 24 <= 80) "0" else "1"
                left == 0L -> "2"
                left > 60 -> "1"
                else -> "0"
            },
            sending = left > 0,
        )
    }

    private fun TestScope.pacer(radio: FakeRadio, appCompat: Boolean, dropped: () -> Unit) = CwPacer(
        backgroundScope,
        ready = { awaitKyRoom(appCompat, { delay(20); radio.status() }, { delay(250) }) == KyRoom.READY },
        transmit = radio::key,
        onDropped = dropped,
    )

    @Test fun longTextIsSentCompletely() = runTest {
        for (compat in listOf(false, true)) {
            val radio = FakeRadio(this, compat)
            var drops = 0
            val text = "CQ TEST DE DL1ABC ".repeat(14).trim()    // about 2 minutes at 20 WPM
            pacer(radio, compat) { drops++ }.enqueue(Cat.kyCommands(text, compat))
            advanceTimeBy(300_000)
            assertEquals(text, radio.sent.trim())
            assertEquals(0, drops)
            assertEquals(0, radio.overflows)
        }
    }

    @Test fun secondMessageWaitsForTheFirst() = runTest {
        val radio = FakeRadio(this, false)
        var drops = 0
        val p = pacer(radio, false) { drops++ }
        p.enqueue(Cat.kyCommands("CQ CQ DE DL1ABC K", false))
        advanceTimeBy(1_000)
        p.enqueue(Cat.kyCommands("TU 5NN K", false))
        advanceTimeBy(60_000)
        assertEquals("CQ CQ DE DL1ABC KTU 5NN K", radio.sent)
        assertEquals(0, drops)
    }

    @Test fun silentRadioIsGivenUpOn() = runTest {
        var asked = 0
        assertEquals(KyRoom.NO_REPLY, awaitKyRoom(false, { asked++; null }, { delay(250) }))
        assertEquals(KY_MAX_SILENT, asked)
    }

    @Test fun oneMissedAnswerIsNotSilence() = runTest {
        val answers = ArrayDeque(listOf(null, null, null, KyStatus("0", true), null, null, null, KyStatus("2", false)))
        assertEquals(KyRoom.READY, awaitKyRoom(false, { answers.removeFirst() }, { delay(250) }))
    }

    @Test fun mismatchedCompatSettingIsReportedNotWaitedForForever() = runTest {
        // app off, radio on: idle radio answers 0
        assertEquals(KyRoom.WRONG_COMPAT, awaitKyRoom(false, { KyStatus("0", false) }, { delay(250) }))
        // app on, radio off: idle radio answers 2
        assertEquals(KyRoom.WRONG_COMPAT, awaitKyRoom(true, { KyStatus("2", false) }, { delay(250) }))
    }
}
