package dev.aaa1115910.bv.kaze

import android.os.SystemClock
import dev.aaa1115910.bilisubtitle.entity.SubtitleItem
import dev.aaa1115910.bilisubtitle.entity.Timestamp
import dev.aaa1115910.bv.player.AbstractVideoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.util.TreeMap

private data class Cue(val start: Long, val end: Long, val text: String, val translated: String? = null) {
    fun asItem(value: String) = SubtitleItem(timestamp(start), timestamp(end - 1), value, isAI = true)

    private fun timestamp(ms: Long) = Timestamp(
        (ms / 3600000).toInt(), (ms / 60000 % 60).toInt(), (ms / 1000 % 60).toInt(), (ms % 1000).toInt()
    )
}

/** Session-local cache. Only a contiguous prefix of completed translations can be skipped on rewind. */
internal class VodCaptions(
    private val options: KazeOptions,
    private val display: (SubtitleItem?, SubtitleItem?) -> Unit,
    private val status: (String) -> Unit,
) {
    private val cues = TreeMap<Long, Cue>()
    private val coverage = TreeMap<Long, Long>()
    private var shown: Cue? = null
    private var seekRequested = false

    fun onSeeked() {
        seekRequested = true
    }

    private fun markComplete(start: Long, end: Long) {
        if (end <= start) return
        val left = coverage.floorEntry(start)?.takeIf { it.value >= start }?.key ?: start
        val right = maxOf(end, coverage.floorEntry(end)?.value ?: end)
        coverage.subMap(left, true, right, true).clear()
        coverage[left] = right
    }

    private fun show(position: Long) {
        val cue = cues.floorEntry(position)?.value?.takeIf { position < it.end }
        if (cue == shown) return
        shown = cue
        val primary = cue?.asItem(cue.translated ?: cue.text)
        val secondary = cue?.takeIf { options.bilingual && it.translated != null && it.text != it.translated }
            ?.let { it.asItem(it.text) }
        display(primary, secondary)
    }

    private inner class Generation(
        val id: Int, val start: Long, val client: KazeSocket, val audio: SharedVodAudio,
    ) {
        val horizon = MutableStateFlow(0L)
        val allowance = MutableStateFlow(0L)
        var decoder: Job? = null
        var window = 0L
        val readyAt = SystemClock.elapsedRealtime()
        val pending = mutableMapOf<Long, Cue>()
        private val ordered = LinkedHashMap<Long, Long>()

        fun handle(scope: CoroutineScope, event: JSONObject): Boolean {
            when (event.getString("type")) {
                "channel.ready" -> {
                    check(decoder == null)
                    window = event.getLong("window_frames")
                    check(window > 0)
                    allowance.value = window
                    status("识别中")
                    decoder = scope.launch(Dispatchers.IO) { feed() }
                }
                "lang.detected" -> status("识别中 · ${kazeLanguage(event.getString("lang"))}")
                "audio.ack" -> allowance.value = maxOf(allowance.value, event.getLong("consumed_frames") + window)
                "subtitle.commit" -> {
                    val segment = event.getLong("segment_id")
                    val cue = Cue(event.getLong("start_ms"), event.getLong("end_ms"), event.getString("text"))
                    check(cue.start >= start && cue.end > cue.start)
                    cues[cue.start] = cue
                    ordered[segment] = cue.end
                    if (event.getBoolean("translation_pending")) pending[segment] = cue
                }
                "subtitle.translated" -> {
                    val cue = pending.remove(event.getLong("segment_id")) ?: return false
                    cues[cue.start] = cue.copy(translated = event.getString("translated"))
                }
                "error" -> {
                    if (event.optBoolean("fatal", true)) throw IOException(kazeError(event.optString("code")))
                    pending.remove(event.getLong("segment_id"))
                    status("部分译文不可用，显示原文")
                }
                "stream.done" -> {
                    check(pending.isEmpty())
                    markComplete(start, event.getLong("end_ms"))
                    status("已完成")
                    return true
                }
            }
            while (ordered.isNotEmpty()) {
                val first = ordered.entries.first()
                if (pending.containsKey(first.key)) break
                markComplete(start, first.value)
                ordered.remove(first.key)
            }
            return false
        }

        private suspend fun CoroutineScope.feed() {
            var sent = 0L
            val end = try {
                decodeVodAudio(audio, start, id) { pts, bytes ->
                    allowance.first { it > sent }
                    horizon.first { it > pts }
                    ensureActive()
                    client.audio(bytes)
                    sent++
                }
            } catch (e: Exception) {
                // Native reads may fail after seek cancellation. Do not fail the replacement decoder.
                ensureActive()
                throw e
            }
            ensureActive()
            if (end == null) throw IOException("当前位置没有可解码的音频")
            client.end(id, end)
        }

        fun cancel() {
            decoder?.cancel()
            for (cue in pending.values) if (cues[cue.start] === cue) cues.remove(cue.start)
        }
    }

    /** All playback state, generations and UI updates are confined to the main dispatcher. */
    suspend fun run(audio: SharedVodAudio, player: AbstractVideoPlayer) = coroutineScope {
        shown = null
        seekRequested = false
        var client: KazeSocket? = null
        var generation: Generation? = null
        var serial = 0
        var last = -1L
        var sampledAt = 0L
        var settleAt = 0L
        var pausedAt = 0L
        var finished = false
        try {
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                val position = player.currentPosition.coerceAtLeast(0)
                val speed = player.speed.coerceIn(0.25f, 5f)
                val playing = player.isPlaying && !player.isBuffering
                val ahead = (15_000 * speed).toLong().coerceIn(10_000, 45_000)
                val jump = seekRequested || (last >= 0 && (position < last - 300 ||
                    position - last > (now - sampledAt) * speed + 1500))
                seekRequested = false
                last = position
                sampledAt = now
                if (jump) {
                    generation?.cancel()
                    generation = null
                    finished = false
                    settleAt = now + 280
                }

                if (playing) pausedAt = 0L else if (pausedAt == 0L) pausedAt = now
                val resume = coverage.floorEntry(position)?.value?.coerceAtLeast(position) ?: position
                val needsAudio = resume < position + ahead && (player.duration <= 0 || resume < player.duration)
                if (generation == null && !finished && playing && now >= settleAt && needsAudio) {
                    if (client == null) {
                        client = KazeSocket(options)
                        serial = 0
                    }
                    val next = Generation(++serial, resume, client, audio)
                    generation = next
                    status("连接中")
                    client.switch(next.id, options)
                }
                val active = generation
                if (active != null) {
                    active.horizon.value = if (playing) position + ahead else 0
                    if (active.decoder == null && now - active.readyAt > 15_000) throw IOException("风语连接超时")
                    while (true) {
                        val result = active.client.events.tryReceive()
                        result.exceptionOrNull()?.let { throw it }
                        val event = result.getOrNull() ?: break
                        if (event.optInt("generation") != active.id) continue
                        if (active.handle(this, event)) {
                            finished = true
                            generation = null
                            break
                        }
                    }
                }
                if (client != null && (finished || (!playing && now - pausedAt >= 30_000) ||
                        (generation == null && now >= settleAt && (!needsAudio || !playing)))) {
                    generation?.cancel()
                    generation = null
                    client.close()
                    client = null
                }
                show(position)
                delay(100)
            }
        } finally {
            generation?.cancel()
            client?.close()
        }
    }
}
