package local.voicechat.android

import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import local.voicechat.android.speech.ModelPacks
import local.voicechat.android.speech.VoiceEngine
import local.voicechat.android.speech.VoiceResults
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Uses a locally supplied pack; never writes or exports the owner's results. */
@RunWith(AndroidJUnit4::class)
class LocalVoiceDeviceTest {
    @Test fun rendersReferenceComparison() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val incoming = File(context.filesDir, "incoming-voice.zip")
        if (incoming.isFile) {
            ModelPacks.import(context, Uri.fromFile(incoming))
            check(incoming.delete())
        }
        val arguments = InstrumentationRegistry.getArguments()
        val available = ModelPacks.references(context)
        val presets = arguments.getString("presets")?.split(',') ?: available
        assertTrue("Install a pack with the requested references", presets.size > 1 && available.containsAll(presets))
        if (arguments.getString("import_only") == "true") return@runBlocking
        val steps = arguments.getString("steps")?.toInt() ?: 40
        val output = File(context.cacheDir, "reference-audition").apply { mkdirs() }
        val text = "今日は、いい天気ですね。"
        for (preset in presets) {
            val speech = VoiceEngine.synthesizePersistent(context, text, steps, { message ->
                instrumentation.sendStatus(2, Bundle().apply { putString("voice_progress", "$preset: $message") })
            }, null, ModelPacks.selected(context), preset, 42L)
            assertEquals(preset, speech.report.getString("reference_preset"))
            assertEquals(42L, speech.report.getLong("seed"))
            assertTrue(speech.samples.any { kotlin.math.abs(it) > .001f })
            val temporary = File(output, "$preset.tmp")
            VoiceResults.writeWave(temporary, speech.samples, speech.sampleRate)
            check(temporary.renameTo(File(output, "$preset.wav")))
            instrumentation.sendStatus(2, Bundle().apply { putString("audition_ready", preset) })
        }
    }

    @Test fun synthesizesDifferentTextEntirelyOnDevice() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val incoming = File(context.filesDir, "incoming-voice.zip")
        if (incoming.isFile) {
            ModelPacks.import(context, Uri.fromFile(incoming))
            check(incoming.delete())
        }
        assumeTrue("Import a free-text voice pack before running this device test", ModelPacks.voiceReady(context))
        val sentences = listOf("こんにちは。今日はいい天気ですね。", "おやすみなさい。また明日。")
        for ((index, text) in sentences.withIndex()) {
            val speech = VoiceEngine.synthesize(context, text, 8) { message ->
                instrumentation.sendStatus(2, Bundle().apply { putString("voice_progress", message) })
            }
            assertEquals(text, speech.report.getString("text"))
            assertEquals(if (index == 0) 8 else 6, speech.report.getInt("text_tokens"))
            assertEquals(48000, speech.sampleRate)
            assertTrue(speech.samples.isNotEmpty() && speech.samples.all { it.isFinite() })
            assertTrue(speech.samples.any { kotlin.math.abs(it) > .001f })
            assertEquals(speech.report.getInt("frames") * 1920, speech.samples.size)
            instrumentation.sendStatus(2, Bundle().apply { putString("voice_report", speech.report.toString()) })
        }
    }
}
