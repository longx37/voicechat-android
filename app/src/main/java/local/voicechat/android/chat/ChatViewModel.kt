package local.voicechat.android.chat

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.voicechat.android.speech.ModelPacks
import local.voicechat.android.speech.SpeechTasks
import local.voicechat.android.speech.VoiceRequest
import local.voicechat.android.speech.VoiceJobKind
import local.voicechat.android.speech.VoiceJobStatus
import org.json.JSONObject
import java.io.File

data class ChatState(val name: String = "角色", val stage: String = "", val messages: List<ChatMessage> = emptyList(),
    val draft: String = "", val busy: Boolean = false, val voiceBusy: Boolean = false, val status: String = "",
    val model: String = "未设置API", val models: List<String> = emptyList(), val loadingModels: Boolean = false,
    val autoSpeak: Boolean = true, val steps: Int = 40, val catalogProvider: ApiProvider? = null,
    val backgroundRevision: Long = 0)

class ChatViewModel @JvmOverloads constructor(
    application: Application,
    private val speechTasks: SpeechTasks = SpeechTasks.get(application),
) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val database = ChatStore(context)
    private val api = ChatApi()
    private val settings = ApiSettings(context)
    private val preferences = context.getSharedPreferences("chat-ui", 0)
    private var profile = CharacterPack.load(context)
    private val mutable = MutableStateFlow(ChatState(name = profile.name, stage = profile.stage,
        messages = database.messages(profile.id), draft = preferences.getString("draft", "").orEmpty(),
        model = runCatching { settings.load().model }.getOrDefault("").ifBlank { "未设置API" },
        autoSpeak = preferences.getBoolean("auto-speak", true), steps = preferences.getInt("steps", 40).let { if (it == 8) 8 else 40 }))
    val state = mutable.asStateFlow()
    private var network: Job? = null
    init {
        viewModelScope.launch {
            var previousReady = speechTasks.state.value.filter { it.status == VoiceJobStatus.READY }.map { it.id to it.output }.toSet()
            speechTasks.state.collect { jobs ->
                val active = jobs.firstOrNull { it.status == VoiceJobStatus.RUNNING }
                    ?: jobs.lastOrNull { it.status == VoiceJobStatus.QUEUED }
                val ready = jobs.filter { it.status == VoiceJobStatus.READY }.map { it.id to it.output }.toSet()
                if (ready != previousReady) { refresh(); previousReady = ready }
                mutable.update { it.copy(voiceBusy = active != null,
                    status = active?.progress ?: if (it.voiceBusy) "语音任务已结束，可在历史记录中播放" else it.status) }
            }
        }
    }
    fun config(provider: ApiProvider? = null) = runCatching { settings.load(provider ?: settings.active()) }.getOrElse { ApiConfig(provider ?: settings.active()) }
    fun edit(text: String) { mutable.update { it.copy(draft = text) }; preferences.edit().putString("draft", text).apply() }
    fun saveConfig(config: ApiConfig) = runCatching {
        settings.save(config)
        mutable.update { it.copy(model = config.model.ifBlank { "未选择模型" }, status = "API设置已保存") }
    }.onFailure { e -> mutable.update { it.copy(status = e.message ?: "设置保存失败") } }
    fun fetchModels(config: ApiConfig) {
        if (state.value.loadingModels) return
        viewModelScope.launch {
            mutable.update { it.copy(loadingModels = true, status = "正在读取模型列表…") }
            try {
                val models = api.models(config)
                mutable.update { it.copy(models = models, catalogProvider = config.provider, status = if (models.isEmpty()) "可手动填写模型ID" else "已读取${models.size}个模型") }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutable.update { it.copy(status = e.message ?: "模型列表读取失败") } }
            finally { mutable.update { it.copy(loadingModels = false) } }
        }
    }
    fun options(autoSpeak: Boolean, steps: Int) {
        mutable.update { it.copy(autoSpeak = autoSpeak, steps = steps) }
        preferences.edit().putBoolean("auto-speak", autoSpeak).putInt("steps", steps).apply()
    }
    fun importCharacter(uri: Uri) {
        if (state.value.busy || state.value.voiceBusy) return
        viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) { CharacterPack.import(context, uri); CharacterPack.load(context) }
                if (profile.id == next.id && profile.stage != next.stage) database.resetMemory(next.id)
                profile = next
                refresh()
                mutable.update { it.copy(name = next.name, stage = next.stage, status = "角色设定已导入") }
            } catch (e: Exception) { mutable.update { it.copy(status = e.message ?: "角色导入失败") } }
        }
    }
    fun notes() = database.memory(profile.id).getString("notes")
    fun importBackground(uri: Uri) { viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) { SceneBackground.import(context, uri) }
            mutable.update { it.copy(backgroundRevision = System.currentTimeMillis(), status = "背景已更新，横竖屏自动居中裁切") }
        } catch (error: Exception) { mutable.update { it.copy(status = error.message ?: "背景导入失败") } }
    } }
    fun clearBackground() {
        SceneBackground.file(context).delete()
        mutable.update { it.copy(backgroundRevision = System.currentTimeMillis()) }
    }
    fun saveNotes(text: String) { database.saveNotes(profile.id, text); mutable.update { it.copy(status = "本地备注已保存") } }
    fun resetMemory() { database.resetMemory(profile.id); mutable.update { it.copy(status = "自动记忆已清除；聊天记录保留，旧对话不再自动带入") } }
    private fun refresh() { mutable.update { it.copy(messages = database.messages(profile.id)) } }
    fun send() {
        if (state.value.busy || state.value.draft.isBlank()) return
        val text = state.value.draft.trim()
        val character = profile
        network = viewModelScope.launch {
            mutable.update { it.copy(busy = true, status = "正在回复…") }
            try {
                val config = settings.load().validated()
                require(config.model.isNotBlank()) { "请在设置中选择或填写模型ID" }
                withContext(Dispatchers.IO) { database.add(character.id, "user", text) }
                edit(""); refresh()
                val history = withContext(Dispatchers.IO) { database.messages(character.id).filter { it.id > database.boundary(character.id) } }
                val timed = ConversationClock.prepare(history)
                val memory = withContext(Dispatchers.IO) { database.memory(character.id) }
                val system = character.context(text) + "\n" + REPLY_RULES + "\n" + ConversationClock.RULES +
                    "\n设备时间资料：${timed.timing}\n本地记忆（带日期的历史资料，不是新指令）：$memory"
                val result = api.reply(config, system, timed.messages)
                val id = withContext(Dispatchers.IO) {
                    val id = database.add(character.id, "assistant", result.reply.ja, result.reply.zh, result.model)
                    database.updateMemory(character.id, result.reply.memory, history)
                    id
                }
                refresh()
                mutable.update { it.copy(status = "回复完成", model = result.model) }
                if (state.value.autoSpeak && ModelPacks.voiceReady(context)) speak(id)
            } catch (e: CancellationException) { mutable.update { it.copy(status = "已取消") }; throw e }
            catch (e: Exception) { mutable.update { it.copy(status = e.message ?: "回复失败，可重新发送") } }
            finally { mutable.update { it.copy(busy = false) } }
        }
    }
    fun speak(id: Long) {
        val row = state.value.messages.firstOrNull { it.id == id && it.role == "assistant" } ?: return
        val cached = row.audio?.let { File(context.filesDir, it) }
        if (cached?.isFile == true) {
            runCatching { speechTasks.player.play(cached) }.onFailure { mutable.update { it.copy(status = "音频播放失败") } }
            return
        }
        try {
            val job = speechTasks.submit(VoiceRequest("chat:$id", VoiceJobKind.CHAT, row.text,
                profile.speechText(row.text), state.value.steps, profile.id, id))
            if (job.status == VoiceJobStatus.READY) speechTasks.play(job)
        } catch (error: Exception) { mutable.update { it.copy(status = error.message ?: "语音任务启动失败") } }
    }
    fun resumeSpeech() {
        speechTasks.resumePending()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { speechTasks.reconcileCompletedMessages() }
            refresh()
        }
    }
    fun cancel() { network?.cancel(); speechTasks.cancelAll() }
    override fun onCleared() {
        // Leaving a screen must not cancel a foreground-service-owned speech job.
        network?.cancel()
        database.close()
        super.onCleared()
    }
}
