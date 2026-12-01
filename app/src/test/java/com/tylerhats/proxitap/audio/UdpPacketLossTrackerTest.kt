package com.tylerhats.proxitap.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UdpPacketLossTrackerTest {

    @Test
    fun tracksZeroLossAndWraparoundCleanly() {
        val tracker = UdpPacketLossTracker(windowSize = 100)
        for (seq in 65530 until DirectUdpAudioStreamer.SEQ_MOD) {
            tracker.trackPacket(seq)
        }
        for (seq in 0..10) {
            tracker.trackPacket(seq)
        }
        assertEquals(0f, tracker.getLossRate(), 0.001f)
    }

    @Test
    fun detectsDroppedPackets() {
        val tracker = UdpPacketLossTracker(windowSize = 100)
        tracker.trackPacket(10)
        tracker.trackPacket(11)
        // Drop 12, 13
        tracker.trackPacket(14)
        // Received 3 out of 5 expected -> 40% loss
        assertEquals(40f, tracker.getLossRate(), 0.1f)
    }

    @Test
    fun handlesSenderRestartGracefully() {
        val tracker = UdpPacketLossTracker(windowSize = 100)
        for (seq in 0..40) {
            tracker.trackPacket(seq)
        }
        assertEquals(0f, tracker.getLossRate(), 0.001f)

        // Sender restarts from seq 0
        for (seq in 0..10) {
            tracker.trackPacket(seq)
        }
        assertTrue("Restart must not cause massive bogus loss", tracker.getLossRate() < 5f)
    }
}
