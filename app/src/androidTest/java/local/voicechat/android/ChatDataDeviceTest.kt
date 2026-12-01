package local.voicechat.android

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import local.voicechat.android.chat.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** All databases and files are isolated under a unique cache directory, never the owner's data. */
@RunWith(AndroidJUnit4::class)
class ChatDataDeviceTest {
    private lateinit var root: File
    private lateinit var isolated: Context
    private val profile = CharacterPack(JSONObject().put("id", "sample").put("stage_label", "opening"))
    @Before fun setup() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        root = File(target.cacheDir, "checks-${UUID.randomUUID()}").apply { mkdirs() }
        isolated = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getDatabasePath(name: String) = File(File(root, "databases").apply { mkdirs() }, name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                openOrCreateDatabase(name, mode, factory, null)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, handler: DatabaseErrorHandler?): SQLiteDatabase =
                SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, handler)
        }
    }
    @After fun cleanup() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.canonicalFile
        check(root.canonicalFile.parentFile == cache && root.name.startsWith("checks-"))
        check(root.deleteRecursively())
    }
    private fun <T> store(action: (ChatStore) -> T): T {
        val db = ChatStore(isolated)
        try { return action(db) } finally { db.close() }
    }
    private fun backup(): ChatBackup.Document {
        val bytes = ByteArrayOutputStream()
        ChatBackup.write(ChatBackup.snapshot(isolated, profile), bytes)
        return ChatBackup.read(ByteArrayInputStream(bytes.toByteArray()))
    }

    @Test fun backupRestoresChatMemoryReferencesAndKeepsOtherRoleAndAudio() {
        val audio = File(isolated.filesDir, "sample.wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        store { db ->
            val ticket = db.beginTurn(profile.id, "I enjoy tea", null)
            val memory = JSONObject().put("facts", JSONArray().put(JSONObject().put("key", "drink")
                .put("value", "tea").put("quote", "enjoy tea").put("source_id", ticket.id)))
            val id = db.completeTurn(profile.id, ticket, ChatApi.Result(ChatReply("Hello", "你好", memory), "example"), db.messages(profile.id))
            db.attachAudio(id, audio.name)
            db.saveNotes(profile.id, "saved notes")
        }
        val document = backup()
        val other = store { db ->
            db.add(profile.id, "user", "newer message")
            db.saveNotes(profile.id, "before restore")
            db.add("other", "user", "keep other role")
        }
        ChatBackup.restore(isolated, profile, document)
        store { db ->
            val rows = db.messages(profile.id)
            assertEquals(2, rows.size)
            assertTrue(rows.first().id > other)
            assertEquals(rows.first().id, rows.last().replyTo)
            assertTrue(rows.all { it.audio == null })
            assertEquals("tea", db.memory(profile.id).getJSONArray("facts").getJSONObject(0).getString("value"))
            assertEquals("saved notes", db.memory(profile.id).getString("notes"))
            assertEquals(other, db.messages("other").single().id)
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), audio.readBytes())
        val before = ChatBackup.restorePoint(isolated).inputStream().use(ChatBackup::read)
        assertEquals(3, before.count)
        assertEquals("before restore", before.json.getJSONObject("memory").getString("notes"))
    }

    @Test fun failedRetryKeepsOneUserTurnAndNeverAutomaticallyCallsNetwork() = runBlocking {
        var calls = 0
        val engine = ConversationEngine(isolated, { _, _, _ ->
            if (++calls == 1) error("simulated network failure")
            ChatApi.Result(ChatReply("Hello", "你好", null), "example")
        }, Dispatchers.Unconfined)
        val config = ApiConfig(ApiProvider.CUSTOM, "https://example.com/v1", "test-token", "example")
        try { engine.send(profile, config, "test message"); fail("Expected simulated failure") }
        catch (_: IllegalStateException) { }
        val failed = store { it.messages(profile.id).single() }
        assertEquals(Delivery.FAILED, failed.delivery)
        assertEquals(1, calls)
        val reply = engine.send(profile, config, "", failed.id)
        assertEquals(reply, engine.send(profile, config, "", failed.id))
        assertEquals(2, calls)
        assertEquals(2, store { it.messages(profile.id).size })
    }

    @Test fun oldDatabaseMigratesWithoutLosingTextAudioOrNotes() {
        val old = SQLiteDatabase.openOrCreateDatabase(isolated.getDatabasePath("chat.sqlite3"), null)
        try {
            old.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, character TEXT NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL, translation TEXT NOT NULL, audio TEXT, model TEXT NOT NULL, created INTEGER NOT NULL)")
            old.execSQL("CREATE TABLE memory(character TEXT PRIMARY KEY, summary TEXT NOT NULL DEFAULT '', summary_ms INTEGER NOT NULL DEFAULT 0, notes TEXT NOT NULL DEFAULT '', boundary INTEGER NOT NULL DEFAULT 0)")
            old.execSQL("CREATE TABLE facts(character TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, source_id INTEGER NOT NULL, quote TEXT NOT NULL, created INTEGER NOT NULL, PRIMARY KEY(character,key))")
            old.execSQL("INSERT INTO messages VALUES(1,'sample','assistant','hello','你好','sample.wav','example',123)")
            old.execSQL("INSERT INTO memory VALUES('sample','summary',123,'notes',0)")
            old.version = 1
        } finally { old.close() }
        store { db ->
            assertEquals(3, db.readableDatabase.version)
            val row = db.messages(profile.id).single()
            assertEquals("hello", row.text)
            assertEquals("sample.wav", row.audio)
            assertEquals(Delivery.SENT, row.delivery)
            assertEquals("notes", db.memory(profile.id).getString("notes"))
        }
    }

    @Test fun databaseFailureRollsBackRestoreAndRetainsRecoveryArchive() {
        store { it.add(profile.id, "user", "reject import") }
        val document = backup()
        store { db ->
            db.writableDatabase.delete("messages", null, null)
            db.add(profile.id, "user", "keep existing")
            db.writableDatabase.execSQL("CREATE TRIGGER reject_backup BEFORE INSERT ON messages WHEN NEW.text='reject import' BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        }
        try { ChatBackup.restore(isolated, profile, document); fail("Expected rejected write") }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertEquals("keep existing", store { it.messages(profile.id).single().text })
        assertEquals(1, ChatBackup.restorePoint(isolated).inputStream().use(ChatBackup::read).count)
    }
}
