package com.rocketgod.mayhem.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ownership of the TX job between transmit(), run()'s loop and the driver teardown: exactly one onDone per job. */
class TxSlotTest {
    private fun job(done: MutableList<String?>) =
        HackRfOne.TxJob("test", 100_000_000L, 2_000_000, 0, false, { it.size }, done::add)

    @Test
    fun aJobStoppedBeforeDoTransmitCompletesOnce() {
        val done = mutableListOf<String?>()
        val slot = TxSlot()
        assertTrue(slot.offer(job(done)))
        slot.take()!!.onDone("stopped")   // run(): the stop raced the queue
        assertNull(slot.take())           // teardown: nothing left to complete
        assertEquals(listOf<String?>("stopped"), done)
    }

    @Test
    fun aJobDoTransmitFinishedIsNeverCompletedTwice() {
        val done = mutableListOf<String?>()
        val slot = TxSlot()
        slot.offer(job(done))
        slot.take()!!.onDone("done")      // run() takes the job before doTransmit, which completes it
        assertNull(slot.take())           // teardown: nothing left to complete
        assertEquals(listOf<String?>("done"), done)
    }

    @Test
    fun aQueuedJobRefusesASecondOne() {
        val slot = TxSlot()
        assertTrue(slot.offer(job(mutableListOf())))
        assertFalse(slot.offer(job(mutableListOf())))
        assertFalse(slot.idle)
    }
}
