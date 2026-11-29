package local.voicechat.android.chat

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
private fun GameIcon(symbol: String, description: String, enabled: Boolean = true, action: () -> Unit) {
    FilledTonalIconButton(onClick = action, enabled = enabled, shape = MaterialTheme.shapes.small, modifier = Modifier.size(48.dp).semantics { contentDescription = description }) {
        Text(symbol, fontSize = 24.sp)
    }
}

@Composable
fun GameChatScreen(model: ChatViewModel, onSettings: () -> Unit, onFullscreen: () -> Unit, onExit: () -> Unit) {
    val state by model.state.collectAsState()
    var history by rememberSaveable { mutableStateOf(false) }
    BackHandler(history) { history = false }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFFF0E3D3), Color(0xFFFFF9ED)))).safeDrawingPadding().imePadding()) {
        Text("VoiceChat", color = Color(0xFF8F7B68), modifier = Modifier.padding(20.dp), fontSize = 16.sp)
        Column(Modifier.align(Alignment.BottomCenter).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(color = Color(0xFFFDF5E8).copy(alpha = .94f), shape = MaterialTheme.shapes.large, modifier = Modifier.weight(1f)) {
                    Column(Modifier.padding(18.dp).heightIn(min = 130.dp, max = 250.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(state.name, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                        val latest = state.messages.lastOrNull { it.role == "assistant" }
                        Text(latest?.text ?: "配置API并导入角色设定后，就可以开始聊天。", fontSize = 21.sp)
                        if (!latest?.translation.isNullOrBlank()) Text(latest!!.translation, color = Color(0xFF897568), fontSize = 16.sp)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GameIcon("≡", "历史记录") { history = true }
                        GameIcon("⚙", "设置", !state.busy, onSettings)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.busy || state.voiceBusy) GameIcon("■", "停止生成", action = model::cancel)
                        else GameIcon("⛶", "切换全屏", action = onFullscreen)
                        GameIcon("×", "退出", action = onExit)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = state.draft, onValueChange = model::edit, modifier = Modifier.weight(1f),
                    maxLines = 3, placeholder = { Text("输入中文…") }, shape = MaterialTheme.shapes.medium,
                    colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = Color(0xFFFFFAF1), focusedContainerColor = Color(0xFFFFFAF1)))
                GameIcon("▷", "发送", !state.busy && state.draft.isNotBlank(), model::send)
            }
            if (state.status.isNotBlank()) Text(state.status, fontSize = 12.sp, color = Color(0xFF8F7B68))
        }
        if (history) {
            val scroll = rememberLazyListState()
            LaunchedEffect(state.messages.size) { if (state.messages.isNotEmpty()) scroll.scrollToItem(state.messages.lastIndex) }
            Column(Modifier.fillMaxSize().background(Color(0xFFFFFAF1).copy(alpha = .95f)).padding(20.dp)) {
                Text("对话记录", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(16.dp))
                LazyColumn(state = scroll, modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    items(state.messages, key = { it.id }) { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (row.role == "assistant") GameIcon("▷", "播放这条语音", !state.voiceBusy) { model.speak(row.id) }
                            else Spacer(Modifier.width(48.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(if (row.role == "user") "你" else state.name, color = MaterialTheme.colorScheme.primary)
                                Text(row.text, fontSize = 19.sp)
                                if (row.translation.isNotBlank()) Text(row.translation, color = Color(0xFF897568))
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) { GameIcon("‹", "返回对话") { history = false } }
            }
        }
    }
}

@Composable
fun ChatSettingsScreen(model: ChatViewModel, onBack: () -> Unit, onVoice: () -> Unit, fullscreen: Boolean, onFullscreen: () -> Unit,
    onFiles: () -> Unit = {}) {
    val state by model.state.collectAsState()
    var config by remember { mutableStateOf(model.config()) }
    var modelsMenu by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(model.notes()) }
    var reset by remember { mutableStateOf(false) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(model::importCharacter) }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ 返回") }
            Text("设置", style = MaterialTheme.typography.headlineSmall)
        }
        Text("聊天API", style = MaterialTheme.typography.titleMedium)
        for (row in ApiProvider.entries.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (provider in row) FilterChip(selected = config.provider == provider, onClick = { config = model.config(provider); modelsMenu = false }, label = { Text(provider.label) })
        }
        OutlinedTextField(value = config.baseUrl, onValueChange = { config = config.copy(baseUrl = it) }, label = { Text("Base URL / API Host") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(value = config.key, onValueChange = { config = config.copy(key = it) }, label = { Text("API Key") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(value = config.model, onValueChange = { config = config.copy(model = it, effort = "auto") }, label = { Text("模型ID（可手动填写）") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(enabled = !state.loadingModels, onClick = { model.fetchModels(config); modelsMenu = true }) { Text(if (state.loadingModels) "读取中…" else "读取模型列表") }
            Box {
                TextButton(onClick = { modelsMenu = true }) { Text("选择模型") }
                DropdownMenu(expanded = modelsMenu && !state.loadingModels && state.models.isNotEmpty() && state.catalogProvider == config.provider, onDismissRequest = { modelsMenu = false }, modifier = Modifier.heightIn(max = 280.dp)) {
                    for (id in state.models) DropdownMenuItem(text = { Text(id) }, onClick = { config = config.copy(model = id, effort = "auto"); modelsMenu = false })
                }
            }
        }
        Text("推理强度")
        val labels = mapOf("auto" to "自动", "none" to "关闭思考", "enabled" to "开启思考", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高", "max" to "最高")
        for (row in config.efforts().chunked(3)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (effort in row) FilterChip(selected = config.effort == effort, onClick = { config = config.copy(effort = effort) }, label = { Text(labels[effort] ?: effort) })
        }
        Button(onClick = { model.saveConfig(config) }) { Text("保存API设置") }
        HorizontalDivider()
        Text("角色与记忆", style = MaterialTheme.typography.titleMedium)
        Text("${state.name} · ${state.stage}")
        OutlinedButton(enabled = !state.voiceBusy && !state.busy, onClick = { importer.launch(arrayOf("application/zip", "application/octet-stream")) }) { Text("导入角色设定包") }
        OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text("本地备注") }, modifier = Modifier.fillMaxWidth(), maxLines = 5)
        TextButton(onClick = { model.saveNotes(notes) }) { Text("保存备注") }
        OutlinedButton(onClick = { reset = !reset }) { Text("清除自动记忆") }
        if (reset) {
            Text("聊天记录会保留，旧轮次不再自动用于后续回复。")
            TextButton(onClick = { model.resetMemory(); reset = false }) { Text("确认清除自动记忆") }
        }
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("回复后自动朗读", modifier = Modifier.weight(1f))
            Switch(checked = state.autoSpeak, onCheckedChange = { model.options(it, state.steps) })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (steps in listOf(8, 40)) FilterChip(selected = state.steps == steps,
                onClick = { model.options(state.autoSpeak, steps) }, label = { Text(if (steps == 8) "快速8步" else "标准40步") })
        }
        Text("采样步数影响合成速度和音质。标准为40步，快速8步可缩短等待，音质可能降低。")
        OutlinedButton(onClick = onFiles) { Text("语音文件 · 播放与删除") }
        OutlinedButton(onClick = onVoice) { Text("语音测试与模型导入") }
        OutlinedButton(onClick = onFullscreen) { Text(if (fullscreen) "退出全屏" else "进入全屏") }
        Text(state.status, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(20.dp))
    }
}
