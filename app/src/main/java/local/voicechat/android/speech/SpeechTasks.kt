package local.voicechat.android.speech

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import local.voicechat.android.VoiceChatApplication
import local.voicechat.android.chat.ChatStore
import org.json.JSONObject
import java.io.File

typealias SpeechRenderer = suspend (VoiceRequest, GenerationCheckpoint, (String) -> Unit) -> VoiceEngine.Speech

/** Application-owned queue. Screens observe it; only the foreground service drains it. */
class SpeechTasks(
    context: Context,
    private val renderer: SpeechRenderer? = null,
    private val launchService: (Context) -> Unit = SpeechService::start,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val modelIdentity: (VoiceJobKind) -> String = { kind ->
        val pack = if (kind == VoiceJobKind.BENCHMARK) BenchmarkEngine.pack(context) else ModelPacks.voice(context)
        File(pack, "manifest.json").takeIf { it.isFile }?.let { GenerationCheckpoint.hash(it.readText()) }.orEmpty()
    },
) {
    private val context = context.applicationContext
    val store = VoiceJobs(this.context)
    val player = VoicePlayer()
    private val mutable = MutableStateFlow(store.all())
    val state = mutable.asStateFlow()
    private val worker = Mutex()
    @Volatile private var active: Deferred<VoiceEngine.Speech>? = null

    fun submit(request: VoiceRequest, reuseReady: Boolean = request.kind == VoiceJobKind.CHAT): VoiceJob {
        val bound = if (request.modelSignature.isBlank()) request.copy(modelSignature = modelIdentity(request.kind)) else request
        val job = store.enqueue(bound, reuseReady) { File(context.filesDir, it).isFile }
        refresh()
        if (job.status in setOf(VoiceJobStatus.QUEUED, VoiceJobStatus.RUNNING)) resumePending()
        return job
    }
    fun resumePending() {
        if (store.unfinished().isEmpty()) return
        try { launchService(context) }
        catch (_: IllegalStateException) {
            // Android disallows a new FGS after the app has already gone into the background.
            // The durable request is kept; returning to the Activity starts this same task.
        }
    }
    fun cancelAll() {
        store.cancelAll()
        active?.cancel()
        player.stop()
        refresh()
    }
    fun refresh() { mutable.value = store.all() }
    internal suspend fun withIdleWorker(action: () -> Unit) { worker.withLock { action() } }
    fun retry(id: String) { store.retry(id); refresh(); resumePending() }
    fun file(job: VoiceJob): File? = job.output?.let { File(context.filesDir, it) }?.takeIf { it.isFile }
    fun play(job: VoiceJob) { file(job)?.let(player::play) }
    fun reconcileCompletedMessages() {
        val ready = store.all().filter { it.status == VoiceJobStatus.READY && it.request.messageId != null && file(it) != null }
        if (ready.isEmpty()) return
        val chat = ChatStore(context)
        try { ready.forEach { chat.attachAudio(it.request.messageId!!, it.output!!) } } finally { chat.close() }
    }

    suspend fun processQueue(onProgress: (VoiceJob) -> Unit = {}) = withContext(dispatcher) {
        worker.withLock {
            while (true) {
                currentCoroutineContext().ensureActive()
                val job = store.unfinished().firstOrNull() ?: break
                val work = workDirectory(job.id)
                try {
                    if (!store.start(job.id)) continue
                    refresh()
                    onProgress(store.get(job.id)!!)
                    val restoredOutput = recoverPublished(job)
                    val output = restoredOutput ?: run {
                        val checkpoint = GenerationCheckpoint(work)
                        val speech = supervisorScope {
                            val rendering = async {
                                if (store.get(job.id)?.status != VoiceJobStatus.RUNNING) throw CancellationException("已停止")
                                val expectedModel = job.request.modelSignature.ifEmpty {
                                    if (renderer != null) "" else runCatching {
                                        JSONObject(File(work, "plan.json").readText()).getString("model")
                                    }.getOrElse { throw IllegalArgumentException("旧任务未记录声音包版本，请重新提交这条语音") }
                                }
                                require(expectedModel.isEmpty() || expectedModel == modelIdentity(job.request.kind)) {
                                    "声音包已更换，请恢复原声音包后继续，或重新提交这条语音"
                                }
                                val progress: (String) -> Unit = { message ->
                                    store.progress(job.id, message); refresh(); onProgress(store.get(job.id)!!)
                                }
                                renderer?.invoke(job.request, checkpoint, progress)
                                    ?: when (job.request.kind) {
                                        VoiceJobKind.BENCHMARK -> BenchmarkEngine.synthesize(context, job.request.steps, progress, checkpoint, expectedModel)
                                        else -> VoiceEngine.synthesizePersistent(context, job.request.spoken, job.request.steps, progress, checkpoint, expectedModel)
                                    }
                            }
                            active = rendering
                            rendering.await()
                        }
                        currentCoroutineContext().ensureActive()
                        if (store.get(job.id)?.status != VoiceJobStatus.RUNNING) throw CancellationException("已停止")
                        publish(job, speech)
                    }
                    currentCoroutineContext().ensureActive()
                    if (store.get(job.id)?.status != VoiceJobStatus.RUNNING) throw CancellationException("已停止")
                    if (!store.status(job.id, VoiceJobStatus.READY, "语音生成完成", output)) throw CancellationException("已停止")
                    if (job.request.messageId != null) {
                        val chat = ChatStore(context)
                        try { chat.attachAudio(job.request.messageId, output) } finally { chat.close() }
                    }
                    work.deleteRecursively()
                    refresh()
                    val finished = store.get(job.id)!!
                    onProgress(finished)
                    if (job.request.autoplay && (context as? VoiceChatApplication)?.isVisible == true) {
                        withContext(Dispatchers.Main) { runCatching { play(finished) } }
                    }
                } catch (cancelled: CancellationException) {
                    if (store.get(job.id)?.status == VoiceJobStatus.RUNNING) {
                        store.status(job.id, VoiceJobStatus.QUEUED, "进度已保存，等待继续")
                    }
                    refresh()
                    if (!currentCoroutineContext().isActiveCompat()) throw cancelled
                } catch (error: Exception) {
                    store.status(job.id, VoiceJobStatus.FAILED, "生成失败，可重新尝试", error = error.message ?: "语音生成失败")
                    refresh(); onProgress(store.get(job.id)!!)
                } finally { active = null }
            }
        }
    }

    private fun workDirectory(id: String): File {
        require(Regex("[a-f0-9-]{36}").matches(id))
        return File(context.filesDir, "speech-work/$id")
    }
    private fun publish(job: VoiceJob, speech: VoiceEngine.Speech): String {
        val folder = File(context.filesDir, "audio-library").apply { mkdirs() }
        val temporary = File(folder, "${job.id}.next")
        val output = File(folder, "${job.id}.wav")
        val report = JSONObject(speech.report.toString()).put("task_id", job.id).put("display_text", job.request.text)
            .put("model_signature", job.request.modelSignature)
            .put("attempts", store.get(job.id)!!.attempts).put("sample_rate", speech.sampleRate)
            .put("audio_seconds", speech.samples.size.toDouble() / speech.sampleRate)
        val metadata = AtomicFile(File(folder, "${job.id}.json"))
        val stream = metadata.startWrite()
        try { stream.write(report.toString(2).toByteArray()); metadata.finishWrite(stream) }
        catch (error: Throwable) { metadata.failWrite(stream); throw error }
        VoiceResults.writeWave(temporary, speech.samples, speech.sampleRate)
        check(temporary.renameTo(output)) { "无法保存生成的语音" }
        return "audio-library/${job.id}.wav"
    }
    private fun recoverPublished(job: VoiceJob): String? = runCatching {
        val path = "audio-library/${job.id}.wav"
        val file = File(context.filesDir, path)
        val report = JSONObject(File(context.filesDir, "audio-library/${job.id}.json").readText())
        val info = requireNotNull(VoiceResults.inspect(file))
        require(report.getString("task_id") == job.id)
        require(kotlin.math.abs(info.seconds - report.getDouble("audio_seconds")) < 1.0/info.rate)
        path
    }.getOrNull()

    companion object {
        fun get(context: Context): SpeechTasks = (context.applicationContext as VoiceChatApplication).speechTasks
    }
}

private fun kotlin.coroutines.CoroutineContext.isActiveCompat(): Boolean = this[kotlinx.coroutines.Job]?.isActive != false
