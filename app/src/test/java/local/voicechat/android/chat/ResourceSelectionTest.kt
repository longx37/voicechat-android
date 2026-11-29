package local.voicechat.android.chat

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import local.voicechat.android.speech.ModelPacks
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ResourceSelectionTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    @After fun cleanup() {
        listOf("character-packs", "character-pack.json", "character-import.json", "voice", "voice-packs").forEach { File(app.filesDir, it).deleteRecursively() }
        app.getSharedPreferences("resources", 0).edit().clear().commit()
        app.deleteDatabase("chat.sqlite3")
    }
    private fun role(id: String) = JSONObject().put("id", id).put("name", id).put("kind", "voicechat_character")
        .put("schema", 1).put("stage_label", "opening").put("system_prompt", "Generic test character")
    private fun roleArchive(json: JSONObject): Uri {
        val zip = File(app.cacheDir, "character-test.zip")
        ZipOutputStream(zip.outputStream()).use {
            it.putNextEntry(ZipEntry("character.json")); it.write(json.toString().toByteArray()); it.closeEntry()
        }
        return Uri.fromFile(zip)
    }
    @Test fun brokenPackagesAreSkippedAndMissingActiveCharacterNeverSelectsAnotherRole() {
        File(app.filesDir, "character-pack.json").writeText("broken")
        val root = File(app.filesDir, "character-packs").apply { mkdirs() }
        File(root, "broken.json").writeText("{")
        File(root, "other.json").writeText(role("other").toString())
        app.getSharedPreferences("resources", 0).edit().putString("character", "missing").commit()
        assertEquals("default", CharacterPack.load(app).id)
        assertEquals(listOf("other"), CharacterPack.available(app).map { it.id })
        CharacterPack.activate(app, "other")
        assertEquals("other", CharacterPack.load(app).id)
        val badVoice = File(app.filesDir, "voice").apply { mkdirs() }
        File(badVoice, "manifest.json").writeText("broken"); File(badVoice, "verified.ok").writeText("test")
        assertTrue(ModelPacks.available(app).isEmpty())
        ModelPacks.activateCharacter(app, "other", migrate = true)
        assertFalse(ModelPacks.voiceReady(app))
    }
    @Test fun importingAnotherStageResetsOnlyAutomaticMemoryAndRejectsStaleProfile() {
        val opening = role("sample")
        CharacterPack.import(app, roleArchive(opening))
        val db = ChatStore(app)
        try {
            val id = db.add("sample", "user", "opening conversation")
            db.saveNotes("sample", "keep notes")
            val next = role("sample").put("stage_label", "later")
            CharacterPack.import(app, roleArchive(next))
            assertEquals(id, db.boundary("sample"))
            assertEquals("keep notes", db.memory("sample").getString("notes"))
            assertEquals(1, db.messages("sample").size)
            try { CharacterPack.checkStage(app, CharacterPack(opening)); fail("Expected stale stage rejection") }
            catch (_: IllegalArgumentException) { }
            assertEquals("later", CharacterPack.load(app).stage)
            assertFalse(File(app.filesDir, "character-import.json").exists())
        } finally { db.close() }
    }
    @Test fun interruptedStageCommitRecoversBeforeLoadingAndUncommittedJournalKeepsMemory() {
        val original = role("sample")
        CharacterPack.import(app, roleArchive(original))
        val db = ChatStore(app)
        try {
            val id = db.add("sample", "user", "before interruption")
            val bytes = role("sample").put("stage_label", "later").toString().toByteArray()
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val journal = File(app.filesDir, "character-import.json")
            journal.writeText(JSONObject().put("id", "sample").put("sha256", hash).toString())
            CharacterPack.load(app)
            assertEquals(0L, db.boundary("sample"))
            journal.writeText(JSONObject().put("id", "sample").put("sha256", hash).toString())
            File(app.filesDir, "character-packs/sample.json").writeBytes(bytes)
            assertEquals("later", CharacterPack.load(app).stage)
            assertEquals(id, db.boundary("sample"))
            val newer = db.add("sample", "user", "new stage conversation")
            CharacterPack.load(app)
            assertEquals(id, db.boundary("sample"))
            assertTrue(newer > id)
        } finally { db.close() }
    }
    @Test fun importingSecondCharacterPreservesLegacyPackAndSeparateChatMemory() {
        File(app.filesDir, "character-pack.json").writeText(role("first").toString())
        val db = ChatStore(app)
        try {
            db.add("first", "user", "first conversation"); db.saveNotes("first", "first notes")
            db.add("second", "user", "second conversation"); db.saveNotes("second", "second notes")
            val zip = File(app.cacheDir, "character-test.zip")
            ZipOutputStream(zip.outputStream()).use {
                it.putNextEntry(ZipEntry("character.json")); it.write(role("second").toString().toByteArray()); it.closeEntry()
            }
            CharacterPack.import(app, Uri.fromFile(zip))
            assertEquals(setOf("first", "second"), CharacterPack.available(app).map { it.id }.toSet())
            assertEquals("second", CharacterPack.load(app).id)
            CharacterPack.activate(app, "first")
            assertEquals("first", CharacterPack.load(app).id)
            assertEquals("first conversation", db.messages("first").single().text)
            assertEquals("first notes", db.memory("first").getString("notes"))
            assertEquals("second notes", db.memory("second").getString("notes"))
        } finally { db.close() }
    }
    private fun voice(value: Byte): Uri {
        val zip = File(app.cacheDir, "voice-$value.zip")
        val payload = byteArrayOf(value, 2, 3)
        val files = JSONObject()
        val names = listOf("frontend.onnx", "denoiser.onnx", "decoder.onnx", "tokenizer.json", "tokenizer-meta.json")
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        names.forEach { files.put(it, JSONObject().put("bytes", payload.size).put("sha256", hash)) }
        val manifest = JSONObject().put("schema", 2).put("kind", "free_text_tts").put("files", files)
        ZipOutputStream(zip.outputStream()).use { output ->
            for (name in names + "manifest.json") {
                output.putNextEntry(ZipEntry(name)); output.write(if (name == "manifest.json") manifest.toString().toByteArray() else payload); output.closeEntry()
            }
        }
        return Uri.fromFile(zip)
    }
    @Test fun importingSecondVoicePreservesPinnedFirstVoiceAndCharacterBindings() = runBlocking {
        ModelPacks.import(app, voice(1)); val first = ModelPacks.selected(app)
        ModelPacks.select(app, "first", first)
        val firstFile = File(ModelPacks.resolve(app, first), "frontend.onnx")
        val before = firstFile.readBytes()
        ModelPacks.rename(app, first, "Voice A")
        assertEquals("Voice A", ModelPacks.available(app).single().name)
        assertEquals(first, ModelPacks.selected(app))
        ModelPacks.import(app, voice(4)); val second = ModelPacks.selected(app)
        assertNotEquals(first, second)
        assertEquals(2, ModelPacks.available(app).size)
        assertArrayEquals(before, File(ModelPacks.resolve(app, first), "frontend.onnx").readBytes())
        assertEquals("Voice A", ModelPacks.available(app).first { it.id == first }.name)
        ModelPacks.select(app, "second", second)
        ModelPacks.activateCharacter(app, "first")
        assertEquals(first, ModelPacks.selected(app))
        ModelPacks.activateCharacter(app, "second")
        assertEquals(second, ModelPacks.selected(app))
        ModelPacks.activateCharacter(app, "unbound")
        assertFalse(ModelPacks.voiceReady(app))
        assertTrue(ModelPacks.resolve(app, first).isDirectory)
    }
    @Test fun restartingAfterCharacterSelectionDoesNotBindThePreviousCharactersVoice() {
        val legacy = File(app.filesDir, "voice").apply { mkdirs() }
        File(legacy, "manifest.json").writeText("{\"kind\":\"free_text_tts\",\"schema\":2}")
        File(legacy, "verified.ok").writeText("fixture")
        val original = ModelPacks.selected(app)
        ModelPacks.activateCharacter(app, "first", migrate = true)
        assertEquals(original, ModelPacks.selected(app))
        // Replay a process death between committing the new role and selecting its binding.
        app.getSharedPreferences("resources", 0).edit().putString("character", "second").commit()
        ModelPacks.activateCharacter(app, "second", migrate = true)
        assertFalse(ModelPacks.voiceReady(app))
        ModelPacks.activateCharacter(app, "first", migrate = true)
        assertEquals(original, ModelPacks.selected(app))
    }
}
