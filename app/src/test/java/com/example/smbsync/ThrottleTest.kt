package com.example.smbsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ThrottleTest {
    /** A fake clock: sleeping moves time forward instead of waiting. */
    private class Clock {
        var ns = 0L
        var slept = 0L
        fun sleep(ms: Long) { slept += ms; ns += ms * 1_000_000 }
    }

    @Test
    fun noLimit_neverSleeps() {
        val c = Clock()
        val t = Throttle(0, { c.ns }, c::sleep)
        repeat(100) { t.onBytes(1 shl 20) }
        assertEquals(0, c.slept)
        assertEquals(1 shl 20, t.chunk(1 shl 20))
    }

    @Test
    fun limit_holdsAverageSpeed() {
        val c = Clock()
        val limit = 1024L * 1024 // 1 MB/s
        val t = Throttle(limit, { c.ns }, c::sleep)
        val chunk = t.chunk(1 shl 20)
        assertEquals(128 * 1024, chunk) // an eighth of a second per read
        var total = 0L
        while (total < 10 * limit) { t.onBytes(chunk.toLong()); total += chunk }
        // 10 MB at 1 MB/s with instant reads: about 10 s of sleeping, never faster than the limit.
        val seconds = c.ns / 1e9
        assertTrue("took $seconds s", seconds in 9.9..10.1)
    }

    @Test
    fun slowTransfer_isNotSlowedFurther() {
        val c = Clock()
        val t = Throttle(1024L * 1024, { c.ns }, c::sleep)
        repeat(20) {
            c.ns += 1_000_000_000 // the network itself takes 1 s per 128 KB
            t.onBytes(128 * 1024)
        }
        assertEquals(0, c.slept)
    }

    @Test
    fun smallLimit_usesSmallReads() {
        val t = Throttle(64 * 1024)
        assertEquals(16 * 1024, t.chunk(1 shl 20))
    }

    @Test
    fun copyLoop_shape_keepsAllBytes() {
        // Same loop shape as Smb.copy: throttling must not drop or duplicate data.
        val c = Clock()
        val t = Throttle(256L * 1024, { c.ns }, c::sleep)
        val data = ByteArray(1_000_000) { (it % 251).toByte() }
        val input = ByteArrayInputStream(data)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(t.chunk(1 shl 20))
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            t.onBytes(n.toLong())
        }
        assertTrue(data.contentEquals(out.toByteArray()))
        assertTrue(c.ns / 1e9 > 3.5) // ~3.8 s for 1 MB at 256 KB/s
    }
}
