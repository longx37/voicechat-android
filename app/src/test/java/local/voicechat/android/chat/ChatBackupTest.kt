package local.voicechat.android.chat

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ChatBackupTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val profile = CharacterPack(JSONObject().put("id", "example").put("stage_label", "opening"))
    private fun <T> store(action: (ChatStore) -> T): T {
        val store = ChatStore(app)
        try { return action(store) } finally { store.close() }
    }
    private fun roundTrip(document: ChatBackup.Document): ChatBackup.Document {
        val output = ByteArrayOutputStream()
        ChatBackup.write(document, output)
        return ChatBackup.read(ByteArrayInputStream(output.toByteArray()))
    }
    private fun reject(action: () -> Unit) {
        try { action(); fail("Expected rejection") } catch (_: IllegalArgumentException) { }
    }
    @After fun clean() {
        app.deleteDatabase("chat.sqlite3")
        ChatBackup.restorePoint(app).delete()
        File(app.filesDir, "test-recording.wav").delete()
    }

    @Test fun roundTripRemapsReferencesPreservesOtherRolesAndKeepsOldAudioFiles() {
        val recording = File(app.filesDir, "test-recording.wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val oldIds = store { db ->
            db.add(profile.id, "assistant", "old boundary")
            db.resetMemory(profile.id)
            val ticket = db.beginTurn(profile.id, "I prefer warm tea", null)
            val memory = JSONObject().put("summary", "Prefers tea").put("source_ids", JSONArray().put(ticket.id))
                .put("facts", JSONArray().put(JSONObject().put("key", "drink").put("value", "tea")
                    .put("source_id", ticket.id).put("quote", "warm tea")))
            val reply = db.completeTurn(profile.id, ticket,
                ChatApi.Result(ChatReply("Hello", "你好", memory, voiceTone = "gentle"), "example"), db.messages(profile.id))
            db.attachAudio(reply, recording.name)
            db.saveNotes(profile.id, "saved notes")
            db.messages(profile.id).map { it.id }
        }
        val document = roundTrip(ChatBackup.snapshot(app, profile))
        val otherId = store { db ->
            db.saveNotes("other", "keep other notes")
            db.saveNotes(profile.id, "before restore")
            db.add(profile.id, "user", "new conversation")
            db.add("other", "user", "keep other conversation")
        }
        ChatBackup.restore(app, profile, document)
        store { db ->
            val rows = db.messages(profile.id)
            assertEquals(3, rows.size)
            assertTrue(rows.first().id > otherId)
            assertTrue(rows.none { it.id in oldIds })
            assertEquals(rows[1].id, rows[2].replyTo)
            assertEquals("gentle", rows[2].voiceTone)
            assertTrue(rows.all { it.audio == null })
            assertEquals(rows[0].id, db.boundary(profile.id))
            assertEquals("saved notes", db.memory(profile.id).getString("notes"))
            assertEquals("Prefers tea", db.memory(profile.id).getString("summary"))
            db.readableDatabase.rawQuery("SELECT source_id FROM facts WHERE character=?", arrayOf(profile.id)).use {
                assertTrue(it.moveToFirst()); assertEquals(rows[1].id, it.getLong(0))
            }
            assertEquals(otherId, db.messages("other").single().id)
            assertEquals("keep other notes", db.memory("other").getString("notes"))
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), recording.readBytes())
        val before = ChatBackup.restorePoint(app).inputStream().use(ChatBackup::read)
        assertEquals(4, before.count)
        assertEquals("before restore", before.json.getJSONObject("memory").getString("notes"))
    }

    @Test fun snapshotIncludesOlderMessagesBeyondScreenHistoryAndExcludesPrivateSettings() {
        app.getSharedPreferences("api-test", 0).edit().putString("key", "private-placeholder").commit()
        store { db -> repeat(305) { db.add(profile.id, "user", "message $it") } }
        val document = roundTrip(ChatBackup.snapshot(app, profile))
        assertEquals(305, document.count)
        assertEquals("message 0", document.json.getJSONArray("messages").getJSONObject(0).getString("text"))
        assertFalse(document.json.toString().contains("private-placeholder"))
        assertFalse(document.json.getJSONArray("messages").getJSONObject(0).has("audio"))
        assertEquals(setOf("kind", "schema", "character", "stage", "created", "messages", "memory", "facts"), document.json.keys().asSequence().toSet())
        app.getSharedPreferences("api-test", 0).edit().clear().commit()
    }

    @Test fun unfinishedReplyRestoresAsManualRetryAndPreservesItsTimestamp() {
        store { it.beginTurn(profile.id, "pending message", null) }
        val document = roundTrip(ChatBackup.snapshot(app, profile))
        val created = document.json.getJSONArray("messages").getJSONObject(0).getLong("created")
        ChatBackup.restore(app, profile, document)
        val message = store { it.messages(profile.id).single() }
        assertEquals(Delivery.FAILED, message.delivery)
        assertTrue(message.deliveryError.contains("手动重试"))
        assertEquals(created, message.created)
        store { assertEquals(message.id, it.beginTurn(profile.id, "", message.id).id) }
    }

    @Test fun invalidRoleStageAndMemoryEvidenceAreRejectedWithoutReplacingData() {
        store { it.add(profile.id, "user", "original") }
        val original = ChatBackup.snapshot(app, profile)
        val wrongRole = roundTrip(original).apply { json.put("character", "different") }
        reject { ChatBackup.restore(app, profile, wrongRole) }
        val wrongStage = roundTrip(original).apply { json.put("stage", "future") }
        reject { ChatBackup.restore(app, profile, wrongStage) }
        val invalid = roundTrip(original)
        invalid.json.put("facts", JSONArray().put(JSONObject().put("key", "drink").put("value", "tea")
            .put("quote", "missing quote").put("source_id", 1).put("created", 1)))
        reject { ChatBackup.restore(app, profile, invalid) }
        assertEquals("original", store { it.messages(profile.id).single().text })
        assertFalse(ChatBackup.restorePoint(app).exists())
    }

    @Test fun additionalArchiveEntryIsRejected() {
        val document = ChatBackup.snapshot(app, profile)
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("chat.json")); zip.write(document.json.toString().toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry("extra.txt")); zip.write(byteArrayOf(1)); zip.closeEntry()
        }
        reject { ChatBackup.read(ByteArrayInputStream(output.toByteArray())) }
    }

    @Test fun failedDatabaseWriteRollsBackReplacementAndLeavesReadableRestorePoint() {
        store { it.add(profile.id, "user", "reject this import") }
        val document = roundTrip(ChatBackup.snapshot(app, profile))
        store { db ->
            db.writableDatabase.delete("messages", "character=?", arrayOf(profile.id))
            db.add(profile.id, "user", "keep original")
            db.saveNotes(profile.id, "keep notes")
            db.writableDatabase.execSQL("CREATE TRIGGER reject_backup BEFORE INSERT ON messages WHEN NEW.text='reject this import' BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        }
        try { ChatBackup.restore(app, profile, document); fail("Expected SQL rejection") }
        catch (_: android.database.sqlite.SQLiteException) { }
        store { db ->
            assertEquals("keep original", db.messages(profile.id).single().text)
            assertEquals("keep notes", db.memory(profile.id).getString("notes"))
        }
        assertEquals("keep original", ChatBackup.restorePoint(app).inputStream().use(ChatBackup::read)
            .json.getJSONArray("messages").getJSONObject(0).getString("text"))
    }
}
