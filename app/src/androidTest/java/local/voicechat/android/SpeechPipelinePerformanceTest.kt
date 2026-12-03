package local.voicechat.android

import android.content.Intent
import android.os.Bundle
import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import local.voicechat.android.speech.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Two fixed-seed utterances, before/after builds. Only this fixture's PCM stays on-device. */
@RunWith(AndroidJUnit4::class)
class SpeechPipelinePerformanceTest {
    @Test fun fixedSeedColdAndWarmGeneration() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(ModelPacks.voiceReady(context))
        assumeTrue(SpeechTasks.get(context).store.unfinished().isEmpty())
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.waitForIdleSync()
        val mode = InstrumentationRegistry.getArguments().getString("mode") ?: "compare"
        require(mode in listOf("baseline", "compare"))
        val root = File(context.cacheDir, "pipeline-performance")
        val directory = ModelPacks.voice(context)
        val signature = GenerationCheckpoint.hash(File(directory, "manifest.json").readText())
        val text = "こんにちは。今日はいい天気ですね。"
        val steps = InstrumentationRegistry.getArguments().getString("steps")?.toInt() ?: 8
        val samples = InstrumentationRegistry.getArguments().getString("samples")?.toInt() ?: 2
        require(steps in listOf(8, 40) && samples in 1..2)
        if (mode == "baseline") { check(!root.exists()) { "Remove only the previous sample fixture before recording again" }; check(root.mkdirs()) }
        else require(File(root, "baseline-0.json").isFile) { "Record the baseline build first" }
        SpeechExecution.mutex.withLock { VoiceRuntime.clearLocked() }
        try {
            repeat(samples) { index ->
                val work = File(root, "work-$index")
                val checkpoint = GenerationCheckpoint(work)
                val speech = VoiceEngine.synthesizePersistent(context, text, steps, {}, checkpoint, signature, fixedSeed = 42)
                assertEquals(42L, speech.report.getLong("seed"))
                assertEquals(steps, speech.report.getInt("steps"))
                val bytes = ByteBuffer.allocate(speech.samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                bytes.asFloatBuffer().put(speech.samples)
                val report = speech.report.put("model_signature", signature).put("sample_index", index)
                val sample = File(root, "baseline-$index.f32")
                if (mode == "baseline") {
                    sample.writeBytes(bytes.array()); File(root, "baseline-$index.json").writeText(report.toString())
                } else {
                    val previous = JSONObject(File(root, "baseline-$index.json").readText())
                    assertEquals(previous.getString("model_signature"), signature)
                    assertEquals(previous.getInt("steps"), steps)
                    assertArrayEquals("Fixed-seed audio changed", sample.readBytes(), bytes.array())
                    report.put("baseline_total_ms", previous.getLong("total_ms"))
                        .put("baseline_observed_pss_mb", previous.getDouble("observed_peak_pss_mb"))
                        .put("identical_float_audio", true)
                }
                val summary = JSONObject()
                for (key in listOf("total_ms", "frontend_load_and_run_ms", "diffusion_ms", "load_ms", "decoder_load_and_run_ms", "tokenizer_load_ms", "observed_peak_pss_mb", "baseline_total_ms", "baseline_observed_pss_mb", "identical_float_audio", "frames", "steps", "threads"))
                    if (report.has(key)) summary.put(key, report.get(key))
                summary.put("mode", mode).put("sample_index", index).put("after_generation_pss_mb", Debug.getPss() / 1024.0)
                instrumentation.sendStatus(2, Bundle().apply { putString("pipeline_performance", summary.toString()) })
                work.deleteRecursively()
            }
        } finally {
            SpeechExecution.mutex.withLock { VoiceRuntime.clearLocked() }
            if (mode == "compare") {
                check(root.canonicalFile.parentFile == context.cacheDir.canonicalFile)
                root.deleteRecursively()
            }
        }
    }
}
