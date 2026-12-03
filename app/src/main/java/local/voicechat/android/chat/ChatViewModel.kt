package local.voicechat.android.chat

import android.app.Application
import android.net.Uri
import android.content.Intent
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
import local.voicechat.android.speech.VoiceJob
import local.voicechat.android.VoiceChatApplication
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.MonthDay

data class PendingVoiceReply(val id: Long, val prompt: String)

data class ChatState(val name: String = "角色", val stage: String = "", val messages: List<ChatMessage> = emptyList(),
    val draft: String = "", val busy: Boolean = false, val voiceBusy: Boolean = false, val status: String = "",
    val voiceProgress: String = "",
    val model: String = "未设置API", val models: List<String> = emptyList(), val loadingModels: Boolean = false,
    val autoSpeak: Boolean = true, val steps: Int = 40, val catalogProvider: ApiProvider? = null,
    val backgroundRevision: Long = 0, val dataRevision: Long = 0,
    val backupPreview: String? = null, val hasRestorePoint: Boolean = false, val notesText: String = "",
    val characterId: String = "", val characters: List<CharacterPack.Info> = emptyList(),
    val voices: List<ModelPacks.Pack> = emptyList(), val voiceId: String = "",
    val partialJa: String = "", val partialZh: String = "", val resourcesLoading: Boolean = true,
    val outgoingVoicePrompt: String? = null, val pendingVoiceReply: PendingVoiceReply? = null,
    val voiceRetryId: Long? = null,
    val portraitEnabled: Boolean = true,
    val dialogueTransparency: Int = 20, val inputTransparency: Int = 0, val historyTransparency: Int = 25,
    val loginBusy: Boolean = false, val subscriptionEmail: String = "",
    val letter: DailyLetter? = null, val letterLoading: Boolean = false, val letterError: String = "",
    val letterAudio: VoiceJob? = null, val letterTalk: LocalDate? = null,
    val bond: BondState = BondState(), val relationshipTalk: Boolean = false, val birthday: String = "",
    val appearanceDay: LocalDate = LocalDate.now(), val letterIntro: LocalDate? = null,
    val letterAutoplay: LocalDate? = null, val playbackStatus: String = "")

