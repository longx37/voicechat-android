package local.voicechat.android

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.FloatBuffer
import java.util.EnumSet
import java.util.Random
import kotlin.math.sqrt

/** Probe the real diffusion graph; never reads or writes the owner's audio files. */
@RunWith(AndroidJUnit4::class)
class HardwareAccelerationProbeTest {
    @Test fun compareNnapiAgainstCpuOnActualDiffusionGraph() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = File(context.filesDir, "voice")
        assumeTrue(File(directory, "verified.ok").isFile)
        val report = JSONObject().put("frames", 99).put("tokens", 8).put("batch", 3)
        val env = OrtEnvironment.getEnvironment()
        val random = Random(42)
        val inputs = HashMap<String, OnnxTensor>()
        fun tensor(name: String, shape: LongArray, fixed: Float? = null) {
            val count = shape.fold(1L, Long::times).toInt()
            val values = FloatArray(count) { fixed ?: (random.nextGaussian() * .1).toFloat() }
            inputs[name] = OnnxTensor.createTensor(env, FloatBuffer.wrap(values), shape)
        }
        try {
            tensor("x_t", longArrayOf(3, 99, 32)); tensor("t", longArrayOf(3), .75f)
            repeat(24) { tensor("text_kv_$it", longArrayOf(1, 8, 20, 64)) }
            fun options() = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4); setInterOpNumThreads(1)
                addConfigEntry("session.intra_op.allow_spinning", "0")
            }
            var reference = FloatArray(0)
            options().use { cpuOptions ->
                val start = SystemClock.elapsedRealtime()
                env.createSession(File(directory, "denoiser.onnx").absolutePath, cpuOptions).use { cpu ->
                    report.put("cpu_load_ms", SystemClock.elapsedRealtime() - start)
                    val began = SystemClock.elapsedRealtime()
                    cpu.run(inputs).use { result ->
                        val buffer = (result[0] as OnnxTensor).floatBuffer
                        reference = FloatArray(buffer.remaining()).also { buffer.get(it) }
                    }
                    report.put("cpu_run_ms", SystemClock.elapsedRealtime() - began)
                }
            }
            try {
                options().use { gpuOptions ->
                    gpuOptions.setSymbolicDimensionValue("batch", 3)
                    gpuOptions.setSymbolicDimensionValue("frames", 99)
                    gpuOptions.setSymbolicDimensionValue("tokens", 8)
                    gpuOptions.addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED))
                    gpuOptions.enableProfiling(File(context.cacheDir, "nnapi-probe").absolutePath)
                    val start = SystemClock.elapsedRealtime()
                    env.createSession(File(directory, "denoiser.onnx").absolutePath, gpuOptions).use { gpu ->
                        report.put("nnapi_load_ms", SystemClock.elapsedRealtime() - start)
                        val began = SystemClock.elapsedRealtime()
                        val actual = gpu.run(inputs).use { result ->
                            val buffer = (result[0] as OnnxTensor).floatBuffer
                            FloatArray(buffer.remaining()).also { buffer.get(it) }
                        }
                        report.put("nnapi_run_ms", SystemClock.elapsedRealtime() - began)
                        assertEquals(reference.size, actual.size)
                        assertTrue(actual.all { it.isFinite() })
                        var error = 0.0; var power = 0.0
                        for (i in actual.indices) { error += (actual[i] - reference[i]).toDouble().let { it*it }; power += reference[i].toDouble().let { it*it } }
                        report.put("relative_rms_error", sqrt(error / power))
                        val profile = File(gpu.endProfiling())
                        val events = JSONArray(profile.readText())
                        var accelerated = 0; var cpu = 0
                        for (i in 0 until events.length()) {
                            val provider = events.getJSONObject(i).optJSONObject("args")?.optString("provider").orEmpty()
                            if (provider.contains("Nnapi", ignoreCase = true)) accelerated++
                            else if (provider == "CPUExecutionProvider") cpu++
                        }
                        report.put("nnapi_kernel_events", accelerated).put("cpu_kernel_events", cpu)
                        profile.delete()
                    }
                }
            } catch (error: Exception) {
                report.put("nnapi_unavailable", error.javaClass.simpleName)
                report.put("detail", error.message?.take(400))
            }
        } finally { inputs.values.forEach { it.close() } }
        instrumentation.sendStatus(2, Bundle().apply { putString("acceleration_probe", report.toString()) })
    }
}
