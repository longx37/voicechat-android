package local.voicechat.android

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import local.voicechat.android.speech.*
import java.io.File

data class BenchmarkUiState(
    val status: String, val ready: Boolean, val busy: Boolean = false, val steps: Int = 40,
    val result: File? = null, val inputText: String = "こんにちは。今日はいい天気ですね。",
    val freeText: Boolean = false, val voiceAvailable: Boolean = false, val benchmarkAvailable: Boolean = false,
    val references: List<String> = listOf("natural"), val referencePreset: String = "natural",
)

class BenchmarkViewModel @JvmOverloads constructor(
    application: Application,
    private val tasks: SpeechTasks = SpeechTasks.get(application),
    private val importModels: suspend (Context, Uri) -> Unit = BenchmarkEngine::importPack,
) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val preferences = context.getSharedPreferences("voice-input", Context.MODE_PRIVATE)
    private val voiceReady = ModelPacks.voiceReady(context)
    private val benchmarkReady = BenchmarkEngine.ready(context)
    private fun lastManual(jobs: List<VoiceJob>): VoiceJob? = jobs.firstOrNull {
        it.request.kind != VoiceJobKind.CHAT && it.status == VoiceJobStatus.READY && tasks.file(it) != null
    }
    private val previous = lastManual(tasks.state.value)?.let(tasks::file) ?: BenchmarkEngine.lastResult(context)
    private val mutableState = MutableStateFlow(BenchmarkUiState(
        status = when {
            previous != null -> "已恢复上次生成的语音，可播放或导出。"
            voiceReady || benchmarkReady -> "语音包已准备好，可以开始生成。"
            else -> "请导入电脑生成的语音包。"
        }, ready = voiceReady || benchmarkReady, result = previous, freeText = voiceReady,
        voiceAvailable = voiceReady, benchmarkAvailable = benchmarkReady,
        inputText = preferences.getString("text", null) ?: "こんにちは。今日はいい天気ですね。",
        references = ModelPacks.references(context),
    ))
    val state = mutableState.asStateFlow()
    private var importJob: Job? = null
    private var importing = false
    init {
        viewModelScope.launch {
            tasks.state.collect { jobs ->
                val active = jobs.firstOrNull { it.status == VoiceJobStatus.RUNNING }
                    ?: jobs.lastOrNull { it.status == VoiceJobStatus.QUEUED }
                val latest = jobs.firstOrNull { it.request.kind != VoiceJobKind.CHAT }
                mutableState.update {
                    val message = when {
                        importing -> it.status
                        active != null -> active.progress
                        it.busy && latest != null -> if (latest.status == VoiceJobStatus.CANCELLED) "已取消" else latest.progress
                        else -> it.status
                    }
                    it.copy(busy = importing || active != null, status = message,
                        result = lastManual(jobs)?.let(tasks::file) ?: BenchmarkEngine.lastResult(context))
                }
            }
        }
    }
    fun selectSteps(steps: Int) {
        if (!state.value.busy && steps in listOf(8, 40)) mutableState.update { it.copy(steps = steps) }
    }
    fun selectReference(preset: String) {
        mutableState.update { if (it.busy || preset !in it.references) it else it.copy(referencePreset = preset) }
    }
    fun editText(text: String) {
        if (state.value.busy) return
        mutableState.update { it.copy(inputText = text) }
        preferences.edit().putString("text", text).apply()
    }
    fun selectFreeText(enabled: Boolean) {
        if (state.value.busy || (enabled && !state.value.voiceAvailable) || (!enabled && !state.value.benchmarkAvailable)) return
        mutableState.update { it.copy(freeText = enabled, ready = true) }
    }
    fun importPack(uri: Uri) {
        if (state.value.busy) return
        importing = true
        importJob = viewModelScope.launch {
            mutableState.update { it.copy(busy = true, ready = false, status = "正在导入并校验语音包…") }
            try {
                importModels(context, uri)
                mutableState.update { it.copy(status = "语音包已准备好，可以开始生成。", freeText = ModelPacks.voiceReady(context)) }
            } catch (cancelled: CancellationException) {
                mutableState.update { it.copy(status = "已取消") }; throw cancelled
            } catch (error: Exception) { mutableState.update { it.copy(status = "导入失败：${error.message}") } }
            finally {
                importing = false
                val references = ModelPacks.references(context)
                mutableState.update { it.copy(busy = tasks.state.value.any { job -> job.status in setOf(VoiceJobStatus.RUNNING, VoiceJobStatus.QUEUED) },
                    ready = if (it.freeText) ModelPacks.voiceReady(context) else BenchmarkEngine.ready(context),
                    references = references, referencePreset = it.referencePreset.takeIf(references::contains) ?: "natural",
                    voiceAvailable = ModelPacks.voiceReady(context), benchmarkAvailable = BenchmarkEngine.ready(context)) }
            }
        }
    }
    fun generate() {
        val selected = state.value
        if (selected.busy || !selected.ready) return
        val kind = if (selected.freeText) VoiceJobKind.TEXT else VoiceJobKind.BENCHMARK
        val text = if (selected.freeText) selected.inputText else "固定句对照"
        val preset = if (selected.freeText) selected.referencePreset else "natural"
        val seed = 42L.takeIf { selected.freeText && selected.references.size > 1 }
        try {
            tasks.submit(VoiceRequest("manual:" + GenerationCheckpoint.hash("$kind|${selected.steps}|$text|$preset"), kind,
                text, text, selected.steps, autoplay = false, referencePreset = preset, seed = seed), reuseReady = false)
        } catch (error: Exception) { mutableState.update { it.copy(status = error.message ?: "语音任务启动失败") } }
    }
    fun cancel() { if (importing) importJob?.cancel() else tasks.cancelAll() }
    fun playResult() {
        val file = state.value.result ?: return
        runCatching { tasks.player.play(file) }.onFailure { mutableState.update { it.copy(status = "音频播放失败") } }
    }
    fun refreshResults() {
        val voice = ModelPacks.voiceReady(context); val benchmark = BenchmarkEngine.ready(context)
        val references = ModelPacks.references(context)
        mutableState.update {
            val freeText = if (voice && benchmark) it.freeText else voice
            it.copy(result = lastManual(tasks.state.value)?.let(tasks::file) ?: BenchmarkEngine.lastResult(context),
                freeText = freeText, voiceAvailable = voice, benchmarkAvailable = benchmark,
                references = references, referencePreset = it.referencePreset.takeIf(references::contains) ?: "natural",
                ready = if (freeText) voice else benchmark)
        }
    }
    fun exportResult(): File = VoiceResults.archive(context, requireNotNull(state.value.result) { "没有可导出的语音" })
    override fun onCleared() { importJob?.cancel(); super.onCleared() }
}
