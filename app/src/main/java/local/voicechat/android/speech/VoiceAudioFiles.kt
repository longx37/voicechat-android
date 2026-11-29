package local.voicechat.android.speech

import android.content.Context
import android.util.AtomicFile
import local.voicechat.android.chat.ChatStore
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.sync.withLock

data class VoiceAudioFile(val path: String, val text: String, val created: Long, val bytes: Long,
    val seconds: Double?, val jobId: String? = null)

/** Only generated output directories are listed. Models and reference audio are excluded. */
class VoiceAudioFiles(private val context: Context, private val tasks: SpeechTasks) {
    private val roots = listOf("audio-library", "chat-audio", "results")
    fun list(): List<VoiceAudioFile> {
        val jobs = tasks.store.all().filter { it.output != null }.associateBy { it.output!! }
        val chat = ChatStore(context)
        val references = try { chat.audioReferences() } finally { chat.close() }
        return roots.flatMap { root ->
            File(context.filesDir, root).listFiles()?.filter { it.isFile && it.extension.equals("wav", true) }?.mapNotNull { file ->
                val path = "$root/${file.name}"
                val job = jobs[path]
                if (root == "audio-library" && tasks.store.get(file.nameWithoutExtension)?.status?.let { it != VoiceJobStatus.READY } == true) return@mapNotNull null
                val legacy = references[path]
                val testText = if (root == "results") runCatching { JSONObject(File(file.parentFile, "report.json").readText()).optString("text") }.getOrNull() else null
                VoiceAudioFile(path, job?.request?.text ?: legacy?.text ?: testText?.takeIf { it.isNotBlank() } ?: "已生成语音",
                    job?.created ?: legacy?.created ?: file.lastModified(), file.length(), VoiceResults.inspect(file)?.seconds, job?.id)
            } ?: emptyList()
        }.sortedByDescending { it.created }
    }
    fun resolve(path: String): File {
        val file = File(context.filesDir, path).canonicalFile
        require(roots.any { File(context.filesDir, it).canonicalFile == file.parentFile } && file.extension.equals("wav", true)) { "只能管理已生成的语音文件" }
        return file
    }
    fun delete(entry: VoiceAudioFile) {
        val file = resolve(entry.path)
        require(tasks.store.all().none { it.output == entry.path && it.status in setOf(VoiceJobStatus.RUNNING, VoiceJobStatus.QUEUED) }) { "请先停止这条语音的生成" }
        if (file.exists()) check(file.delete()) { "语音删除失败" }
        if (file.parentFile == File(context.filesDir, "audio-library").canonicalFile) {
            AtomicFile(File(file.parentFile, "${file.nameWithoutExtension}.json")).delete()
        }
        tasks.store.detach(entry.path)
        val chat = ChatStore(context)
        try { chat.detachAudio(entry.path) } finally { chat.close() }
        tasks.refresh()
    }
    suspend fun removeIncomplete(job: VoiceJob) = tasks.withIdleWorker {
        val latest = requireNotNull(tasks.store.get(job.id))
        require(latest.status !in setOf(VoiceJobStatus.RUNNING, VoiceJobStatus.QUEUED)) { "请先停止生成" }
        require(Regex("[a-f0-9-]{36}").matches(job.id))
        val work = File(context.filesDir, "speech-work/${job.id}")
        work.deleteRecursively()
        val folder = File(context.filesDir, "audio-library")
        File(folder, "${job.id}.wav").delete()
        File(folder, "${job.id}.next").delete()
        AtomicFile(File(folder, "${job.id}.json")).delete()
        tasks.store.remove(job.id)
        tasks.refresh()
    }
}
