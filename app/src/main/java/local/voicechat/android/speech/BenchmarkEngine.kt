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
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.max

object BenchmarkEngine {
    fun pack(context: Context) = File(context.filesDir, "benchmark")
    fun ready(context: Context) = File(pack(context), "manifest.json").isFile && File(pack(context), "verified.ok").isFile

    fun lastResult(context: Context): File? = VoiceResults.last(context)

    suspend fun importPack(context: Context, uri: Uri) = ModelPacks.import(context, uri)

    suspend fun generate(context: Context, steps: Int, progress: (String) -> Unit): File {
        val speech = synthesize(context, steps, progress, null)
        return VoiceResults.save(context, speech.samples, speech.sampleRate, speech.report)
    }

    suspend fun synthesize(context: Context, steps: Int, progress: (String) -> Unit,
        checkpoint: GenerationCheckpoint?, expectedModel: String = ""): VoiceEngine.Speech = withContext(Dispatchers.Default) {
        SpeechExecution.mutex.withLock {
        require(steps in listOf(8, 40))
        require(ready(context)) { "请先完整导入并校验测试包" }
        val directory = pack(context)
        require(expectedModel.isEmpty() || GenerationCheckpoint.hash(File(directory, "manifest.json").readText()) == expectedModel) { "声音包已更换，请恢复原声音包或重新提交" }
        val spec = JSONObject(File(directory, "manifest.json").readText())
        require(spec.getString("schedule") == "descending_0.999_to_0")
        val shape = spec.getJSONArray("shape").let { a -> LongArray(a.length()) { a.getLong(it) } }
        require(shape.size == 3 && shape[0] == 1L)
        checkpoint?.open(spec.getString("text"), steps,
            GenerationCheckpoint.hash(File(directory, "manifest.json").readText()), listOf(spec.getString("text")))
        if (checkpoint != null && checkpoint.pending().isEmpty()) return@withLock checkpoint.completed().first()
        val restored = checkpoint?.loadStep(spec.getString("text"), shape, steps)
        val firstStep = restored?.nextStep ?: 0
        val count = shape.fold(1L) { n, v -> n * v }.toInt()
        require(count in 1..1_000_000)
        val bytes = File(directory, "noise.bin").readBytes()
        require(bytes.size == count * 4)
        val x = FloatArray(count)
        val scales = spec.getJSONArray("cfg_scales").let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
        if (restored == null) ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(x)
        else restored.latent.copyInto(x)
        checkpoint?.saveStep(spec.getString("text"), shape, steps, firstStep, 42, x)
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
                for (step in firstStep until steps) {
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
                    checkpoint?.saveStep(spec.getString("text"), shape, steps, step + 1, 42, x)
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
        val report = JSONObject().apply {
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android", Build.VERSION.RELEASE)
            put("abi", Build.SUPPORTED_ABIS.first())
            put("text", spec.getString("text"))
            put("scope", spec.getString("scope"))
            put("adapter_sha256", spec.getString("adapter_sha256"))
            put("steps", steps); put("threads", 4); put("resumed_from_step", firstStep)
            put("load_ms", loadMs); put("diffusion_ms", diffusionMs); put("decoder_load_and_run_ms", decodeMs)
            put("audio_seconds", audio.size.toDouble() / spec.getInt("sample_rate"))
            put("observed_peak_pss_mb", observedPss / 1024.0)
            put("total_ms", SystemClock.elapsedRealtime() - started)
            put("listening_quality_verified", false)
        }
        coroutineContext.ensureActive()
        val speech = VoiceEngine.Speech(audio, spec.getInt("sample_rate"), report)
        checkpoint?.complete(speech, emptyList())
        progress("生成完成：${(diffusionMs + decodeMs) / 1000.0}秒；观测最高内存 ${observedPss / 1024} MB")
        speech
        }
    }

    fun shareArchive(context: Context): File = VoiceResults.archive(context)
}
