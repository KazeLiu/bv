package dev.aaa1115910.bv.kaze

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Runs on IO. The media clock is the decoder PTS, not the player's wall clock or playback speed. */
internal suspend fun decodeVodAudio(
    audio: SharedVodAudio, fromMs: Long, generation: Int,
    send: suspend (Long, ByteArray) -> Unit,
): Long? {
    val extractor = MediaExtractor()
    val context = currentCoroutineContext()
    try {
        extractor.setDataSource(object : MediaDataSource() {
            private val reader = audio.Reader()
            override fun getSize() = audio.length
            override fun close() = Unit
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
                if (context.job.isActive) reader.readAt(position, buffer, offset, size) else -1
        })
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: error("无可用音轨")
        extractor.selectTrack(track)
        if (fromMs > 0) extractor.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val format = extractor.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val pcm = PcmFrames(fromMs, generation, send)
            var inputEnded = false
            while (true) {
                context.ensureActive()
                if (!inputEnded) {
                    val index = codec.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        val size = extractor.readSampleData(requireNotNull(codec.getInputBuffer(index)), 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 5_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) pcm.configure(codec.outputFormat)
                if (index < 0) continue
                try {
                    if (info.size > 0) {
                        val output = requireNotNull(codec.getOutputBuffer(index))
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        pcm.accept(output.order(ByteOrder.LITTLE_ENDIAN), info.presentationTimeUs)
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return pcm.finish()
            }
        } finally {
            codec.release()
        }
    } finally {
        extractor.release()
    }
}

private class PcmFrames(
    private val fromMs: Long, private val generation: Int,
    private val send: suspend (Long, ByteArray) -> Unit,
) {
    private var channels = 0
    private var rate = 0
    private var floating = false
    private var weight = 0
    private var sum = 0L
    private var pts = -1L
    private var packet = ByteBuffer.allocate(1296).order(ByteOrder.LITTLE_ENDIAN).apply { position(16) }

    fun configure(format: MediaFormat) {
        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val encoding = if (format.containsKey("pcm-encoding")) format.getInteger("pcm-encoding")
            else AudioFormat.ENCODING_PCM_16BIT
        floating = encoding == AudioFormat.ENCODING_PCM_FLOAT
        require(rate > 0 && channels > 0 && (floating || encoding == AudioFormat.ENCODING_PCM_16BIT))
    }

    suspend fun accept(input: ByteBuffer, startUs: Long) {
        val stride = channels * if (floating) 4 else 2
        check(stride > 0)
        if (pts < 0) {
            val skip = ((fromMs * 1000 - startUs).coerceAtLeast(0) * rate + 999_999) / 1_000_000
            if (skip >= input.remaining() / stride) return
            input.position(input.position() + skip.toInt() * stride)
            pts = maxOf(fromMs, (startUs + 500) / 1000)
        }
        // Carry fractional weights across codec buffers, including 44.1 kHz input.
        while (input.remaining() >= stride) {
            var mono = 0
            repeat(channels) {
                mono += if (floating) (input.float.coerceIn(-1f, 1f) * 32767f).roundToInt()
                    else input.short.toInt()
            }
            mono /= channels
            var remaining = 16_000
            while (remaining > 0) {
                val take = minOf(remaining, rate - weight)
                sum += mono.toLong() * take
                remaining -= take
                weight += take
                if (weight == rate) {
                    packet.putShort((sum / rate).toShort())
                    weight = 0
                    sum = 0
                    if (!packet.hasRemaining()) flush()
                }
            }
        }
    }

    private suspend fun flush() {
        packet.order(ByteOrder.BIG_ENDIAN).putInt(0, 0x54560101).putInt(4, generation).putLong(8, pts)
        send(pts, packet.array())
        pts += 40
        packet = ByteBuffer.allocate(1296).order(ByteOrder.LITTLE_ENDIAN).apply { position(16) }
    }

    suspend fun finish(): Long? {
        if (pts < 0) return null
        if (weight > 0) packet.putShort((sum / weight).toShort())
        val samples = (packet.position() - 16) / 2
        val end = pts + (samples + 15) / 16
        if (samples > 0) flush()
        return end
    }
}
