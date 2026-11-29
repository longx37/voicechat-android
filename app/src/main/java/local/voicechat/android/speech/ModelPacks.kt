package local.voicechat.android.speech

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

object ModelPacks {
    fun voice(context: Context) = File(context.filesDir, "voice")
    fun voiceReady(context: Context) = File(voice(context), "verified.ok").isFile &&
        File(voice(context), "manifest.json").isFile

    suspend fun import(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val staging = File(context.filesDir, "import-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val root = staging.canonicalPath + File.separator
            val names = HashSet<String>()
            var total = 0L
            val input = requireNotNull(context.contentResolver.openInputStream(uri)) { "无法读取测试包" }
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    coroutineContext.ensureActive()
                    require(names.size < 100 && names.add(entry.name)) { "测试包包含重复或过多文件" }
                    val file = File(staging, entry.name)
                    require(file.canonicalPath.startsWith(root)) { "测试包路径无效" }
                    if (entry.isDirectory) { file.mkdirs(); continue }
                    file.parentFile!!.mkdirs()
                    file.outputStream().use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            coroutineContext.ensureActive()
                            total += count
                            require(total <= 6L * 1024 * 1024 * 1024) { "测试包过大" }
                            output.write(buffer, 0, count)
                        }
                    }
                }
            }
            val manifestFile = File(staging, "manifest.json")
            require(manifestFile.length() in 1..1_000_000) { "测试包清单无效" }
            val manifest = JSONObject(manifestFile.readText())
            val kind = manifest.getString("kind")
            require(kind in setOf("fixed_sentence_benchmark", "free_text_tts")) { "不支持的语音包类型" }
            val files = manifest.getJSONObject("files")
            val required = if (kind == "free_text_tts") listOf("frontend.onnx", "denoiser.onnx", "decoder.onnx",
                "tokenizer.json", "tokenizer-meta.json") else listOf("denoiser.onnx", "decoder.onnx", "noise.bin")
            require(required.all(files::has)) { "语音包缺少必要文件" }
            for (name in files.keys()) {
                coroutineContext.ensureActive()
                val file = File(staging, name)
                require(file.canonicalPath.startsWith(root) && file.isFile) { "清单文件路径无效" }
                val spec = files.getJSONObject(name)
                require(file.length() == spec.getLong("bytes")) { "文件长度不符：$name" }
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { stream ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        coroutineContext.ensureActive()
                        digest.update(buffer, 0, count)
                    }
                }
                require(digest.digest().joinToString("") { "%02x".format(it) } == spec.getString("sha256")) {
                    "文件校验失败：$name"
                }
            }
            File(staging, "verified.ok").writeText("SHA-256 verified")
            coroutineContext.ensureActive()
            val target = if (kind == "free_text_tts") voice(context) else BenchmarkEngine.pack(context)
            val backup = File(context.filesDir, "${target.name}-previous")
            SpeechExecution.mutex.withLock {
                VoiceRuntime.clearLocked()
                // Renames are on the same filesystem; a cancelled import keeps the old pack intact.
                backup.deleteRecursively()
                if (target.exists()) check(target.renameTo(backup)) { "无法暂存原语音包" }
                if (!staging.renameTo(target)) {
                    backup.renameTo(target)
                    error("无法保存新语音包")
                }
                backup.deleteRecursively()
            }
        } finally { staging.deleteRecursively() }
    }
}
