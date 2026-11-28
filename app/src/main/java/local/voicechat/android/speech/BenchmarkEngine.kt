package local.voicechat.android.speech

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.roundToLong

object BenchmarkEngine {
    fun pack(context: Context) = File(context.filesDir, "benchmark")
    fun ready(context: Context) = File(pack(context), "manifest.json").isFile && File(pack(context), "verified.ok").isFile

    fun lastResult(context: Context): File? = runCatching {
        val directory = File(context.filesDir, "results")
        val wave = File(directory, "voice.wav").takeIf { it.isFile }
            ?: directory.listFiles()?.filter { it.extension.equals("wav", ignoreCase = true) }
                ?.maxByOrNull { it.lastModified() }
            ?: error("没有已保存的语音")
        val report = JSONObject(File(directory, "report.json").readText())
        val samples = (report.getDouble("audio_seconds") * 48000).roundToLong()
        require(samples > 0 && wave.length() == 44 + samples * 2)
        val header = ByteArray(12)
        wave.inputStream().use { require(it.read(header) == header.size) }
        require(String(header, 0, 4, Charsets.US_ASCII) == "RIFF")
        require(String(header, 8, 4, Charsets.US_ASCII) == "WAVE")
        wave
    }.getOrNull()

    suspend fun importPack(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val target = pack(context).apply { mkdirs() }
        File(target, "verified.ok").delete()
        // A failed import must never leave an apparently ready pack.
        File(target, "manifest.json").delete()
        val root = target.canonicalPath + File.separator
        var total = 0L
        context.contentResolver.openInputStream(uri)!!.use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    coroutineContext.ensureActive()
                    val file = File(target, entry.name)
                    require(file.canonicalPath.startsWith(root)) { "测试包路径无效" }
                    if (!entry.isDirectory) {
                        file.parentFile!!.mkdirs()
                        file.outputStream().use { out ->
                            val buffer = ByteArray(1024 * 1024)
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                coroutineContext.ensureActive()
                                total += count
                                require(total <= 6L * 1024 * 1024 * 1024) { "测试包过大" }
                                out.write(buffer, 0, count)
                            }
                        }
                    }
                }
            }
        }
        val manifestFile = File(target, "manifest.json")
        try {
            val manifest = JSONObject(manifestFile.readText())
            require(manifest.getString("kind") == "fixed_sentence_benchmark") { "不是语音测试包" }
            val files = manifest.getJSONObject("files")
            for (name in files.keys()) {
                coroutineContext.ensureActive()
                val file = File(target, name)
                require(file.canonicalPath.startsWith(root))
                val spec = files.getJSONObject(name)
                require(file.length() == spec.getLong("bytes")) { "文件长度不符：$name" }
                val hash = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        coroutineContext.ensureActive()
                        hash.update(buffer, 0, count)
                    }
                }
                require(hash.digest().joinToString("") { "%02x".format(it) } == spec.getString("sha256")) {
                    "文件校验失败：$name"
                }
            }
            require(files.has("denoiser.onnx") && files.has("decoder.onnx") && files.has("noise.bin"))
            File(target, "verified.ok").writeText("SHA-256 verified")
        } catch (error: Throwable) {
            manifestFile.delete()
            throw error
        }
    }

    suspend fun generate(context: Context, steps: Int, progress: (String) -> Unit): File = withContext(Dispatchers.Default) {
        require(steps in listOf(8, 40))
        require(ready(context)) { "请先完整导入并校验测试包" }
        val directory = pack(context)
        val spec = JSONObject(File(directory, "manifest.json").readText())
        require(spec.getString("schedule") == "descending_0.999_to_0")
        val shape = spec.getJSONArray("shape").let { a -> LongArray(a.length()) { a.getLong(it) } }
        require(shape.size == 3 && shape[0] == 1L)
        val count = shape.fold(1L) { n, v -> n * v }.toInt()
        require(count in 1..1_000_000)
        val bytes = File(directory, "noise.bin").readBytes()
        require(bytes.size == count * 4)
        val x = FloatArray(count)
        val scales = spec.getJSONArray("cfg_scales").let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(x)
        var observedPss = Debug.getPss()
        val env = OrtEnvironment.getEnvironment()
        val started = SystemClock.elapsedRealtime()
        progress("正在加载语音模型…")
        val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(4); setInterOpNumThreads(1) }
        var loadMs: Long
        var diffusionMs: Long
        var decodeMs: Long
        val audio: FloatArray
        options.use {
            env.createSession(File(directory, "denoiser.onnx").absolutePath, options).use { denoiser ->
                loadMs = SystemClock.elapsedRealtime() - started
                observedPss = max(observedPss, Debug.getPss())
                val runStart = SystemClock.elapsedRealtime()
                for (step in 0 until steps) {
                    coroutineContext.ensureActive()
                    progress("正在生成：${step + 1}/$steps")
                    val t = EulerSampler.time(step, steps)
                    val batch = if (t >= spec.getDouble("cfg_min_t")) spec.getInt("cfg_batch") else 1
                    val expanded = FloatArray(count * batch)
                    for (b in 0 until batch) x.copyInto(expanded, b * count)
                    val inputShape = shape.clone().apply { this[0] = batch.toLong() }
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(expanded), inputShape).use { latent ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(batch) { t }), longArrayOf(batch.toLong())).use { time ->
                            denoiser.run(mapOf("x_t" to latent, "t" to time)).use { output ->
                                val tensor = output[0] as OnnxTensor
                                val values = FloatArray(count * batch)
                                tensor.floatBuffer.get(values)
                                EulerSampler.advance(x, values, batch, scales, EulerSampler.time(step + 1, steps) - t)
                            }
                        }
                    }
                    observedPss = max(observedPss, Debug.getPss())
                }
                diffusionMs = SystemClock.elapsedRealtime() - runStart
            }
            coroutineContext.ensureActive()
            progress("正在把声音转换为音频…")
            val decodeStart = SystemClock.elapsedRealtime()
            env.createSession(File(directory, "decoder.onnx").absolutePath, options).use { decoder ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(x), shape).use { latent ->
                    decoder.run(mapOf("latent" to latent)).use { output ->
                        val values = (output[0] as OnnxTensor).floatBuffer
                        audio = FloatArray(values.remaining())
                        values.get(audio)
                    }
                }
                observedPss = max(observedPss, Debug.getPss())
            }
            decodeMs = SystemClock.elapsedRealtime() - decodeStart
        }
        require(audio.isNotEmpty() && audio.all { it.isFinite() }) { "生成结果包含无效音频" }
        val results = File(context.filesDir, "results").apply { mkdirs() }
        val wave = File(results, "voice.wav")
        writeWave(wave, audio, spec.getInt("sample_rate"))
        val report = JSONObject().apply {
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android", Build.VERSION.RELEASE)
            put("abi", Build.SUPPORTED_ABIS.first())
            put("text", spec.getString("text"))
            put("scope", spec.getString("scope"))
            put("adapter_sha256", spec.getString("adapter_sha256"))
            put("steps", steps); put("threads", 4)
            put("load_ms", loadMs); put("diffusion_ms", diffusionMs); put("decoder_load_and_run_ms", decodeMs)
            put("audio_seconds", audio.size.toDouble() / spec.getInt("sample_rate"))
            put("observed_peak_pss_mb", observedPss / 1024.0)
            put("total_ms", SystemClock.elapsedRealtime() - started)
            put("listening_quality_verified", false)
        }
        File(results, "report.json").writeText(report.toString(2))
        progress("生成完成：${(diffusionMs + decodeMs) / 1000.0}秒；观测最高内存 ${observedPss / 1024} MB")
        wave
    }

    fun shareArchive(context: Context): File {
        val root = File(context.filesDir, "results")
        val wave = requireNotNull(lastResult(context)) { "没有完整的语音结果可导出" }
        val output = File(root, "voice-test-result.zip")
        ZipOutputStream(output.outputStream()).use { zip ->
            for ((name, file) in listOf("report.json" to File(root, "report.json"), "voice.wav" to wave)) {
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return output
    }

    private fun writeWave(file: File, audio: FloatArray, rate: Int) {
        DataOutputStream(file.outputStream()).use { out ->
            fun intLE(value: Int) { out.writeInt(Integer.reverseBytes(value)) }
            fun shortLE(value: Int) { out.writeShort(java.lang.Short.reverseBytes(value.toShort()).toInt()) }
            out.writeBytes("RIFF"); intLE(36 + audio.size * 2); out.writeBytes("WAVEfmt ")
            intLE(16); shortLE(1); shortLE(1); intLE(rate); intLE(rate * 2); shortLE(2); shortLE(16)
            out.writeBytes("data"); intLE(audio.size * 2)
            for (value in audio) shortLE((value.coerceIn(-1f, 1f) * 32767).toInt())
        }
    }
}
