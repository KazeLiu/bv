package dev.aaa1115910.bv.kaze

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readFully
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

class SharedVodAudioTest {
    @Test
    fun seekAcrossBlockBoundaryWritesExactRange() = runBlocking {
        val channel = ByteChannel()
        val first = ByteArray(256 * 1024) { it.toByte() }
        val second = byteArrayOf(9, 8, 7, 6)
        // Reproduce a real seek during a resolution change, then a bounded range.
        val offset = 185_723
        val expected = first.copyOfRange(offset, first.size) + second.take(3).toByteArray()
        val result = ByteArray(expected.size)
        withTimeout(5000) {
            launch {
                channel.writeAudioSlice(first, offset, first.size - offset)
                channel.writeAudioSlice(second, 0, 3)
                channel.flushAndClose()
            }
            channel.readFully(result)
            assertTrue(channel.isClosedForRead)
        }
        assertContentEquals(expected, result)
    }
}