class ChatViewModel @JvmOverloads constructor(
    application: Application,
    private val speechTasks: SpeechTasks = SpeechTasks.get(application),
    private val conversations: ConversationEngine = ConversationEngine.get(application),
) : AndroidViewModel(application) {
    val sceneSession = System.nanoTime()
    private val context = application.applicationContext
    private val database = ChatStore(context)
    private val auth = ChatGptAuth(context)
    private val api = ChatApi(subscription = auth)
    private val settings = ApiSettings(context)
    private val preferences = context.getSharedPreferences("chat-ui", 0)
    private var profile = CharacterPack.load(context)
    private val mutable = MutableStateFlow(ChatState(name = profile.name, stage = profile.stage,
        messages = database.messages(profile.id).filterNot { it.awaitingVoice }, draft = preferences.getString("draft", "").orEmpty(),
        model = runCatching { settings.load().model }.getOrDefault("").ifBlank { "未设置API" },
        autoSpeak = preferences.getBoolean("auto-speak", true), steps = preferences.getInt("steps", 40).let { if (it == 8) 8 else 40 },
        hasRestorePoint = ChatBackup.restorePoint(context).isFile, notesText = database.memory(profile.id).getString("notes"),
        portraitEnabled = preferences.getBoolean("portrait-enabled", true),
        dialogueTransparency = preferences.getInt("transparency:dialogue", 20).coerceIn(0, 100),
        inputTransparency = preferences.getInt("transparency:input", 0).coerceIn(0, 100),
        historyTransparency = preferences.getInt("transparency:history", 25).coerceIn(0, 100),
        subscriptionEmail = runCatching { auth.email() }.getOrDefault(""),
        birthday = preferences.getString("letter-birthday", "").orEmpty()))
    val state = mutable.asStateFlow()
    private var network: Job? = null
    private var login: Job? = null
    private var disposed = false
    private var maintenance: Job? = null
    private var resourceRefresh: Job? = null
    private var letterRequest: Job? = null
    private var playbackRequest: Job? = null
    private var lastLetterAttempt = ""
    private var pendingBackup: ChatBackup.Document? = null
    init {
        CharacterPack.activate(context, profile.id)
        ModelPacks.activateCharacter(context, profile.id, migrate = true)
        refresh()
        refreshResources()
        viewModelScope.launch {
            conversations.preview.collect { preview ->
                val text = preview?.takeIf { it.character == profile.id }?.text ?: ReplyPreview()
                mutable.update { it.copy(partialJa = text.ja, partialZh = text.zh) }
            }
        }
        viewModelScope.launch { conversations.revision.collect { refresh() } }
        viewModelScope.launch {
            var previousReady = speechTasks.state.value.filter { it.status == VoiceJobStatus.READY }.map { it.id to it.output }.toSet()
            var previousActive = activeMessageIds(speechTasks.state.value)
            speechTasks.state.collect { jobs ->
                val active = jobs.firstOrNull { it.status == VoiceJobStatus.RUNNING }
                    ?: jobs.lastOrNull { it.status == VoiceJobStatus.QUEUED }
                val activeMessages = activeMessageIds(jobs)
                val readyJobs = jobs.filter { it.status == VoiceJobStatus.READY }
                val ready = readyJobs.map { it.id to it.output }.toSet()
                val completed = readyJobs.any { (it.id to it.output) !in previousReady &&
                    (it.request.character.isEmpty() || it.request.character == profile.id) }
                if (ready != previousReady || activeMessages != previousActive) refresh()
                previousReady = ready
                previousActive = activeMessages
                mutable.update { it.copy(voiceBusy = active != null, voiceProgress = active?.progress.orEmpty(),
                    letterAudio = audioFor(it.letter, jobs), status = when {
                    completed -> "语音已生成"
                    active != null && !it.voiceBusy -> ""
                    else -> it.status
                }) }
            }
        }
    }
    private fun activeMessageIds(jobs: List<VoiceJob>): Set<Long> = jobs.asSequence()
        .filter { it.status == VoiceJobStatus.QUEUED || it.status == VoiceJobStatus.RUNNING }
        .mapNotNull { it.request.messageId }.toSet()
    fun config(provider: ApiProvider? = null) = runCatching { settings.load(provider ?: settings.active()) }.getOrElse { ApiConfig(provider ?: settings.active()) }.let {
        if (it.provider == ApiProvider.CHATGPT) it.copy(supportedEfforts = auth.efforts(it.model)) else it
    }
    fun capabilities(provider: ApiProvider, model: String) = if (provider == ApiProvider.CHATGPT) auth.efforts(model) else emptyList()
    fun signIn() {
        if (state.value.loginBusy) return
        login = viewModelScope.launch {
            mutable.update { it.copy(loginBusy = true, status = "请在手机浏览器登录并授权订阅额度，完成后返回应用") }
            try {
                val email = auth.signIn { url -> withContext(Dispatchers.Main) {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } }
                mutable.update { it.copy(subscriptionEmail = email, status = "ChatGPT登录成功，请读取模型列表并保存所选模型") }
                fetchModels(config(ApiProvider.CHATGPT))
            } catch (cancelled: CancellationException) { mutable.update { it.copy(status = "登录已取消") }; throw cancelled }
            catch (_: Exception) { mutable.update { it.copy(status = "ChatGPT登录未完成，请检查网络、订阅授权后重新登录") } }
            finally { mutable.update { it.copy(loginBusy = false) } }
        }
    }
    fun cancelSignIn() { login?.cancel() }
    fun signOut() {
        if (state.value.loginBusy || state.value.busy) return
        viewModelScope.launch {
            mutable.update { it.copy(loginBusy = true) }
            try {
                val revoked = auth.signOut()
                mutable.update { it.copy(subscriptionEmail = "", models = emptyList(), status = if (revoked) "ChatGPT已退出登录" else "已在本机退出，远端撤销未确认，可在ChatGPT设置中断开应用") }
            } finally { mutable.update { it.copy(loginBusy = false) } }
        }
    }
    fun edit(text: String) {
        mutable.update { it.copy(draft = text, letterAutoplay = it.letterAutoplay?.takeIf { text.isBlank() }) }
        preferences.edit().putString("draft", text).apply()
    }
    fun saveConfig(config: ApiConfig) = runCatching {
        settings.save(config)
        mutable.update { it.copy(model = config.model.ifBlank { "未选择模型" }, status = "API设置已保存") }
    }.onFailure { e -> mutable.update { it.copy(status = e.message ?: "设置保存失败") } }
    fun saveBirthday(value: MonthDay?) {
        val normalized = value?.toString()?.removePrefix("--").orEmpty()
        preferences.edit().putString("letter-birthday", normalized).apply()
        mutable.update { it.copy(birthday = normalized, status = "") }
    }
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
    fun importCharacter(uri: Uri) = maintain("正在导入角色设定…") {
        conversations.exclusive {
            CharacterPack.import(context, uri)
            changeCharacter(CharacterPack.load(context))
        }
        "角色设定已导入，原角色包已保留"
    }
    fun selectCharacter(id: String) = maintain("正在切换角色…") {
        CharacterPack.activate(context, id)
        changeCharacter(CharacterPack.load(context))
        "角色已切换；聊天与记忆按角色保存"
    }
    private suspend fun changeCharacter(next: CharacterPack) {
        val changed = profile.id != next.id || profile.stage != next.stage
        preferences.edit().putString("draft:${profile.id}", state.value.draft).commit()
        if (profile.id != next.id) {
            val draft = preferences.getString("draft:${next.id}", "").orEmpty()
            preferences.edit().putString("draft", draft).commit()
            mutable.update { it.copy(draft = draft) }
        }
        if (changed) SceneArt.clearTransientOutfits(profile.id)
        profile = next
        ModelPacks.activateCharacter(context, next.id)
        if (changed) withContext(Dispatchers.Main) {
            letterRequest?.cancel()
            playbackRequest?.cancel()
            lastLetterAttempt = ""
            mutable.update { it.copy(letter = null, letterAudio = null, letterTalk = null, letterError = "",
                letterLoading = false, relationshipTalk = false, letterIntro = null, letterAutoplay = null,
                playbackStatus = "") }
            speechTasks.player.stop()
        }
        pendingBackup = null
        mutable.update { it.copy(backupPreview = null, dataRevision = it.dataRevision + 1) }
    }
    fun selectVoice(id: String) = maintain("正在选择声音…") {
        ModelPacks.select(context, profile.id, id)
        "声音已绑定当前角色；已排队任务继续使用原声音"
    }
    fun renameVoice(id: String, name: String) = maintain("正在保存声音名称…") {
        ModelPacks.rename(context, id, name)
        "声音名称已保存"
    }
    fun refreshResources() {
        if (disposed) return
        resourceRefresh?.cancel()
        mutable.update { it.copy(resourcesLoading = true) }
        val id = profile.id
        resourceRefresh = viewModelScope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    Triple(CharacterPack.catalog(context), ModelPacks.available(context), ModelPacks.selected(context))
                }
                if (!disposed && profile.id == id) mutable.update {
                    it.copy(characters = snapshot.first, voices = snapshot.second, voiceId = snapshot.third, resourcesLoading = false)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (!disposed && profile.id == id) mutable.update { it.copy(resourcesLoading = false, status = error.message ?: "资源目录读取失败，请重新导入对应资源") } }
        }
    }
    fun notes() = state.value.notesText
    fun importBackground(uri: Uri) { viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) { SceneBackground.import(context, uri) }
            mutable.update { it.copy(backgroundRevision = System.currentTimeMillis(), status = "背景已更新，横竖屏自动居中裁切") }
        } catch (error: Exception) { mutable.update { it.copy(status = error.message ?: "背景导入失败") } }
    } }
    fun clearBackground() {
        SceneBackground.file(context).delete()
        context.getSharedPreferences("scene-art", 0).edit().putBoolean("custom", false).remove("session").apply()
        mutable.update { it.copy(backgroundRevision = System.currentTimeMillis()) }
    }
    fun selectOutfit(id: String) {
        SceneArt.selectOutfit(context, profile.id, id)
        mutable.update { it.copy(backgroundRevision = System.currentTimeMillis()) }
    }
    fun portraitEnabled(enabled: Boolean) {
        preferences.edit().putBoolean("portrait-enabled", enabled).apply()
        mutable.update { it.copy(portraitEnabled = enabled) }
    }
    fun transparency(panel: String, value: Int) {
        require(panel in setOf("dialogue", "input", "history"))
        val percent = value.coerceIn(0, 100)
        preferences.edit().putInt("transparency:$panel", percent).apply()
        mutable.update {
            when (panel) {
                "dialogue" -> it.copy(dialogueTransparency = percent)
                "input" -> it.copy(inputTransparency = percent)
                else -> it.copy(historyTransparency = percent)
            }
        }
    }
    fun selectExpression(code: String) {
        SceneArt.selectExpression(context, profile.id, code)
        mutable.update { it.copy(backgroundRevision = System.currentTimeMillis()) }
    }
    fun exportBackup(uri: Uri, previous: Boolean = false) = maintain("正在导出聊天备份…") {
        val temporary = File.createTempFile("chat-backup-", ".zip", context.cacheDir)
        try {
            if (previous) ChatBackup.restorePoint(context).copyTo(temporary, overwrite = true)
            else temporary.outputStream().use { ChatBackup.write(ChatBackup.snapshot(context, profile), it) }
            context.contentResolver.openOutputStream(uri, "wt")!!.use { output -> temporary.inputStream().use { it.copyTo(output) } }
            "聊天备份已导出（不含API配置、声音、背景和语音文件）"
        } finally { temporary.delete() }
    }
    fun prepareRestore(uri: Uri) = maintain("正在检查聊天备份…") {
        val document = context.contentResolver.openInputStream(uri)!!.use(ChatBackup::read)
        ChatBackup.matches(document, profile)
        pendingBackup = document
        val date = java.time.Instant.ofEpochMilli(document.created).atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        mutable.update { it.copy(backupPreview = "$date · ${document.count}条消息") }
        "备份检查通过，请确认是否恢复"
    }
    fun cancelRestore() { pendingBackup = null; mutable.update { it.copy(backupPreview = null) } }
    fun restoreBackup() = maintain("正在恢复聊天与记忆…") {
        val document = requireNotNull(pendingBackup) { "请重新选择聊天备份" }
        require(speechTasks.store.unfinished().isEmpty()) { "请先完成或停止语音生成" }
        conversations.exclusive {
            speechTasks.withIdleWorker {
                require(speechTasks.store.unfinished().isEmpty()) { "请先完成或停止语音生成" }
                ChatBackup.restore(context, profile, document)
            }
        }
        pendingBackup = null
        preferences.edit().putString("draft", "").commit()
        mutable.update { it.copy(backupPreview = null, hasRestorePoint = true, draft = "", dataRevision = it.dataRevision + 1) }
        "聊天与记忆已恢复；旧录音仍在语音文件页，可导出恢复前备份"
    }
    private fun maintain(message: String, action: suspend () -> String) {
        if (state.value.busy) return
        mutable.update { it.copy(busy = true, status = message) }
        maintenance = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { action() }
                refresh(); mutable.update { it.copy(status = result) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(status = error.message ?: "操作失败") } }
            finally {
                maintenance = null
                mutable.update { it.copy(busy = false, hasRestorePoint = ChatBackup.restorePoint(context).isFile) }
                refresh()
                refreshResources()
            }
        }
    }
    fun saveNotes(text: String) { if (state.value.busy) return; database.saveNotes(profile.id, text); mutable.update { it.copy(status = "本地备注已保存", notesText = text.take(2000)) } }
    fun resetMemory() { if (state.value.busy) return; database.resetMemory(profile.id); mutable.update { it.copy(status = "自动记忆已清除；聊天记录保留，旧对话不再自动带入") } }
    private fun refresh() {
        if (!disposed && !(state.value.busy && maintenance != null)) mutable.update {
            val rows = database.messages(profile.id)
            val active = activeMessageIds(speechTasks.state.value)
            val pending = rows.lastOrNull { row -> row.role == "assistant" }?.takeIf { it.awaitingVoice }?.let { reply ->
                PendingVoiceReply(reply.id, rows.firstOrNull { row -> row.id == reply.replyTo }?.text.orEmpty())
            }
            it.copy(name = profile.name, stage = profile.stage, characterId = profile.id,
                messages = rows.filterNot { it.awaitingVoice },
                pendingVoiceReply = pending,
                voiceRetryId = rows.lastOrNull { row -> row.awaitingVoice && row.id !in active }?.id,
                notesText = database.memory(profile.id).getString("notes"),
                bond = database.stories.bond(DailyStories.scope(profile), includeChanges = true))
        }
    }
    private fun audioFor(letter: DailyLetter?, jobs: List<VoiceJob> = speechTasks.state.value): VoiceJob? =
        letter?.let { card -> jobs.firstOrNull { it.request.key == card.voiceKey(DailyStories.scope(profile)) } }

    fun requestLetter(retry: Boolean = false) {
        refreshAppearanceDay()
        if (disposed || state.value.characterId.isBlank() || maintenance != null || letterRequest?.isActive == true) return
        val day = LocalDate.now()
        val character = profile
        val scope = DailyStories.scope(character)
        val cached = database.stories.letter(scope, day)
        if (cached != null) {
            val audio = audioFor(cached)
            mutable.update { it.copy(letter = cached, letterAudio = audio, letterError = "",
                letterTalk = it.letterTalk?.takeIf { value -> value == day }) }
            if (cached.opened && audio == null && ModelPacks.voiceReady(context)) prepareLetterAudio(cached)
            return
        }
        mutable.update { it.copy(letter = null, letterAudio = null, letterTalk = null) }
        val config = config()
        if (config.model.isBlank()) {
            mutable.update { it.copy(letterError = "设置聊天模型后就能收到来信。") }
            return
        }
        val attempt = "$scope/$day/${config.provider}/${config.model}"
        if (!retry && lastLetterAttempt == attempt) return
        lastLetterAttempt = attempt
        letterRequest = viewModelScope.launch {
            mutable.update { it.copy(letterLoading = true, letterError = "") }
            try {
                val birthday = state.value.birthday == MonthDay.from(day).toString().removePrefix("--")
                val letter = conversations.dailyLetter(character, config, day, birthday)
                if (profile == character && LocalDate.now() == day) {
                    mutable.update { it.copy(letter = letter, letterAudio = audioFor(letter)) }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (profile == character) {
                    val reason = when {
                        error is ChatApi.ApiFailure && config.provider == ApiProvider.CHATGPT && error.code in setOf(401, 403) ->
                            "订阅服务未接受本次授权（HTTP ${error.code}），请检查登录状态和所选模型。"
                        error is ChatApi.ApiFailure -> error.message
                        error is java.io.IOException -> "网络连接中断，请重试。"
                        error.message in setOf("请先使用ChatGPT订阅登录", "请重新登录并授权订阅额度", "ChatGPT登录已失效，请重新登录",
                            "连接失败，请检查网络和接口地址", "请先填写API Key", "AI没有返回有效的双语回复，请重试",
                            "AI回复缺少日文或中文，或内容过长", "来信太长，可以重新生成", "ChatGPT回复未完成，请检查订阅额度或重试",
                            "API连接提前结束，回复尚未完成，请重试") -> error.message
                        else -> "请检查 API 设置或网络后重试。"
                    }
                    mutable.update { it.copy(letterError = "今天的来信没生成。$reason") }
                }
            } finally { if (profile == character) mutable.update { it.copy(letterLoading = false) } }
        }
    }

    private fun prepareLetterAudio(letter: DailyLetter): VoiceJob? {
        if (!ModelPacks.voiceReady(context)) {
            mutable.update { it.copy(status = "请选择当前角色的声音包，来信文字可正常阅读") }
            return null
        }
        return runCatching {
            val request = VoiceRequest(letter.voiceKey(DailyStories.scope(profile)), VoiceJobKind.TEXT, letter.ja,
                profile.speechText(letter.ja), state.value.steps, profile.id, autoplay = false)
            speechTasks.submit(request, reuseReady = true)
        }.onFailure { mutable.update { it.copy(status = "来信语音启动失败，可以手动重试") } }.getOrNull()
    }

    fun acknowledgeLetter() {
        val letter = state.value.letter?.takeIf { !it.opened && it.day == LocalDate.now() } ?: return
        database.stories.open(DailyStories.scope(profile), letter.day)
        mutable.update { it.copy(letter = letter.copy(opened = true), letterIntro = letter.day,
            letterTalk = letter.day, relationshipTalk = false,
            letterAutoplay = letter.day.takeIf { _ -> it.autoSpeak }) }
        if (prepareLetterAudio(letter) == null) {
            mutable.update { it.copy(letterAutoplay = null) }
        }
    }

    fun playLetter(automatic: Boolean = false) {
        val letter = state.value.letter ?: return
        val job = audioFor(letter)?.takeIf { it.status == VoiceJobStatus.READY } ?: return
        runCatching { speechTasks.play(job, automatic) }.onFailure { mutable.update { it.copy(status = "来信语音播放失败") } }
    }

    fun finishLetterAutoplay(visible: Boolean) {
        val snapshot = state.value
        if (snapshot.letterAutoplay == null || snapshot.letterAudio?.status != VoiceJobStatus.READY) return
        mutable.update { it.copy(letterAutoplay = null) }
        if (visible && (context as? VoiceChatApplication)?.isVisible == true &&
            snapshot.autoSpeak && !snapshot.busy) playLetter(automatic = true)
    }

    fun talkAboutLetter() {
        val day = state.value.letter?.day?.takeIf { it == LocalDate.now() } ?: return
        mutable.update { it.copy(letterTalk = day, relationshipTalk = false) }
    }

    fun endStoryTalk() { mutable.update { it.copy(letterTalk = null, relationshipTalk = false) } }

    fun talkAboutRelationship() {
        if (state.value.bond.offered == null) return
        mutable.update { it.copy(letterTalk = null, relationshipTalk = true) }
    }

    fun relationshipGrowth(enabled: Boolean) {
        if (state.value.busy) return
        database.stories.growth(DailyStories.scope(profile), enabled)
        if (!enabled && state.value.relationshipTalk) endStoryTalk()
        refresh()
    }

    fun deferRelationship(defer: Boolean) {
        if (state.value.busy) return
        database.stories.defer(DailyStories.scope(profile), defer)
        if (state.value.relationshipTalk) endStoryTalk()
        refresh()
    }

    fun acceptRelationship(stage: BondStage) {
        if (state.value.busy) return
        if (database.stories.advance(DailyStories.scope(profile), stage)) endStoryTalk()
        refresh()
    }
    fun send() { requestTurn(null) }
    fun retry(id: Long) { requestTurn(id) }
    private fun requestTurn(retryId: Long?) {
        if (state.value.busy || (retryId == null && state.value.draft.isBlank())) return
        val text = state.value.draft.trim()
        val character = profile
        val story = state.value.letterTalk
        val relationship = state.value.relationshipTalk
        val awaitVoice = state.value.autoSpeak && ModelPacks.voiceReady(context)
        val outgoingPrompt = if (!awaitVoice) null else if (retryId == null) text
            else state.value.messages.firstOrNull { it.id == retryId }?.text.orEmpty()
        network = viewModelScope.launch {
            mutable.update { it.copy(busy = true, outgoingVoicePrompt = outgoingPrompt, letterAutoplay = null,
                status = if (awaitVoice) "" else if (retryId == null) "正在回复…" else "正在重试回复…") }
            try {
                val config = settings.load().validated()
                require(config.model.isNotBlank()) { "请在设置中选择或填写模型ID" }
                val result = conversations.send(character, config, text, retryId, story, relationship, awaitVoice) {
                    withContext(Dispatchers.Main) { if (retryId == null) edit(""); refresh() }
                }
                refresh()
                mutable.update { it.copy(status = if (awaitVoice) "" else "回复完成", model = result.model, letterIntro = null) }
                if (awaitVoice) speak(result.messageId, automatic = true)
            } catch (e: CancellationException) { mutable.update { it.copy(status = "已取消"); }; refresh(); throw e }
            catch (e: Exception) { refresh(); mutable.update { it.copy(status = e.message ?: "回复失败，可在原消息处重试") } }
            finally {
                mutable.update { it.copy(busy = false, outgoingVoicePrompt = null, partialJa = "", partialZh = "") }
                refresh()
            }
        }
    }
    fun retryVoiceReply() {
        if (state.value.busy || maintenance != null) return
        val id = state.value.voiceRetryId ?: return
        val signature = ModelPacks.selected(context)
        val old = speechTasks.state.value.firstOrNull {
            it.request.messageId == id && it.request.modelSignature == signature &&
                (it.status == VoiceJobStatus.FAILED || it.status == VoiceJobStatus.CANCELLED)
        }
        try {
            if (old != null) speechTasks.retry(old.id) else speak(id, automatic = true)
            refresh()
        } catch (error: Exception) {
            mutable.update { it.copy(status = error.message ?: "语音任务启动失败") }
        }
    }
    fun speak(id: Long, automatic: Boolean = false) {
        if (maintenance != null) return
        val rows = if (automatic) database.messages(profile.id) else state.value.messages
        val row = rows.firstOrNull { it.id == id && it.role == "assistant" } ?: return
        if (!automatic) {
            playbackRequest?.cancel()
            playbackFeedback("")
        }
        val cached = row.audio?.let { File(context.filesDir, it) }
        if (cached?.isFile == true) {
            runCatching {
                if (automatic) speechTasks.player.playAutomatic(cached) else speechTasks.player.play(cached)
            }.onFailure { playbackFeedback("音频播放失败") }
            return
        }
        try {
            val active = speechTasks.state.value.firstOrNull {
                it.request.key == "chat:$id" && it.status in setOf(VoiceJobStatus.QUEUED, VoiceJobStatus.RUNNING)
            }
            if (active != null) {
                if (!automatic) previewSpeech(active)
                return
            }
            val signature = ModelPacks.selected(context)
            val reference = ChatVoiceTone.select(row.voiceTone, ModelPacks.references(context, signature))
            val job = speechTasks.submit(VoiceRequest("chat:$id", VoiceJobKind.CHAT, row.text,
                profile.speechText(row.text), state.value.steps, profile.id, id,
                modelSignature = signature, referencePreset = reference))
            if (job.status == VoiceJobStatus.READY) speechTasks.play(job, automatic)
            else if (!automatic) previewSpeech(job)
        } catch (error: Exception) { playbackFeedback(error.message ?: "语音任务启动失败") }
    }
    private fun previewSpeech(job: VoiceJob) {
        playbackRequest = viewModelScope.launch {
            try {
                if (!speechTasks.playGeneratedParts(job)) playbackFeedback("还没有合成完的片段，稍后再点播放")
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { playbackFeedback("音频播放失败，可以再试一次") }
        }
    }
    private fun playbackFeedback(message: String) {
        mutable.update { it.copy(playbackStatus = message) }
    }
    fun resumeSpeech() {
        refreshAppearanceDay()
        speechTasks.resumePending()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { speechTasks.reconcileCompletedMessages() }
            refresh()
        }
    }
    private fun refreshAppearanceDay() {
        val today = LocalDate.now()
        mutable.update {
            if (it.appearanceDay == today) it else it.copy(appearanceDay = today, letterTalk = null,
                letterIntro = null, letterAutoplay = null)
        }
    }
    fun cancel() { network?.cancel(); playbackRequest?.cancel(); speechTasks.cancelAll() }
    override fun onCleared() {
        // Leaving a screen must not cancel a foreground-service-owned speech job.
        disposed = true
        maintenance?.cancel()
        resourceRefresh?.cancel()
        letterRequest?.cancel()
        playbackRequest?.cancel()
        network?.cancel()
        login?.cancel()
        database.close()
        super.onCleared()
    }
}
