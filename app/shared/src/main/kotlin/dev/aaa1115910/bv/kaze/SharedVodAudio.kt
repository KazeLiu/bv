package dev.aaa1115910.bv.kaze

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

// Ktor uses an exclusive end index, not a byte count. A seek can start
// anywhere in a cached block, including after its midpoint.
internal suspend fun ByteWriteChannel.writeAudioSlice(block: ByteArray, offset: Int, count: Int) {
    writeFully(block, offset, offset + count)
}

/** One immutable DASH representation. The player, sidx probe and decoder share aligned ranges. */
internal class SharedVodAudio(
    private val upstream: String,
    private val referer: String?,
    private val userAgent: String,
) : Closeable {
    private val path = "/${UUID.randomUUID()}/audio.m4s"
    private val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        routing {
            get(path) { serve(call, false) }
            head(path) { serve(call, true) }
        }
    }
    private val lock = Any()
    private val slots = LinkedHashMap<Long, Int>(16, 0.75f, true)
    private val loading = mutableMapOf<Long, FutureTask<ByteArray>>()
    private val calls = mutableSetOf<Call>()
    private lateinit var store: RandomAccessFile
    private var closed = false
    private var started = false
    @Volatile var length = 0L
        private set
    lateinit var url: String
        private set

    suspend fun open(directory: File) = withContext(Dispatchers.IO) {
        // Unlink after opening: a killed process cannot leave media behind in the cache directory.
        val file = File.createTempFile("bv-audio-", ".tmp", directory)
        store = RandomAccessFile(file, "rw")
        if (!file.delete()) throw IOException("音频临时文件不可用")
        block(0)
        server.start(wait = false)
        started = true
        url = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}$path"
    }

    private fun download(start: Long): ByteArray {
        val end = if (length == 0L) BLOCK - 1L else minOf(length - 1, start + BLOCK - 1)
        val request = Request.Builder().url(upstream)
            .header("Range", "bytes=$start-$end")
            .header("Accept-Encoding", "identity")
            .header("User-Agent", userAgent)
            .apply { referer?.let { header("Referer", it) } }
            .build()
        val call = http.newCall(request)
        synchronized(lock) {
            if (closed) throw IOException("音轨已关闭")
            calls.add(call)
        }
        try {
            return call.execute().use { response ->
                val match = contentRange.matchEntire(response.header("Content-Range").orEmpty())
                if (response.code != 206 || match == null) throw IOException("音轨不支持分段读取")
                val (from, to, total) = match.destructured
                val size = total.toLong()
                if (size <= start || from.toLong() != start || to.toLong() != minOf(end, size - 1) ||
                    (length != 0L && length != size)
                ) throw IOException("音轨字节范围错误")
                length = size
                val count = (minOf(end, size - 1) - start + 1).toInt()
                response.body.source().readByteArray(count.toLong())
            }
        } finally {
            synchronized(lock) { calls.remove(call) }
        }
    }

    // Keep disk I/O serialized, never hold the lock during a CDN request.
    private fun block(start: Long): ByteArray {
        val task = synchronized(lock) {
            if (closed) throw IOException("音轨已关闭")
            slots[start]?.let { slot ->
                val data = ByteArray(minOf(BLOCK.toLong(), length - start).toInt())
                store.seek(slot.toLong() * BLOCK)
                store.readFully(data)
                return data
            }
            loading.getOrPut(start) {
                FutureTask {
                    val bytes = download(start)
                    synchronized(lock) {
                        if (closed) throw IOException("音轨已关闭")
                        val slot = if (slots.size < MAX_BLOCKS) slots.size else {
                            // Keep the initialization segment for decoder restarts on seek.
                            slots.remove(slots.keys.first { it != 0L })!!
                        }
                        store.seek(slot.toLong() * BLOCK)
                        store.write(bytes)
                        slots[start] = slot
                    }
                    bytes
                }
            }
        }
        task.run()
        return try {
            task.get()
        } catch (e: ExecutionException) {
            throw IOException("音轨分段读取失败", e.cause)
        } finally {
            synchronized(lock) { if (loading[start] === task && task.isDone) loading.remove(start) }
        }
    }

    inner class Reader {
        private var offset = -1L
        private var data = ByteArray(0)
        fun readAt(position: Long, buffer: ByteArray, target: Int, size: Int): Int {
            if (position < 0 || position >= length) return -1
            val start = position / BLOCK * BLOCK
            if (offset != start) {
                data = block(start)
                offset = start
            }
            val local = (position - start).toInt()
            val count = minOf(size, data.size - local)
            data.copyInto(buffer, target, local, local + count)
            return count
        }
    }

    private fun range(header: String): LongRange? {
        val (left, right) = byteRange.matchEntire(header)?.destructured ?: return null
        if (left.isEmpty()) {
            val suffix = right.toLongOrNull()?.takeIf { it > 0 } ?: return null
            return maxOf(0L, length - suffix) until length
        }
        val start = left.toLongOrNull() ?: return null
        val end = if (right.isEmpty()) length - 1 else right.toLongOrNull() ?: return null
        if (start >= length || start > end) return null
        return start..minOf(end, length - 1)
    }

    private suspend fun serve(call: ApplicationCall, head: Boolean) {
        val header = call.request.headers[HttpHeaders.Range]
        val bytes = if (header == null) 0L until length else range(header)
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        if (bytes == null) {
            call.response.header(HttpHeaders.ContentRange, "bytes */$length")
            call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
            return
        }
        if (header != null) {
            call.response.header(HttpHeaders.ContentRange, "bytes ${bytes.first}-${bytes.last}/$length")
        }
        call.respond(object : OutgoingContent.WriteChannelContent() {
            override val status = if (header == null) HttpStatusCode.OK else HttpStatusCode.PartialContent
            override val contentLength = bytes.last - bytes.first + 1
            override val contentType = ContentType.parse("audio/mp4")
            override suspend fun writeTo(channel: ByteWriteChannel) {
                if (head) return
                var cursor = bytes.first
                while (cursor <= bytes.last) {
                    val start = cursor / BLOCK * BLOCK
                    val block = withContext(Dispatchers.IO) { block(start) }
                    val local = (cursor - start).toInt()
                    val count = minOf((block.size - local).toLong(), bytes.last - cursor + 1).toInt()
                    channel.writeAudioSlice(block, local, count)
                    channel.flush()
                    cursor += count
                }
            }
        })
    }

    fun dispose() {
        CoroutineScope(Dispatchers.IO).launch { close() }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            calls.forEach { it.cancel() }
            if (::store.isInitialized) store.close()
        }
        if (started) server.stop(0, 500)
    }

    companion object {
        private const val BLOCK = 256 * 1024
        private const val MAX_BLOCKS = 256 // 64 MiB per active source, not on the Java heap.
        private val byteRange = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)
        private val contentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        private val http = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build()
    }
}
