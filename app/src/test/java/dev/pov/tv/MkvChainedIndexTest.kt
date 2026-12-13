package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class MkvChainedIndexTest {
    private fun id(value: Long): ByteArray {
        val length = when { value > 0xFFFFFF -> 4; value > 0xFFFF -> 3; value > 0xFF -> 2; else -> 1 }
        return ByteArray(length) { (value ushr (8 * (length - 1 - it))).toByte() }
    }
    /** An 8-byte size, as mkvmerge writes for big elements. */
    private fun size(value: Long) = ByteArray(8) { if (it == 0) 0x01 else (value ushr (8 * (7 - it))).toByte() }
    private fun el(idValue: Long, body: ByteArray) = id(idValue) + size(body.size.toLong()) + body
    private fun uint(value: Long, width: Int) = ByteArray(width) { (value ushr (8 * (width - 1 - it))).toByte() }
    private fun seek(target: Long, position: Long) = el(0x4DBB, el(0x53AB, uint(target, 4)) + el(0x53AC, uint(position, 4)))

    /** An MKV laid out like PlavioHD's Pixeldrain episodes: the opening seek head points only at a second one at the end. */
    private fun chained(): Pair<ByteArray, Long> {
        val header = el(0x1A45DFA3, byteArrayOf(0x42, 0x82.toByte(), 0x88.toByte()) + "matroska".toByteArray())
        val middle = el(0xEC, ByteArray(36)) + el(0x1549A966, ByteArray(40)) + el(0x1654AE6B, ByteArray(60)) +
            el(0x1F43B675, ByteArray(200_000) { (it % 251).toByte() })
        val firstHeadLength = seek(0x114D9B74, 0).size + 12 // id (4) + 8-byte size
        val cuesAt = (firstHeadLength + middle.size).toLong()
        val cues = el(0x1C53BB6B, ByteArray(120))
        val secondAt = cuesAt + cues.size
        val second = el(0x114D9B74, seek(0x1549A966, firstHeadLength.toLong()) + seek(0x1C53BB6B, cuesAt))
        val firstHead = el(0x114D9B74, seek(0x114D9B74, secondAt))
        val segmentBody = firstHead + middle + cues + second
        return header + el(0x18538067, segmentBody) to cuesAt
    }

    private fun readAll(source: DataSource, bytes: ByteArray): ByteArray {
        source.open(DataSpec.Builder().setUri(Uri.parse("https://pixeldrain.invalid/api/file/x")).build())
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(7_000)
        while (true) { val count = source.read(buffer, 0, buffer.size); if (count == C.RESULT_END_OF_INPUT) break; out.write(buffer, 0, count) }
        source.close()
        return out.toByteArray().also { assertEquals(bytes.size, it.size) }
    }

    @Test fun `a seek head that only points at another one is rewritten to point at the Cues`() {
        val (file, cuesAt) = chained()
        val factory = DataSource.Factory { ByteArrayDataSource(file) }
        val served = readAll(MkvChainedIndex.Factory(factory).createDataSource(), file)
        val plan = MkvChainedIndex.plan(file, MkvChainedIndex.HEAD_BYTES)
        assertNotNull(plan)
        // The rewritten opening lists Cues, at the right place, and nothing else changed.
        assertNull("the served opening now lists Cues itself", MkvChainedIndex.plan(served, MkvChainedIndex.HEAD_BYTES))
        val firstHead = MkvChainedIndex.seekEntries(served, plan!!.segmentStart.toInt(), served.size)!!
        assertEquals(cuesAt, firstHead.single().let { assertEquals(MkvChainedIndex.CUES, it.target); it.position })
        val changed = file.indices.filter { file[it] != served[it] }
        assertEquals(true, changed.all { it in plan.idValueAt until plan.idValueAt + 4 || it in plan.positionAt until plan.positionAt + plan.positionWidth })
    }

    @Test fun `an ordinary MKV passes through byte for byte`() {
        val header = el(0x1A45DFA3, byteArrayOf(0x42, 0x82.toByte(), 0x88.toByte()) + "matroska".toByteArray())
        val body = el(0x114D9B74, seek(0x1C53BB6B, 5000)) + el(0x1F43B675, ByteArray(20_000) { (it % 13).toByte() })
        val file = header + el(0x18538067, body)
        assertArrayEquals(file, readAll(MkvChainedIndex.Factory(DataSource.Factory { ByteArrayDataSource(file) }).createDataSource(), file))
        val notMkv = ByteArray(30_000) { (it * 7).toByte() }
        assertArrayEquals(notMkv, readAll(MkvChainedIndex.Factory(DataSource.Factory { ByteArrayDataSource(notMkv) }).createDataSource(), notMkv))
    }
}
