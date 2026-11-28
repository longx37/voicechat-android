package local.voicechat.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import local.voicechat.android.speech.BenchmarkEngine

class MainActivity : ComponentActivity() {
    private lateinit var controller: BenchmarkViewModel
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = ViewModelProvider(this)[BenchmarkViewModel::class.java]
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF78573D),
                background = Color(0xFFF8F0E4), surface = Color(0xFFFFF9EF))) {
                Surface(Modifier.fillMaxSize()) { BenchmarkScreen() }
            }
        }
    }

    @Composable
    private fun BenchmarkScreen() {
        val state by controller.state.collectAsState()
        val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) controller.importPack(uri)
        }
        Column(Modifier.safeDrawingPadding().padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("VoiceChat · 手机语音验证", style = MaterialTheme.typography.headlineSmall)
            Text("测试句由导入的本地测试包指定。", style = MaterialTheme.typography.titleMedium)
            Text("本次测试使用电脑预先计算的文字和参考音条件，手机实际生成并解码声音。结果用于测量速度、内存和听感，尚未接入自由输入的聊天。")
            OutlinedButton(onClick = { importer.launch(arrayOf("application/zip", "application/octet-stream")) }, enabled = !state.busy) {
                Text("导入语音测试包")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilterChip(selected = state.steps == 8, onClick = { controller.selectSteps(8) }, enabled = !state.busy, label = { Text("快速8步") })
                FilterChip(selected = state.steps == 40, onClick = { controller.selectSteps(40) }, enabled = !state.busy, label = { Text("标准40步") })
            }
            Text("8步用于快速试跑，音质可能较低；40步用于与电脑版本比较。")
            Button(enabled = state.ready && !state.busy, onClick = controller::generate) { Text("开始生成") }
            if (state.busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick = controller::cancel) { Text("取消") }
            }
            Text(state.status)
            if (state.result != null && !state.busy) {
                Button(onClick = controller::playResult) { Text("播放生成的语音") }
                OutlinedButton(onClick = {
                    val archive = BenchmarkEngine.shareArchive(this@MainActivity)
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", archive)
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"; putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "分享测试结果"))
                }) { Text("导出语音和测试报告") }
            }
        }
    }
}
