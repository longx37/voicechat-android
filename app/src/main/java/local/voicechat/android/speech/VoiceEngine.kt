package local.voicechat.android.speech

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Random
import kotlin.coroutines.coroutineContext
import kotlin.math.expm1
import kotlin.math.max
import kotlin.math.round

object VoiceEngine {
    private const val DEFAULT_CPU_THREADS = 4
    private val denoiserThreads: Int by lazy {
        // The denoiser was measured on Snapdragon 8 Gen 2 with eight available CPUs.
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL.equals("SM8550", ignoreCase = true) &&
            Runtime.getRuntime().availableProcessors() >= 8) 8 else DEFAULT_CPU_THREADS
    }

    data class Speech(val samples: FloatArray, val sampleRate: Int, val report: JSONObject)
    internal fun durationFrames(predictedFrames: Double, minFrames: Int, maxFrames: Int): Int {
        require(predictedFrames.isFinite() && predictedFrames > 0) { "语音长度预测无效" }
        require(1 <= minFrames && minFrames <= maxFrames && maxFrames <= 750) { "语音包的时长范围无效" }
        return round(predictedFrames).toInt().coerceIn(minFrames, maxFrames)
    }

    suspend fun generate(context: Context, text: String, steps: Int, progress: (String) -> Unit): File {
        val speech = synthesize(context, text, steps, progress)
        coroutineContext.ensureActive()
        return VoiceResults.save(context, speech.samples, speech.sampleRate, speech.report)
    }

    suspend fun synthesize(context: Context, text: String, steps: Int, progress: (String) -> Unit): Speech =
        synthesizePersistent(context, text, steps, progress, null)

    suspend fun synthesizePersistent(context: Context, text: String, steps: Int, progress: (String) -> Unit,
        checkpoint: GenerationCheckpoint?, expectedModel: String = "",
        referencePreset: String = "natural", fixedSeed: Long? = null,
        onPart: suspend (Speech, Int) -> Unit = { _, _ -> }): Speech = withContext(Dispatchers.Default) {
        require(text.length <= 4000) { "文字过长，请分批输入" }
        val normalized = VoiceTokenizer.normalize(text)
        require(normalized.isNotBlank()) { "请输入要合成的日文" }
        progress("正在准备语音…")
        SpeechExecution.mutex.withLock {
            val started = SystemClock.elapsedRealtime()
            // New requests follow desktop's single utterance. Saved plans can still contain multiple parts.
            val initialParts = listOf(normalized)
            val directory = if (expectedModel.isBlank()) ModelPacks.voice(context) else ModelPacks.resolve(context, expectedModel)
            val manifest = File(directory, "manifest.json").readText()
            val signature = GenerationCheckpoint.hash(manifest)
            require(expectedModel.isEmpty() || signature == expectedModel) { "声音包已更换，请恢复原声音包或重新提交" }
            val spec = JSONObject(manifest)
            val index = ModelPacks.references(spec).indexOf(referencePreset)
            require(index >= 0) { "声音包不包含所选参考音" }
            val referenceIndex = index.takeIf { spec.getInt("schema") == 3 }
            val checkpointSignature = if (referencePreset == "natural" && fixedSeed == null) signature
                else GenerationCheckpoint.hash("$signature|$referencePreset|$fixedSeed")
            checkpoint?.open(normalized, steps, checkpointSignature, initialParts)
            val pending = ArrayDeque(checkpoint?.pending() ?: initialParts)
            val parts = ArrayList(checkpoint?.completed() ?: emptyList<Speech>())
            val restoredParts = parts.size
            var firstSegmentMs: Long? = null
            while (pending.isNotEmpty()) {
                coroutineContext.ensureActive()
                val piece = pending.removeFirst()
                val part = synthesizeSegment(context, directory, piece, steps, checkpoint, spec,
                    referenceIndex, fixedSeed?.plus(parts.size)) { message ->
                    progress("第${parts.size + 1}段：$message")
                }
                checkpoint?.complete(part, pending.toList())
                parts.add(part)
                if (firstSegmentMs == null) firstSegmentMs = SystemClock.elapsedRealtime() - started
                onPart(part, parts.lastIndex)
            }
            val rate = parts.first().sampleRate
            val pause = (rate * .12).toInt()
            val size = parts.sumOf { it.samples.size } + pause * (parts.size - 1)
            val combined = FloatArray(size)
            var offset = 0
            for (part in parts) { part.samples.copyInto(combined, offset); offset += part.samples.size + pause }
            val report = JSONObject(parts.first().report.toString()).apply {
                put("text", text); put("normalized_text", normalized); put("segment_count", parts.size)
                put("reference_preset", referencePreset)
                put("audio_seconds", combined.size.toDouble() / rate)
                put("frames", parts.sumOf { it.report.getInt("frames") })
                put("pause_samples", pause * (parts.size - 1))
                put("total_ms", SystemClock.elapsedRealtime() - started)
                put("first_segment_ms", firstSegmentMs ?: 0L); put("restored_segments", restoredParts)
                put("observed_peak_pss_mb", parts.maxOf { it.report.getDouble("observed_peak_pss_mb") })
                if (parts.size > 1) put("segments", JSONArray(parts.map { it.report }))
            }
            progress("生成完成：${combined.size.toDouble() / rate}秒语音，共${parts.size}段；用时 ${(SystemClock.elapsedRealtime() - started) / 1000.0}秒")
            Speech(combined, rate, report)
        }
    }

    private suspend fun synthesizeSegment(context: Context, directory: File, text: String, steps: Int,
        checkpoint: GenerationCheckpoint?, spec: JSONObject, referenceIndex: Int?, fixedSeed: Long?, progress: (String) -> Unit): Speech =
        withContext(Dispatchers.Default) {
            require(steps in listOf(8, 40))
            require(File(directory, "verified.ok").isFile) { "请先导入支持文字输入的语音包" }
            require(spec.getString("kind") == "free_text_tts")
            require(spec.getString("schedule") == "descending_0.999_to_0")
            val started = SystemClock.elapsedRealtime()
            progress("正在处理文字…")
            val tokenizerStart = SystemClock.elapsedRealtime()
            val encoded = VoiceRuntime.tokenizer(directory).encode(text, spec.getInt("max_text_tokens"))
            val tokenizerMs = SystemClock.elapsedRealtime() - tokenizerStart
            coroutineContext.ensureActive()
            val env = OrtEnvironment.getEnvironment()
            var observedPss = Debug.getPss()
            val options = cpuOptions(DEFAULT_CPU_THREADS)
            options.use {
                val index = referenceIndex?.let {
                    OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(it.toLong())), longArrayOf(1))
                }
                try {
                    val reference = if (index == null) emptyMap() else mapOf("reference_index" to index)
                    val frontendStart = SystemClock.elapsedRealtime()
                    progress("正在编码新文字并预测语音长度…")
                    val conditions = VoiceRuntime.borrow(directory, "frontend.onnx", options).use { frontend ->
                        OnnxTensor.createTensor(env, LongBuffer.wrap(encoded.ids), longArrayOf(1, encoded.ids.size.toLong())).use { ids ->
                            frontend.run(reference + ("input_ids" to ids)).use { result ->
                                VoiceConditioning.copy(env, result, spec.getInt("text_kv_count"))
                            }
                        }
                    }
                    conditions.use {
                        val frontendMs = SystemClock.elapsedRealtime() - frontendStart
                        observedPss = max(observedPss, Debug.getPss())
                        coroutineContext.ensureActive()
                        val prediction = expm1(conditions.duration)
                        val frames = durationFrames(prediction, spec.getInt("min_frames"), spec.getInt("max_frames"))
                        val dimension = spec.getInt("latent_dim")
                        require(frames in 1..750 && dimension in 1..128)
                        val shape = longArrayOf(1, frames.toLong(), dimension.toLong())
                        val count = frames * dimension
                        val restored = checkpoint?.loadStep(text, shape, steps)
                        val firstStep = restored?.nextStep ?: 0
                        val seed = restored?.seed ?: fixedSeed ?: System.currentTimeMillis()
                        val random = Random(seed)
                        val x = restored?.latent ?: FloatArray(count) { random.nextGaussian().toFloat() }
                        checkpoint?.saveStep(text, shape, steps, firstStep, seed, x)
                        val scales = spec.getJSONArray("cfg_scales").let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
                        require(scales.size == 2 && spec.getInt("cfg_batch") == 3)
                        val cfgMinTime = spec.getDouble("cfg_min_t")
                        val inputs = (conditions.inputs + reference).toMutableMap()
                        val loadStart = SystemClock.elapsedRealtime()
                        progress("正在加载语音生成模型…")
                        var loadMs: Long
                        var diffusionMs: Long
                        val denoiser = if (denoiserThreads == DEFAULT_CPU_THREADS) {
                            VoiceRuntime.borrow(directory, "denoiser.onnx", options)
                        } else {
                            cpuOptions(denoiserThreads).use { VoiceRuntime.borrow(directory, "denoiser.onnx", it) }
                        }
                        denoiser.use {
                            loadMs = SystemClock.elapsedRealtime() - loadStart
                            val diffusionStart = SystemClock.elapsedRealtime()
                            var step = firstStep
                            while (step < steps) {
                                val guided = EulerSampler.time(step, steps) >= cfgMinTime
                                val batch = if (guided) 3 else 1
                                val latentInput = directFloats(count * batch)
                                val timeInput = directFloats(batch)
                                val velocities = FloatArray(count * batch)
                                val inputShape = longArrayOf(batch.toLong(), frames.toLong(), dimension.toLong())
                                // The CPU reads these direct buffers in place for all steps of this batch size.
                                OnnxTensor.createTensor(env, latentInput, inputShape).use { latent ->
                                    OnnxTensor.createTensor(env, timeInput, longArrayOf(batch.toLong())).use { time ->
                                        inputs["x_t"] = latent
                                        inputs["t"] = time
                                        while (step < steps) {
                                            coroutineContext.ensureActive()
                                            val t = EulerSampler.time(step, steps)
                                            if ((t >= cfgMinTime) != guided) break
                                            progress("正在生成：${step + 1}/$steps")
                                            latentInput.clear()
                                            repeat(batch) { latentInput.put(x); timeInput.put(it, t) }
                                            latentInput.rewind()
                                            denoiser.run(inputs).use { result ->
                                                (result[0] as OnnxTensor).floatBuffer.get(velocities)
                                                EulerSampler.advance(x, velocities, batch, scales, EulerSampler.time(step + 1, steps) - t)
                                            }
                                            step++
                                            checkpoint?.saveStep(text, shape, steps, step, seed, x)
                                            observedPss = max(observedPss, Debug.getPss())
                                        }
                                    }
                                }
                            }
                            diffusionMs = SystemClock.elapsedRealtime() - diffusionStart
                        }
                        coroutineContext.ensureActive()
                        progress("正在解码语音…")
                        val decodeStart = SystemClock.elapsedRealtime()
                        val audio = VoiceRuntime.borrow(directory, "decoder.onnx", options).use { decoder ->
                            OnnxTensor.createTensor(env, FloatBuffer.wrap(x), shape).use { latent ->
                                decoder.run(mapOf("latent" to latent)).use { result ->
                                    val buffer = (result[0] as OnnxTensor).floatBuffer
                                    FloatArray(buffer.remaining()).also { buffer.get(it) }
                                }
                            }
                        }
                        val decodeMs = SystemClock.elapsedRealtime() - decodeStart
                        observedPss = max(observedPss, Debug.getPss())
                        coroutineContext.ensureActive()
                        val rate = spec.getInt("sample_rate")
                        require(audio.size == frames * spec.getInt("hop_length") && audio.all { it.isFinite() }) { "生成结果无效" }
                        val report = JSONObject().apply {
                            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                            put("android", Build.VERSION.RELEASE); put("abi", Build.SUPPORTED_ABIS.first())
                            put("kind", "free_text_tts"); put("text", text); put("normalized_text", encoded.normalized)
                            put("scope", spec.getString("scope")); put("adapter_sha256", spec.getString("adapter_sha256"))
                            put("steps", steps); put("resumed_from_step", firstStep); put("threads", denoiserThreads); put("seed", seed); put("noise_generator", "java.util.Random.nextGaussian")
                            put("text_tokens", encoded.ids.size); put("predicted_frames", prediction); put("frames", frames)
                            put("tokenizer_load_ms", tokenizerMs); put("model_cache_policy", "bounded_stages_no_cpu_arena")
                            put("cpu_arena_enabled", false)
                            put("sample_rate", rate); put("frontend_load_and_run_ms", frontendMs); put("load_ms", loadMs)
                            put("diffusion_ms", diffusionMs); put("decoder_load_and_run_ms", decodeMs)
                            put("audio_seconds", audio.size.toDouble() / rate)
                            put("observed_peak_pss_mb", observedPss / 1024.0)
                            put("total_ms", SystemClock.elapsedRealtime() - started)
                            put("listening_quality_verified", false)
                        }
                        progress("生成完成：${audio.size.toDouble() / rate}秒语音；用时 ${(SystemClock.elapsedRealtime() - started) / 1000.0}秒")
                        Speech(audio, rate, report)
                    }
                } finally { index?.close() }
            }
        }

    private fun directFloats(size: Int): FloatBuffer =
        ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun cpuOptions(threads: Int) = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        setInterOpNumThreads(1)
        setCPUArenaAllocator(false)
        addConfigEntry("session.intra_op.allow_spinning", "0")
    }
}
