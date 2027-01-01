package dev.aaa1115910.bv.kaze

import android.content.Context
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.aaa1115910.biliapi.entity.video.Subtitle
import dev.aaa1115910.bv.util.isChinese
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val languages = linkedMapOf(
    "en" to "英语", "ja" to "日语", "ko" to "韩语", "yue" to "粤语",
    "fr" to "法语", "de" to "德语", "es" to "西班牙语", "it" to "意大利语",
    "pt" to "葡萄牙语", "ru" to "俄语", "uk" to "乌克兰语"
)
private val sources = linkedMapOf("auto" to "自动检测", "zh" to "普通话") + languages
private val targets = linkedMapOf("zh-CN" to "简体中文", "zh-TW" to "繁体中文") + languages
private val modes = linkedMapOf("both" to "双语 · 译文在上", "target" to "仅译文", "source" to "仅原文")

internal fun kazeLanguage(code: String) = sources[code] ?: code.take(12)

// Keep the credential out of BV's settings export and saved Compose state.
class KazeSettings(context: Context) {
    private val prefs = context.getSharedPreferences("kaze_vod", Context.MODE_PRIVATE)
    val enabled = prefs.getBoolean("enabled", false)
    private val auto = prefs.getBoolean("auto", false)
    val address = prefs.getString("address", "").orEmpty()
    val token = prefs.getString("token", "").orEmpty()
    val source = prefs.getString("source", "auto").orEmpty()
    val target = prefs.getString("target", null)?.takeIf { it in targets } ?: "zh-CN"
    val mode = when {
        prefs.getBoolean("transcribe", false) -> "source"
        prefs.getBoolean("bilingual", true) -> "both"
        else -> "target"
    }
    val activation get() = if (!enabled) "off" else if (auto) "auto" else "manual"
    val summary get() = if (!enabled) "关闭" else listOfNotNull(
        if (auto) "缺少字幕时开启" else "手动开启",
        if (mode == "source") "仅原文" else if (mode == "both") "双语" else "仅译文",
        targets[target].takeUnless { mode == "source" }
    ).joinToString(" · ")

    internal fun options() = KazeOptions(address, token, source, target, mode)

    internal fun shouldStart(tracks: List<Subtitle>) = enabled && auto && options().needsCaptions(tracks)

    internal fun save(activation: String, options: KazeOptions) {
        prefs.edit().putBoolean("enabled", activation != "off").putBoolean("auto", activation == "auto")
            .putString("address", options.address).putString("token", options.token)
            .putString("source", options.source).putString("target", options.target)
            .putBoolean("transcribe", options.transcribe).putBoolean("bilingual", options.bilingual).apply()
    }
}

internal class KazeOptions(
    val address: String, val token: String, val source: String, val target: String, mode: String,
) {
    val transcribe = mode == "source"
    val bilingual = mode == "both"
    val base = address.trimEnd('/').removeSuffix("/ws/vod").removeSuffix("/ws/translate")
    val endpoint get() = "$base/ws/vod"

    fun needsCaptions(tracks: List<Subtitle>): Boolean {
        val wanted = if (transcribe) source else target
        return tracks.none { track ->
            track.id != -1L && track.url.isNotBlank() && when (wanted.substringBefore('-')) {
                "auto" -> true // Without a known audio language, prefer any existing subtitle.
                "zh" -> track.isChinese()
                else -> track.lang.lowercase().removePrefix("ai-").substringBefore('-')
                    .substringBefore('_') == wanted.substringBefore('-')
            }
        }
    }

    fun problem(): String? {
        val url = endpoint.replaceFirst(Regex("^ws"), "http").toHttpUrlOrNull()
        if ((!address.startsWith("ws://") && !address.startsWith("wss://")) ||
            url == null || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null || !url.encodedPath.endsWith("/ws/vod")
        ) return "请填写 ws:// 或 wss:// 服务地址，不带令牌或查询参数"
        if (!url.isHttps && !Regex("""(localhost|127\.0\.0\.1|::1|(10|192\.168|172\.(1[6-9]|2[0-9]|3[01]))\.[0-9.]+)""").matches(url.host)) {
            return "明文连接仅限可信内网 IP，其他地址请使用 wss://"
        }
        if (token.isBlank() || token.any { it.code !in 33..126 }) return "请填写有效的 AUTH_TOKEN"
        if (!Regex("[a-z]{2,3}(-[a-z0-9]+)*|auto").matches(source)) return "请选择原声语言"
        if (target !in targets) return "请选择目标语言"
        return null
    }
}

