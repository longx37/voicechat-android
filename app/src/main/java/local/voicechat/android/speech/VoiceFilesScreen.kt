package local.voicechat.android.speech

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun VoiceFilesScreen(model: VoiceFilesViewModel, onBack: () -> Unit) {
    val state by model.state.collectAsState()
    var deleting by remember { mutableStateOf<VoiceAudioFile?>(null) }
    var deletingJob by remember { mutableStateOf<VoiceJob?>(null) }
    LaunchedEffect(Unit) { model.refresh() }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ 返回") }
            Text("语音文件", style = MaterialTheme.typography.headlineSmall)
        }
        Text("${state.files.size}条语音 · ${sizeLabel(state.files.sumOf { it.bytes })}")
        if (state.status.isNotBlank()) Text(state.status, color = MaterialTheme.colorScheme.primary)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (state.pending.isNotEmpty()) {
                item { Text("未完成任务", style = MaterialTheme.typography.titleMedium) }
                items(state.pending, key = { "job:${it.id}" }) { job ->
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(job.request.text.take(100))
                            Text(job.error.ifBlank { job.progress }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (job.status in setOf(VoiceJobStatus.QUEUED, VoiceJobStatus.RUNNING)) {
                                TextButton(onClick = model::stop) { Text("停止全部生成") }
                            } else Row {
                                TextButton(enabled = !state.busy, onClick = { model.resume(job) }) { Text("继续生成") }
                                TextButton(enabled = !state.busy, onClick = { deletingJob = job }) { Text("删除任务缓存") }
                            }
                        }
                    }
                }
            }
            if (state.files.isEmpty()) item { Text("还没有保存的语音。完成生成后会显示在这里。") }
            items(state.files, key = { it.path }) { file ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledTonalIconButton(onClick = { model.play(file) }, modifier = Modifier.semantics { contentDescription = "播放语音" }) { Text("▷") }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(file.text.take(140), maxLines = 4)
                            val date = DateTimeFormatter.ofPattern("MM-dd HH:mm").format(Instant.ofEpochMilli(file.created).atZone(ZoneId.systemDefault()))
                            Text("$date · ${file.seconds?.let { String.format(Locale.ROOT, "%.2f秒", it) } ?: "不完整音频"} · ${sizeLabel(file.bytes)}",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(enabled = !state.busy, onClick = { deleting = file }, modifier = Modifier.semantics { contentDescription = "删除语音" }) { Text("×") }
                    }
                }
            }
        }
    }
    deleting?.let { file ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除这条语音？") },
            text = { Text("将释放${sizeLabel(file.bytes)}空间，聊天文字会保留。") },
            confirmButton = { TextButton(onClick = { model.delete(file); deleting = null }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } })
    }
    deletingJob?.let { job ->
        AlertDialog(onDismissRequest = { deletingJob = null }, title = { Text("删除未完成任务的缓存？") },
            confirmButton = { TextButton(onClick = { model.deleteJob(job); deletingJob = null }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { deletingJob = null }) { Text("取消") } })
    }
}

private fun sizeLabel(bytes: Long): String = when {
    bytes >= 1024*1024 -> String.format(Locale.ROOT, "%.1f MB", bytes/1048576.0)
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes/1024.0)
    else -> "$bytes B"
}
