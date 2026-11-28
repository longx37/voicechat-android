package local.voicechat.android

import android.app.Application
import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import local.voicechat.android.speech.BenchmarkEngine
import java.io.File

data class BenchmarkUiState(
    val status: String,
    val ready: Boolean,
    val busy: Boolean = false,
    val steps: Int = 40,
    val result: File? = null,
)

class BenchmarkViewModel @JvmOverloads constructor(
    application: Application,
    private val generateAudio: suspend (Context, Int, (String) -> Unit) -> File = BenchmarkEngine::generate,
    private val importModels: suspend (Context, Uri) -> Unit = BenchmarkEngine::importPack,
) : AndroidViewModel(application) {
    // Operations only receive the application context, never a rotating Activity.
    private val context = application.applicationContext
    private val previous = BenchmarkEngine.lastResult(context)
    private val modelReady = BenchmarkEngine.ready(context)
    private val mutableState = MutableStateFlow(BenchmarkUiState(
        status = when {
            previous != null -> "已恢复上次生成的语音和报告，可播放或导出。"
            modelReady -> "测试包已准备好，可以开始生成。"
            else -> "请导入电脑生成的语音测试包。"
        }, ready = modelReady, result = previous,
    ))
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var player: MediaPlayer? = null

    fun selectSteps(steps: Int) {
        if (!state.value.busy && steps in listOf(8, 40)) mutableState.update { it.copy(steps = steps) }
    }

    fun importPack(uri: Uri) {
        if (state.value.busy) return
        job = viewModelScope.launch {
            mutableState.update { it.copy(busy = true, ready = false,
                status = "正在导入并校验测试包，较大的文件需要一些时间…") }
            try {
                importModels(context, uri)
                mutableState.update { it.copy(status = "测试包已准备好，可以开始生成。") }
            } catch (e: CancellationException) {
                mutableState.update { it.copy(status = "已取消") }
                throw e
            } catch (e: Exception) {
                mutableState.update { it.copy(status = "导入失败：${e.message}") }
            } finally { finishOperation() }
        }
    }

    fun generate() {
        val selected = state.value
        if (selected.busy || !selected.ready) return
        player?.release(); player = null
        job = viewModelScope.launch {
            mutableState.update { it.copy(busy = true, status = "正在准备生成…") }
            try {
                val file = generateAudio(context, selected.steps) { message ->
                    mutableState.update { it.copy(status = message) }
                }
                mutableState.update { it.copy(result = file) }
            } catch (e: CancellationException) {
                mutableState.update { it.copy(status = "已取消") }
                throw e
            } catch (e: Exception) {
                mutableState.update { it.copy(status = "生成失败：${e.message}") }
            } finally { finishOperation() }
        }
    }

    private fun finishOperation() {
        mutableState.update { it.copy(busy = false, ready = BenchmarkEngine.ready(context),
            result = BenchmarkEngine.lastResult(context)) }
    }

    fun cancel() { job?.cancel() }

    fun playResult() {
        val file = state.value.result ?: return
        if (state.value.busy) return
        player?.release()
        player = MediaPlayer()
        try {
            player!!.setDataSource(file.absolutePath)
            player!!.prepare()
            player!!.start()
        } catch (e: Exception) {
            player?.release(); player = null
            mutableState.update { it.copy(status = "播放失败：${e.message}") }
        }
    }

    override fun onCleared() {
        job?.cancel()
        player?.release()
        super.onCleared()
    }
}
