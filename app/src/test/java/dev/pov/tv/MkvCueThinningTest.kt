package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class MkvCueThinningTest {
    /** A CuePoint: time (ms, 4 bytes) and a track position block. */
    private fun cuePoint(time: Long, position: Long): ByteArray {
        val positions = byteArrayOf(0xF7.toByte(), 0x81.toByte(), 0x01, 0xF1.toByte(), 0x88.toByte()) +
            ByteArray(8) { (position ushr (8 * (7 - it))).toByte() }
        val body = byteArrayOf(0xB3.toByte(), 0x84.toByte()) + ByteArray(4) { (time ushr (8 * (3 - it))).toByte() } +
            byteArrayOf(0xB7.toByte(), (0x80 or positions.size).toByte()) + positions
        return byteArrayOf(0xBB.toByte(), (0x80 or body.size).toByte()) + body
    }

    private fun cues(children: List<ByteArray>): ByteArray {
        val content = ByteArrayOutputStream().apply { children.forEach { write(it) } }.toByteArray()
        val size = ByteArray(8).also { it[0] = 0x01; for (i in 1..7) it[i] = (content.size.toLong() ushr (8 * (7 - i))).toByte() }
        return byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B) + size + content
    }

    /** The times of the CuePoints in [bytes], and whether a Void element fills the rest. */
    private fun times(bytes: ByteArray): Pair<List<Long>, Boolean> {
        var at = 12; val out = ArrayList<Long>()
        while (at < bytes.size) {
            if (bytes[at] == 0xEC.toByte()) {
                var size = 0L; for (i in 2..8) size = (size shl 8) or (bytes[at + i].toLong() and 0xFF)
                return out to (at + 9 + size == bytes.size.toLong())
            }
            val length = bytes[at + 1].toInt() and 0x7F
            var time = 0L; for (i in 0 until 4) time = (time shl 8) or (bytes[at + 4 + i].toLong() and 0xFF)
            out += time; at += 2 + length
        }
        return out to false
    }

    @Test fun bloatedIndexKeepsAboutOnePointASecondAndItsSize() {
        // A point every 40 ms (every frame at 25 fps) for 60 s.
        val original = cues((0 until 1500).map { cuePoint(it * 40L, 1000L + it * 5000L) })
        val result = MkvCueThinning.thin(original)
        assertNotNull(result)
        val (thinned, before, after) = result!!
        assertEquals(original.size, thinned.size)
        assertEquals(1500, before)
        val (kept, voidFills) = times(thinned)
        assertEquals(after, kept.size)
        assertEquals(true, voidFills)
        assertEquals(0L, kept.first()); assertEquals(1499 * 40L, kept.last())
        kept.zipWithNext().dropLast(1).forEach { (a, b) -> assertEquals(true, b - a >= 1000) }
        assertEquals(true, kept.size in 60..62)
    }

    @Test fun normalIndexIsLeftAlone() {
        assertNull(MkvCueThinning.thin(cues((0 until 120).map { cuePoint(it * 2000L, it * 9000L) })))
    }

    @Test fun unexpectedLayoutIsLeftAlone() {
        val points = (0 until 500).map { cuePoint(it * 40L, it * 100L) }
        assertNull(MkvCueThinning.thin(cues(points + listOf(byteArrayOf(0xA1.toByte(), 0x81.toByte(), 0x00)))))
        val broken = cues(points).copyOf(cues(points).size - 3)
        assertNull(MkvCueThinning.thin(broken))
        assertNull(MkvCueThinning.thin(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x80.toByte())))
    }
}
