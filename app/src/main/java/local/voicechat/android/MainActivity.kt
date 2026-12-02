package local.voicechat.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import local.voicechat.android.chat.ChatViewModel
import local.voicechat.android.chat.GameChatScreen
import local.voicechat.android.chat.ChatSettingsScreen
import local.voicechat.android.speech.BenchmarkEngine
import local.voicechat.android.speech.ModelPacks
import local.voicechat.android.speech.VoiceFilesScreen
import local.voicechat.android.speech.VoiceFilesViewModel
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var controller: BenchmarkViewModel
    private lateinit var chat: ChatViewModel
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        controller = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(application))[BenchmarkViewModel::class.java]
        chat = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(application))[ChatViewModel::class.java]
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF78573D),
                secondary = Color(0xFF9A7D5C), secondaryContainer = Color(0xFFEBD8BC), onSecondaryContainer = Color(0xFF513E2E),
                surfaceVariant = Color(0xFFF0E4D3), onSurfaceVariant = Color(0xFF766356), outline = Color(0xFFB29D85),
                background = Color(0xFFF8F0E4), surface = Color(0xFFFFF9EF))) {
                var page by rememberSaveable { mutableStateOf(if (intent.getBooleanExtra("voice_test", false)) "voice" else "chat") }
                var fullscreen by rememberSaveable { mutableStateOf(false) }
                val toggleFullscreen = {
                    fullscreen = !fullscreen
                    val insets = WindowCompat.getInsetsController(window, window.decorView)
                    if (fullscreen) insets.hide(WindowInsetsCompat.Type.systemBars()) else insets.show(WindowInsetsCompat.Type.systemBars())
                }
                BackHandler(page != "chat") { page = if (page in listOf("voice", "files")) "settings" else "chat" }
                val chatState by chat.state.collectAsState()
                val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
                LaunchedEffect(chatState.voiceBusy) {
                    if (chatState.voiceBusy && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        val preferences = getSharedPreferences("permissions", MODE_PRIVATE)
                        if (!preferences.getBoolean("notifications-requested", false)) {
                            preferences.edit().putBoolean("notifications-requested", true).apply()
                            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }
                Surface(Modifier.fillMaxSize()) {
                    when (page) {
                        "settings" -> ChatSettingsScreen(chat, { page = "chat" }, { page = "voice" }, fullscreen, toggleFullscreen, { page = "files" })
                        "files" -> VoiceFilesScreen(ViewModelProvider(this@MainActivity, ViewModelProvider.AndroidViewModelFactory(application))[VoiceFilesViewModel::class.java]) { page = "settings" }
                        "voice" -> Column { TextButton(onClick = { page = "settings" }) { Text("‹ 返回设置") }; Box(Modifier.weight(1f)) { BenchmarkScreen() } }
                        else -> GameChatScreen(chat, { page = "settings" }, toggleFullscreen, { finish() })
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::chat.isInitialized) chat.resumeSpeech()
    }

    @Composable
    @OptIn(ExperimentalLayoutApi::class)
    private fun BenchmarkScreen() {
        val state by controller.state.collectAsState()
        LaunchedEffect(Unit) { controller.refreshResults() }
        val scope = rememberCoroutineScope()
        val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) controller.importPack(uri)
        }
        Column(Modifier.safeDrawingPadding().padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("VoiceChat · 本地语音", style = MaterialTheme.typography.headlineSmall)
            Text(if (state.freeText) "输入日文短句，在手机上合成语音。" else "当前为固定句对照测试。导入新版语音包后可输入文字。")
            OutlinedButton(onClick = { importer.launch(arrayOf("application/zip", "application/octet-stream")) }, enabled = !state.busy) {
                Text("导入语音包")
            }
            if (state.voiceAvailable && state.benchmarkAvailable) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilterChip(selected = state.freeText, onClick = { controller.selectFreeText(true) },
                        enabled = !state.busy, label = { Text("输入文字") })
                    FilterChip(selected = !state.freeText, onClick = { controller.selectFreeText(false) },
                        enabled = !state.busy, label = { Text("固定句对照") })
                }
            }
            if (state.freeText) {
                OutlinedTextField(value = state.inputText, onValueChange = controller::editText,
                    enabled = !state.busy, modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 6,
                    label = { Text("要朗读的日文") }, supportingText = { Text("整段合成，语音最长约 30 秒。输入会保存在本机。") })
                if (state.references.size > 1) {
                    Text("试听参考音")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (preset in state.references) {
                            FilterChip(selected = state.referencePreset == preset, onClick = { controller.selectReference(preset) },
                                enabled = !state.busy, label = { Text(ModelPacks.referenceLabels[preset] ?: preset) })
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilterChip(selected = state.steps == 8, onClick = { controller.selectSteps(8) }, enabled = !state.busy, label = { Text("快速8步") })
                FilterChip(selected = state.steps == 40, onClick = { controller.selectSteps(40) }, enabled = !state.busy, label = { Text("标准40步") })
            }
            Text("8步用于快速试跑，音质可能较低；40步用于与电脑版本比较。")
            Button(enabled = state.ready && !state.busy && (!state.freeText || state.inputText.isNotBlank()),
                onClick = controller::generate) { Text("开始生成") }
            if (state.busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick = controller::cancel) { Text("取消") }
            }
            Text(state.status)
            if (state.result != null && !state.busy) {
                Button(onClick = controller::playResult) { Text("播放生成的语音") }
                OutlinedButton(onClick = {
                    scope.launch {
                    try {
                    val archive = withContext(Dispatchers.IO) { controller.exportResult() }
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", archive)
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"; putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "分享测试结果"))
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        android.widget.Toast.makeText(this@MainActivity, "导出失败：${error.message}", android.widget.Toast.LENGTH_LONG).show()
                    }
                    }
                }) { Text("导出语音和测试报告") }
            }
        }
    }
}
