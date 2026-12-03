package local.voicechat.android

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import local.voicechat.android.speech.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.EnumSet
import java.util.Random
import kotlin.math.expm1
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Read-only weights, synthetic inputs, ephemeral profiling files; no owner audio or settings. */
@RunWith(AndroidJUnit4::class)
class SpeechPerformanceProbeTest {
    @Test fun compareActualGraphsWithIdenticalInputs() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(ModelPacks.voiceReady(context))
        assumeTrue(SpeechTasks.get(context).store.unfinished().isEmpty())
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.waitForIdleSync()
        val directory = ModelPacks.voice(context)
        val temporary = File(context.cacheDir, "performance-${java.util.UUID.randomUUID()}").apply { mkdirs() }
        fun thermal() = if (Build.VERSION.SDK_INT >= 29) context.getSystemService(PowerManager::class.java).currentThermalStatus else -1
        fun emit(row: JSONObject) = instrumentation.sendStatus(2, Bundle().apply { putString("performance_probe", row.toString()) })
        fun options(threads: Int = 4) = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads); setInterOpNumThreads(1)
            addConfigEntry("session.intra_op.allow_spinning", "0")
        }
        val env = OrtEnvironment.getEnvironment()
        val spec = JSONObject(File(directory, "manifest.json").readText())
        val selected = InstrumentationRegistry.getArguments().getString("candidates")?.split(",")?.toSet()
        val stages = InstrumentationRegistry.getArguments().getString("stages")?.split(",")?.toSet()
        emit(JSONObject().put("providers", OrtEnvironment.getAvailableProviders().toString()).put("runtime", env.version))
        SpeechExecution.mutex.withLock {
            VoiceRuntime.clearLocked()
            val index = if (spec.getInt("schema") == 3)
                OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(0)), longArrayOf(1)) else null
            val referenceInputs = if (index == null) emptyMap() else mapOf("reference_index" to index)
            try {
                val tokenStart = SystemClock.elapsedRealtime()
                val tokenizer = VoiceTokenizer.load(directory)
                val tokenLoad = SystemClock.elapsedRealtime() - tokenStart
                val encoded = tokenizer.encode("こんにちは。今日はいい天気ですね。", 512)
                val frontendStart = SystemClock.elapsedRealtime()
                val conditions = options().use { configuration ->
                    env.createSession(File(directory, "frontend.onnx").absolutePath, configuration).use { frontend ->
                        OnnxTensor.createTensor(env, LongBuffer.wrap(encoded.ids), longArrayOf(1, encoded.ids.size.toLong())).use { ids ->
                            frontend.run(referenceInputs + ("input_ids" to ids)).use { result ->
                                VoiceConditioning.copy(env, result, spec.getInt("text_kv_count"))
                            }
                        }
                    }
                }
                conditions.use {
                                val frames = expm1(conditions.duration).roundToInt()
                                val dimension = spec.getInt("latent_dim")
                                val shape = longArrayOf(1, frames.toLong(), dimension.toLong())
                                val random = Random(42)
                                val latent = FloatArray(frames * dimension) { (random.nextGaussian() * .1).toFloat() }
                                emit(JSONObject().put("tokenizer_load_ms", tokenLoad).put("frontend_load_and_run_ms", SystemClock.elapsedRealtime() - frontendStart)
                                    .put("frames", frames).put("tokens", encoded.ids.size).put("thermal", thermal()))
                                val references = HashMap<String, FloatArray>()
                                fun measure(label: String, model: String, inputs: Map<String, OnnxTensor>, configure: OrtSession.SessionOptions.() -> Unit) {
                                    if (selected != null && label !in selected) return
                                    if (stages != null && model !in stages) return
                                    val row = JSONObject().put("candidate", label).put("stage", model).put("thermal_start", thermal())
                                    try {
                                        options().use { candidate ->
                                            candidate.configure()
                                            val profilePrefix = File(temporary, "$model-$label").absolutePath
                                            candidate.enableProfiling(profilePrefix)
                                            val began = SystemClock.elapsedRealtime()
                                            env.createSession(File(directory, "$model.onnx").absolutePath, candidate).use { session ->
                                                row.put("load_ms", SystemClock.elapsedRealtime() - began)
                                                var output = FloatArray(0)
                                                val times = ArrayList<Long>()
                                                repeat(4) { index ->
                                                    val start = SystemClock.elapsedRealtime()
                                                    session.run(inputs).use { result ->
                                                        val buffer = (result[0] as OnnxTensor).floatBuffer
                                                        output = FloatArray(buffer.remaining()).also { buffer.get(it) }
                                                    }
                                                    val elapsed = SystemClock.elapsedRealtime() - start
                                                    if (index == 0) row.put("first_run_ms", elapsed) else times.add(elapsed)
                                                }
                                                assertTrue(output.isNotEmpty() && output.all { it.isFinite() })
                                                val reference = references.getOrPut(model) { output }
                                                assertEquals(reference.size, output.size)
                                                var error = 0.0; var power = 0.0
                                                for (i in output.indices) { val delta = (output[i] - reference[i]).toDouble(); error += delta * delta; power += reference[i].toDouble() * reference[i] }
                                                row.put("relative_rms_error", sqrt(error / power.coerceAtLeast(1e-30)))
                                                    .put("warm_ms", JSONArray(times)).put("median_ms", times.sorted()[1]).put("observed_pss_mb", Debug.getPss() / 1024.0)
                                                val profile = File(session.endProfiling())
                                                val events = JSONArray(profile.readText())
                                                val providers = JSONObject()
                                                for (i in 0 until events.length()) {
                                                    val provider = events.getJSONObject(i).optJSONObject("args")?.optString("provider").orEmpty()
                                                    if (provider.isNotEmpty()) providers.put(provider, providers.optInt(provider) + 1)
                                                }
                                                row.put("kernel_events", providers); profile.delete()
                                            }
                                        }
                                    } catch (error: Exception) {
                                        if (label == "cpu4") throw error
                                        row.put("unavailable", error.javaClass.simpleName).put("detail", error.message?.take(300))
                                    }
                                    emit(row.put("thermal_end", thermal()))
                                }
                                val kv = conditions.inputs + referenceInputs
                                val expanded = FloatArray(latent.size * 3).also { values -> repeat(3) { latent.copyInto(values, it * latent.size) } }
                                OnnxTensor.createTensor(env, FloatBuffer.wrap(expanded), shape.clone().apply { this[0] = 3 }).use { x ->
                                    OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(3) { .75f }), longArrayOf(3)).use { t ->
                                        val inputs = kv + mapOf("x_t" to x, "t" to t)
                                        measure("cpu4", "denoiser", inputs) { }
                                        measure("cpu2", "denoiser", inputs) { setIntraOpNumThreads(2) }
                                        measure("cpu8", "denoiser", inputs) { setIntraOpNumThreads(8) }
                                        measure("xnnpack4", "denoiser", inputs) { setIntraOpNumThreads(1); addXnnpack(mapOf("intra_op_num_threads" to "4")) }
                                        measure("nnapi", "denoiser", inputs) {
                                            setSymbolicDimensionValue("batch", 3); setSymbolicDimensionValue("frames", frames.toLong()); setSymbolicDimensionValue("tokens", encoded.ids.size.toLong())
                                            addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED))
                                        }
                                        measure("cpu4_return", "denoiser", inputs) { }
                                        if (selected != null) {
                                            measure("cpu4_noarena", "denoiser", inputs) { setCPUArenaAllocator(false) }
                                            for (threads in listOf(5, 6, 8)) {
                                                measure("cpu${threads}_noarena", "denoiser", inputs) {
                                                    setCPUArenaAllocator(false); setIntraOpNumThreads(threads)
                                                }
                                            }
                                            measure("cpu4_noarena_return", "denoiser", inputs) { setCPUArenaAllocator(false) }
                                            measure("cpu4_nopack", "denoiser", inputs) { addConfigEntry("session.disable_prepacking", "1") }
                                        }
                                    }
                                }
                                OnnxTensor.createTensor(env, FloatBuffer.wrap(latent), shape).use { x ->
                                    val inputs = mapOf("latent" to x)
                                    measure("cpu4", "decoder", inputs) { }
                                    measure("xnnpack4", "decoder", inputs) { setIntraOpNumThreads(1); addXnnpack(mapOf("intra_op_num_threads" to "4")) }
                                    measure("nnapi", "decoder", inputs) { setSymbolicDimensionValue("frames", frames.toLong()); addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED)) }
                                    if (selected != null) {
                                        measure("cpu4_noarena", "decoder", inputs) { setCPUArenaAllocator(false) }
                                        measure("cpu4_nopack", "decoder", inputs) { addConfigEntry("session.disable_prepacking", "1") }
                                    }
                                }
                }
            } finally {
                index?.close()
                VoiceRuntime.clearLocked()
                check(temporary.canonicalFile.parentFile == context.cacheDir.canonicalFile)
                temporary.deleteRecursively()
            }
        }
    }
}
