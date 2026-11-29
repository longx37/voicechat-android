package local.voicechat.android.speech

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VoiceStorageTest {
    private lateinit var context: Application
    @Before fun setup() { context = ApplicationProvider.getApplicationContext() }
    @After fun cleanup() {
        for (name in listOf("voice", "voice-packs", "benchmark", "results", "results-previous")) File(context.filesDir, name).deleteRecursively()
        context.getSharedPreferences("resources", 0).edit().clear().commit()
    }

    @Test fun incompleteNewAudioDoesNotReplaceLastCompleteResult() {
        val report = JSONObject().put("sample_rate", 48000).put("audio_seconds", 4.0/48000)
        val saved = VoiceResults.save(context, floatArrayOf(.1f, .2f, -.1f, 0f), 48000, report)
        val previous = saved.readBytes()
        try { VoiceResults.save(context, floatArrayOf(Float.NaN), 48000, report); fail("Expected invalid audio rejection") }
        catch (_: IllegalArgumentException) { }
        assertArrayEquals(previous, VoiceResults.last(context)!!.readBytes())
        ZipFile(VoiceResults.archive(context)).use { archive ->
            assertNotNull(archive.getEntry("voice.wav"))
            assertNotNull(archive.getEntry("report.json"))
        }
    }

    private fun archive(validHash: Boolean): File {
        val file = File(context.cacheDir, "voice-import-test.zip")
        val payload = byteArrayOf(1, 2, 3)
        val hash = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val names = listOf("frontend.onnx", "denoiser.onnx", "decoder.onnx", "tokenizer.json", "tokenizer-meta.json")
        val files = JSONObject()
        for (name in names) files.put(name, JSONObject().put("bytes", payload.size).put("sha256", if (validHash) hash else "bad"))
        val manifest = JSONObject().put("schema", 2).put("kind", "free_text_tts").put("files", files)
        ZipOutputStream(file.outputStream()).use { zip ->
            for (name in names + "manifest.json") {
                zip.putNextEntry(ZipEntry(name))
                zip.write(if (name == "manifest.json") manifest.toString().toByteArray() else payload)
                zip.closeEntry()
            }
        }
        return file
    }

    @Test fun verifiedVoiceImportKeepsExistingBenchmarkPack() = runBlocking {
        val old = BenchmarkEngine.pack(context).apply { mkdirs() }
        File(old, "manifest.json").writeText("existing benchmark")
        File(old, "verified.ok").writeText("existing marker")
        ModelPacks.import(context, Uri.fromFile(archive(true)))
        assertTrue(ModelPacks.voiceReady(context))
        assertEquals("existing benchmark", File(old, "manifest.json").readText())
        assertEquals("existing marker", File(old, "verified.ok").readText())
    }

    @Test fun failedChecksumKeepsPreviouslyImportedVoicePack() = runBlocking {
        ModelPacks.import(context, Uri.fromFile(archive(true)))
        val previous = File(ModelPacks.voice(context), "manifest.json").readText()
        try { ModelPacks.import(context, Uri.fromFile(archive(false))); fail("Expected checksum rejection") }
        catch (_: IllegalArgumentException) { }
        assertTrue(ModelPacks.voiceReady(context))
        assertEquals(previous, File(ModelPacks.voice(context), "manifest.json").readText())
        assertTrue(context.filesDir.listFiles()!!.none { it.name.startsWith("import-") })
    }
}
