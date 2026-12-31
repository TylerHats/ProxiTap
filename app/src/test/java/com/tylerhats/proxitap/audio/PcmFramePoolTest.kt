package com.tylerhats.proxitap.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class PcmFramePoolTest {

    @Test
    fun pcmFramePool_reusesReleasedStandardBuffersWithoutAllocating() {
        val pool = MediaStreamer.PcmFramePool(frameBytes = 1920, maxPooled = 4)
        val first = pool.acquire()
        assertEquals(1920, first.size)
        pool.release(first)
        assertEquals(1, pool.size())

        val reused = pool.acquire()
        assertSame("Pool must return released ByteArray instance", first, reused)
        assertEquals(0, pool.size())
    }

    @Test
    fun pcmFramePool_capsCapacityAndIgnoresNonStandardSizes() {
        val pool = MediaStreamer.PcmFramePool(frameBytes = 1920, maxPooled = 2)
        val a = pool.acquire()
        val b = pool.acquire()
        val c = pool.acquire()
        val odd = pool.acquire(640)
        assertEquals(640, odd.size)

        pool.release(odd)
        assertEquals(0, pool.size())

        pool.release(a)
        pool.release(b)
        pool.release(c)
        assertEquals(2, pool.size())

        val d = pool.acquire(640)
        assertNotSame(odd, d)
        pool.clear()
        assertEquals(0, pool.size())
    }
}
