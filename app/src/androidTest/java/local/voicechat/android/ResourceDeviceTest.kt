package local.voicechat.android

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import local.voicechat.android.chat.CharacterPack
import local.voicechat.android.chat.ChatStore
import local.voicechat.android.speech.ModelPacks
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ResourceDeviceTest {
    private fun role(id: String, stage: String = "opening") = JSONObject().put("id", id).put("name", id)
        .put("kind", "voicechat_character").put("schema", 1).put("stage_label", stage).put("system_prompt", "Generic test character")
    private fun zip(context: ScopedDeviceContext, entries: Map<String, ByteArray>): Uri {
        val file = File(context.cacheDir, "resource.zip")
        ZipOutputStream(file.outputStream()).use { out -> entries.forEach { (name, data) ->
            out.putNextEntry(ZipEntry(name)); out.write(data); out.closeEntry()
        } }
        return Uri.fromFile(file)
    }
    @Test fun legacyCharacterMigrationAndStageChangePreserveSeparateConversations() {
        ScopedDeviceContext(InstrumentationRegistry.getInstrumentation().targetContext).use { context ->
            File(context.filesDir, "character-pack.json").writeText(role("first").toString())
            val db = ChatStore(context)
            try {
                val old = db.add("first", "user", "original conversation")
                db.saveNotes("first", "keep notes")
                CharacterPack.import(context, zip(context, mapOf("character.json" to role("second").toString().toByteArray())))
                db.add("second", "user", "other conversation")
                CharacterPack.activate(context, "first")
                assertEquals("first", CharacterPack.load(context).id)
                assertEquals(2, CharacterPack.catalog(context).size)
                CharacterPack.import(context, zip(context, mapOf("character.json" to role("first", "later").toString().toByteArray())))
                assertEquals(old, db.boundary("first"))
                assertEquals("keep notes", db.memory("first").getString("notes"))
                assertEquals("other conversation", db.messages("second").single().text)
                assertEquals("original conversation", db.messages("first").single().text)
            } finally { db.close() }
        }
    }
    @Test fun multipleVoicePackagesKeepPinnedFilesAndPerCharacterBindings() = runBlocking {
        ScopedDeviceContext(InstrumentationRegistry.getInstrumentation().targetContext).use { context ->
            suspend fun import(value: Byte): String {
                val data = byteArrayOf(value, 2, 3)
                val hash = java.security.MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
                val names = listOf("frontend.onnx", "denoiser.onnx", "decoder.onnx", "tokenizer.json", "tokenizer-meta.json")
                val specs = JSONObject(); names.forEach { specs.put(it, JSONObject().put("bytes", data.size).put("sha256", hash)) }
                val manifest = JSONObject().put("schema", 2).put("kind", "free_text_tts").put("files", specs)
                ModelPacks.import(context, zip(context, names.associateWith { data } + ("manifest.json" to manifest.toString().toByteArray())))
                return ModelPacks.selected(context)
            }
            val first = import(1); ModelPacks.select(context, "first", first)
            val second = import(4); ModelPacks.select(context, "second", second)
            assertNotEquals(first, second)
            ModelPacks.activateCharacter(context, "first")
            assertEquals(first, ModelPacks.selected(context))
            assertEquals(2, ModelPacks.available(context).size)
            assertArrayEquals(byteArrayOf(4, 2, 3), File(ModelPacks.resolve(context, second), "frontend.onnx").readBytes())
            ModelPacks.activateCharacter(context, "unbound")
            assertFalse(ModelPacks.voiceReady(context))
            assertTrue(ModelPacks.resolve(context, first).isDirectory)
        }
    }
}
