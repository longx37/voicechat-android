package local.voicechat.android.speech

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class VoiceFilesState(val files: List<VoiceAudioFile> = emptyList(), val pending: List<VoiceJob> = emptyList(),
    val busy: Boolean = false, val status: String = "")

class VoiceFilesViewModel(application: Application) : AndroidViewModel(application) {
    private val tasks = SpeechTasks.get(application)
    private val library = VoiceAudioFiles(application, tasks)
    private val mutable = MutableStateFlow(VoiceFilesState())
    val state = mutable.asStateFlow()
    init {
        viewModelScope.launch {
            tasks.state.collectLatest { jobs ->
                val files = withContext(Dispatchers.IO) { library.list() }
                mutable.update { it.copy(files = files, pending = jobs.filter { job -> job.status !in setOf(VoiceJobStatus.READY, VoiceJobStatus.DELETED) }) }
            }
        }
    }
    fun refresh() { viewModelScope.launch { val files = withContext(Dispatchers.IO) { library.list() }; mutable.update { it.copy(files = files) } } }
    fun play(file: VoiceAudioFile) {
        runCatching { tasks.player.play(library.resolve(file.path)) }.onFailure { mutable.update { it.copy(status = "语音播放失败") } }
    }
    fun stop() { tasks.cancelAll() }
    fun resume(job: VoiceJob) {
        runCatching { tasks.retry(job.id) }.onFailure { error -> mutable.update { it.copy(status = error.message ?: "无法继续生成") } }
    }
    fun delete(file: VoiceAudioFile) { tasks.player.stop(); change { library.delete(file) } }
    fun deleteJob(job: VoiceJob) = change { library.removeIncomplete(job) }
    private fun change(action: suspend () -> Unit) {
        if (state.value.busy) return
        mutable.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val files = withContext(Dispatchers.IO) { action(); library.list() }
                mutable.update { it.copy(files = files, status = "已删除") }
            } catch (error: Exception) { mutable.update { it.copy(status = error.message ?: "删除失败") } }
            finally { mutable.update { it.copy(busy = false) } }
        }
    }
}
