package com.rocketgod.mayhem.usb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The HackRfOne.streamLoop stall decision that hands a dead async request pool back to run() for a rebuild. */
class StreamStallTest {
    @Test
    fun silenceForOverTwoSecondsRequestsARebuild() {
        val stall = StreamStall(2_000L, 0L)
        assertFalse(stall.stalled(2_000L))
        assertTrue(stall.stalled(2_001L))
    }

    @Test
    fun aRunOfEmptyWaitsRequestsARebuild() {
        val stall = StreamStall(2_000L, 0L)
        repeat(StreamStall.EMPTY_WAITS - 1) { stall.emptyWait() }
        assertFalse(stall.stalled(0L))
        stall.emptyWait()
        assertTrue(stall.stalled(0L))
    }

    @Test
    fun healthyBuffersNeverRequestARebuild() {
        val stall = StreamStall(2_000L, 0L)
        var now = 0L
        // 100 s of 500 ms ticks with a buffer on each tick: five timed-out waits then a request, like the real loop.
        repeat(200) {
            now += 500L
            assertFalse(stall.stalled(now))
            repeat(5) { stall.emptyWait() }
            assertFalse(stall.stalled(now))
            stall.request()
            stall.data(now)
            assertFalse(stall.stalled(now))
        }
    }
}
