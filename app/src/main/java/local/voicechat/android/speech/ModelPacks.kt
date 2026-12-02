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
    val referenceLabels = mapOf("natural" to "自然", "gentle" to "轻柔", "bright" to "轻快",
        "concerned" to "关心", "shy" to "害羞", "playful" to "打趣", "serious" to "认真",
        "surprised" to "惊讶", "happy" to "开心", "angry" to "生气", "sad" to "伤心")
    fun references(manifest: JSONObject): List<String> = when (manifest.getInt("schema")) {
        2 -> listOf("natural")
        3 -> manifest.getJSONArray("reference_presets").let { presets ->
            (0 until presets.length()).map(presets::getString).also { ids ->
                require(ids.firstOrNull() == "natural" && ids.all { it.matches(REFERENCE_ID) } &&
                    ids.size == ids.distinct().size) { "声音包参考音配置无效" }
            }
        }
        else -> error("声音包导出格式不兼容")
    }
    private val REFERENCE_ID = Regex("[a-z][a-z0-9_-]{0,31}")
    fun references(context: Context, signature: String = ""): List<String> = runCatching {
        val pack = if (signature.isBlank()) voice(context) else resolve(context, signature)
        references(JSONObject(File(pack, "manifest.json").readText()))
    }.getOrDefault(listOf("natural"))
    data class Pack(val id: String, val name: String, val bytes: Long, val format: String)
    private fun prefs(context: Context) = context.getSharedPreferences("resources", 0)
    private fun legacy(context: Context) = File(context.filesDir, "voice")
    private fun directory(context: Context) = File(context.filesDir, "voice-packs").apply { mkdirs() }
    private fun identity(file: File) = runCatching { File(file, "manifest.json").takeIf { it.isFile && it.length() in 1..1_000_000 }?.let { GenerationCheckpoint.hash(it.readText()) }.orEmpty() }.getOrDefault("")
    fun resolve(context: Context, signature: String): File {
        require(Regex("[a-f0-9]{64}").matches(signature)) { "声音版本无效" }
        val old = legacy(context)
        val pack = if (identity(old) == signature) old else File(directory(context), signature)
        require(File(pack, "verified.ok").isFile && identity(pack) == signature) { "任务绑定的声音包已不存在，请恢复该声音包" }
        JSONObject(File(pack, "manifest.json").readText())
        return pack
    }
    fun voice(context: Context): File {
        val selected = prefs(context).getString("voice", null) ?: return legacy(context)
        return runCatching { resolve(context, selected) }.getOrElse { File(context.filesDir, "voice-unselected") }
    }
    fun available(context: Context): List<Pack> = (listOf(legacy(context)) + directory(context).listFiles().orEmpty().toList())
        .filter { File(it, "verified.ok").isFile && identity(it).isNotBlank() }.distinctBy(::identity).mapNotNull { folder -> runCatching {
            val manifest = JSONObject(File(folder, "manifest.json").readText()); val id = identity(folder)
            val label = runCatching { File(folder, "package-info.json").takeIf { it.isFile && it.length() <= 4096 }?.let { JSONObject(it.readText()).optString("name") } }.getOrNull()
            Pack(id, label?.takeIf { it.isNotBlank() } ?: "声音 ${id.take(6)}", folder.walkTopDown().filter(File::isFile).sumOf(File::length),
                "Small RF · 格式${manifest.optInt("schema", 2)}")
        }.getOrNull() }
    fun selected(context: Context) = identity(voice(context))
    fun select(context: Context, character: String, id: String) {
        resolve(context, id)
        check(prefs(context).edit().putString("voice", id).putString("voice-for:$character", id).putBoolean("voice-binding-migrated", true).commit()) { "无法保存声音选择" }
    }
    fun rename(context: Context, id: String, name: String) {
        val label = name.trim(); require(label.length in 1..80) { "声音名称需为1～80个字符" }
        val file = android.util.AtomicFile(File(resolve(context, id), "package-info.json"))
        val stream = file.startWrite()
        try { stream.write(JSONObject().put("name", label).toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (error: Throwable) { file.failWrite(stream); throw error }
    }
    fun activateCharacter(context: Context, character: String, migrate: Boolean = false) {
        val preferences = prefs(context)
        val bound = preferences.getString("voice-for:$character", null)
        val legacy = if (bound == null && migrate && !preferences.getBoolean("voice-binding-migrated", false))
            selected(context).takeIf { runCatching { resolve(context, it) }.isSuccess } else null
        val edit = preferences.edit().putString("voice", bound ?: legacy ?: "none")
        if (legacy != null) edit.putString("voice-for:$character", legacy)
        if (migrate) edit.putBoolean("voice-binding-migrated", true)
        check(edit.commit()) { "无法保存角色声音绑定" }
    }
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
                            require(staging.usableSpace > count + 64L * 1024 * 1024) { "存储空间不足，请先清理空间" }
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
            if (kind == "free_text_tts") references(manifest)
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
            if (kind == "free_text_tts") {
                val id = identity(staging)
                val name = runCatching {
                    context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull()?.take(120) ?: "声音 ${id.take(6)}"
                File(staging, "package-info.json").writeText(JSONObject().put("name", name).toString())
                val target = File(directory(context), id)
                if (runCatching { resolve(context, id) }.isFailure) check(staging.renameTo(target)) { "无法保存声音包" }
                select(context, prefs(context).getString("character", "default")!!, id)
                return@withContext
            }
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
