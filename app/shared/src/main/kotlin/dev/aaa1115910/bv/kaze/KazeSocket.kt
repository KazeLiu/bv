package dev.aaa1115910.bv.kaze

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit

internal fun kazeError(code: String) = when (code) {
    "language_unavailable" -> "服务端未安装所选识别语言"
    "language_detection_failed" -> "未能辨识语言，请指定原声语言"
    "model_pool_busy" -> "识别模型忙，请稍后重试"
    "translation_language_unsupported", "translation_model_missing" -> "此语言暂无翻译模型，可改用仅听写"
    "model_load_failed" -> "识别模型加载失败"
    else -> "服务端拒绝处理本段音频"
}

internal class KazeSocket(options: KazeOptions) : Closeable {
    val events = Channel<JSONObject>(128)
    private val socket = http.newWebSocket(
        Request.Builder().url(options.endpoint).header("Authorization", "Bearer ${options.token}").build(),
        object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    if (!events.trySend(JSONObject(text)).isSuccess) {
                        events.close(IOException("风语消息积压"))
                        webSocket.cancel()
                    }
                } catch (_: JSONException) {
                    events.close(IOException("风语响应格式错误"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                events.close(IOException(when (response?.code) {
                    401, 403 -> "访问令牌无效"
                    404 -> "服务端尚不支持 /ws/vod"
                    503 -> "风语会话已满"
                    else -> "无法连接风语服务"
                }))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                events.close(IOException("风语连接已关闭"))
            }
        }
    )

    fun switch(generation: Int, options: KazeOptions) {
        val message = JSONObject().put("type", "channel.switch").put("generation", generation)
            .put("channel_name", "").put("source_lang", options.source)
            .put("target_lang", "zh-CN").put("transcribe_only", options.transcribe)
            .put("translation_model", "auto")
        if (!socket.send(message.toString())) throw IOException("风语连接已断开")
    }

    fun audio(packet: ByteArray) {
        if (!socket.send(packet.toByteString())) throw IOException("风语音频发送失败")
    }

    fun end(generation: Int, endMs: Long) {
        val message = JSONObject().put("type", "stream.end").put("generation", generation).put("end_ms", endMs)
        if (!socket.send(message.toString())) throw IOException("风语连接已断开")
    }

    override fun close() {
        socket.cancel()
        events.cancel()
    }

    companion object {
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .pingInterval(20, TimeUnit.SECONDS).build()
    }
}

internal suspend fun checkKazeService(options: KazeOptions): String = try {
    KazeSocket(options).use { client ->
        client.switch(1, options)
        val reply = withTimeoutOrNull(12_000) { client.events.receive() }
        when (reply?.optString("type")) {
            "channel.ready" -> "已连接，点播接口可用"
            "error" -> kazeError(reply.optString("code"))
            else -> "未收到点播就绪消息"
        }
    }
} catch (e: IOException) {
    e.message ?: "连接失败"
}
