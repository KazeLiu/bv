package dev.aaa1115910.bv.kaze

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Keep the service credential out of BV's settings export and out of saved Compose state.
class KazeSettings(context: Context) {
    private val prefs = context.getSharedPreferences("kaze_vod", Context.MODE_PRIVATE)
    val enabled = prefs.getBoolean("enabled", false)
    val auto = prefs.getBoolean("auto", false)
    val address = prefs.getString("address", "").orEmpty()
    val token = prefs.getString("token", "").orEmpty()
    val source = prefs.getString("source", "auto").orEmpty()
    val transcribe = prefs.getBoolean("transcribe", false)
    val bilingual = prefs.getBoolean("bilingual", true)
    val summary get() = when {
        !enabled -> "关闭"
        auto -> "无中文字幕时自动开启"
        else -> "在字幕菜单手动开启"
    }

    internal fun options() = KazeOptions(address, token, source, transcribe, bilingual)

    internal fun save(enabled: Boolean, auto: Boolean, options: KazeOptions) {
        prefs.edit().putBoolean("enabled", enabled).putBoolean("auto", auto)
            .putString("address", options.address).putString("token", options.token)
            .putString("source", options.source).putBoolean("transcribe", options.transcribe)
            .putBoolean("bilingual", options.bilingual).apply()
    }
}

internal class KazeOptions(
    val address: String, val token: String, val source: String,
    val transcribe: Boolean, val bilingual: Boolean,
) {
    val endpoint get() = address.trimEnd('/').removeSuffix("/ws/vod") + "/ws/vod"

    fun problem(): String? {
        val url = endpoint.replaceFirst(Regex("^ws"), "http").toHttpUrlOrNull()
        if ((!address.startsWith("ws://") && !address.startsWith("wss://")) ||
            url == null || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null || !url.encodedPath.endsWith("/ws/vod")
        ) return "请填写 ws:// 或 wss:// 服务地址，不带令牌或查询参数"
        if (!url.isHttps && !Regex("""(localhost|127\.0\.0\.1|::1|(10|192\.168|172\.(1[6-9]|2[0-9]|3[01]))\.[0-9.]+)""").matches(url.host)) {
            return "明文连接仅限可信内网 IP，其他地址请使用 wss://"
        }
        if (token.isBlank() || token.any { it.code !in 33..126 }) return "请填写有效的访问令牌"
        if (!Regex("[a-z]{2,3}(-[a-z0-9]+)*|auto").matches(source)) return "请填写语言码，例如 auto、zh、en、ja"
        return null
    }
}

@Composable
fun KazeSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { KazeSettings(context) }
    var enabled by remember { mutableStateOf(settings.enabled) }
    var auto by remember { mutableStateOf(settings.auto) }
    var address by remember { mutableStateOf(settings.address) }
    var token by remember { mutableStateOf(settings.token) }
    var source by remember { mutableStateOf(settings.source) }
    var transcribe by remember { mutableStateOf(settings.transcribe) }
    var bilingual by remember { mutableStateOf(settings.bilingual) }
    var checking by remember { mutableStateOf(false) }
    var message by remember(address, token, source, transcribe) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val options = KazeOptions(address.trim(), token.trim(), source.trim().lowercase(), transcribe, bilingual)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("风语实时字幕") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Toggle("启用风语字幕菜单", enabled) { enabled = it }
                if (enabled) {
                    Text("开启字幕后，BV 会将当前点播音频发送到指定服务。外部翻译引擎还会收到文本。仅在可信内网使用 ws 明文连接。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(),
                        label = { Text("服务地址") }, placeholder = { Text("ws://192.168.1.2:18080") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true)
                    OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(),
                        label = { Text("访问令牌") }, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), singleLine = true)
                    OutlinedTextField(source, { source = it }, Modifier.fillMaxWidth(),
                        label = { Text("原声语言 · auto / zh / en / ja …") }, singleLine = true)
                    Toggle("没有中文字幕时自动开启", auto) { auto = it }
                    Toggle("仅听写，不翻译成中文", transcribe) { transcribe = it }
                    if (!transcribe) Toggle("译文下方同时显示原文", bilingual) { bilingual = it }
                    TextButton(enabled = !checking, onClick = {
                        val issue = options.problem()
                        if (issue != null) message = issue else scope.launch {
                            checking = true
                            message = checkKazeService(options)
                            checking = false
                        }
                    }) { Text(if (checking) "正在连接…" else "检查连接（不发送音频）") }
                    if (message.isNotEmpty()) Text(message)
                }
                Text("设置从下次打开视频生效。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(onClick = {
                val issue = if (enabled) options.problem() else null
                if (issue != null) message = issue else {
                    settings.save(enabled, auto, if (enabled) options else settings.options())
                    onDismiss()
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun Toggle(label: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = value, onCheckedChange = change)
        Text(label)
    }
}