@Composable
private fun Modifier.remoteFocus(round: Boolean = true): Modifier {
    var focused by remember { mutableStateOf(false) }
    val tracked = onFocusChanged { focused = it.hasFocus }
    return if (!focused) tracked else tracked.border(
        2.dp, MaterialTheme.colorScheme.onSurface, RoundedCornerShape(if (round) 32.dp else 4.dp)
    )
}

// Single-line text fields otherwise eat D-pad up/down on TV. Keep left/right for editing.
@Composable
private fun Modifier.fieldNavigation(): Modifier {
    val focus = LocalFocusManager.current
    return onPreviewKeyEvent { event ->
        val direction = when (event.key) {
            Key.DirectionUp -> FocusDirection.Previous
            Key.DirectionDown -> FocusDirection.Next
            else -> return@onPreviewKeyEvent false
        }
        if (event.type == KeyEventType.KeyDown) focus.moveFocus(direction)
        true
    }
}

@Composable
private fun Choice(label: String, value: String, items: Map<String, String>, change: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().remoteFocus()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label)
                Text((items[value] ?: value) + " ▾")
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { (id, text) ->
                DropdownMenuItem(modifier = Modifier.remoteFocus(round = false), text = { Text(if (id == value) "✓  $text" else text) }, onClick = {
                    open = false
                    change(id)
                })
            }
        }
    }
}

@Composable
fun KazeSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { KazeSettings(context) }
    var activation by remember { mutableStateOf(settings.activation) }
    var address by remember { mutableStateOf(settings.address) }
    var token by remember { mutableStateOf(settings.token) }
    var source by remember { mutableStateOf(settings.source) }
    var target by remember { mutableStateOf(settings.target) }
    var mode by remember { mutableStateOf(settings.mode) }
    var checking by remember { mutableStateOf(false) }
    val options = remember(address, token, source, target, mode) {
        KazeOptions(address.trim(), token.trim(), source, target, mode)
    }
    val feedback = remember(options, activation) { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("风语实时字幕")
                if (feedback.value.isNotEmpty()) Text(feedback.value, style = MaterialTheme.typography.bodyMedium)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice("启用方式", activation, linkedMapOf(
                    "off" to "关闭", "manual" to "手动选择", "auto" to "缺少字幕时开启"
                )) { activation = it }
                if (activation != "off") {
                    Choice("原声语言", source, sources) { source = it }
                    Choice("字幕内容", mode, modes) { mode = it }
                    if (!options.transcribe) Choice("翻译成", target, targets) { target = it }
                    if (activation == "auto") {
                        val preferred = if (options.transcribe) sources[source] else targets[target]
                        val label = if (options.transcribe && source == "auto") "已有" else preferred.orEmpty()
                        Text("优先使用${label}字幕，缺少时启动风语。", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(address, {
                        if (it.trim() != address.trim()) token = ""
                        address = it
                    }, Modifier.fillMaxWidth().fieldNavigation(), label = { Text("风语服务地址") },
                        placeholder = { Text("ws://192.168.1.2:18080") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true)
                    OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth().fieldNavigation(),
                        label = { Text("访问令牌 · AUTH_TOKEN") }, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), singleLine = true)
                    TextButton(modifier = Modifier.remoteFocus(), onClick = {
                        if (checking) return@TextButton
                        feedback.value = ""
                        val issue = options.problem()
                        if (issue != null) feedback.value = issue else scope.launch {
                            checking = true
                            try { feedback.value = checkKazeService(options) } finally { checking = false }
                        }
                    }) { Text(if (checking) "检测中…" else "检测连接") }
                    Text("启用字幕时，音频只发往指定服务。设置从下个视频生效。", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(modifier = Modifier.remoteFocus(), onClick = {
                val issue = if (activation == "off") null else options.problem()
                if (issue != null) feedback.value = issue else {
                    settings.save(activation, if (activation == "off") settings.options() else options)
                    onDismiss()
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(modifier = Modifier.remoteFocus(), onClick = onDismiss) { Text("取消") } }
    )
}
