package local.voicechat.android.chat

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.Cursor
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

class ChatStore(context: Context) : SQLiteOpenHelper(context, "chat.sqlite3", null, 5) {
    private val messageColumns = "id,role,text,translation,audio,model,created,delivery,delivery_error,reply_to,voice_tone,awaiting_voice"
    internal val stories get() = StoryStore(writableDatabase)
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, character TEXT NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL, translation TEXT NOT NULL, audio TEXT, model TEXT NOT NULL, created INTEGER NOT NULL, delivery TEXT NOT NULL DEFAULT 'SENT', delivery_error TEXT NOT NULL DEFAULT '', attempt TEXT NOT NULL DEFAULT '', reply_to INTEGER, voice_tone TEXT NOT NULL DEFAULT 'natural', awaiting_voice INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX message_character ON messages(character,id)")
        db.execSQL("CREATE UNIQUE INDEX one_reply_per_turn ON messages(reply_to) WHERE reply_to IS NOT NULL")
        db.execSQL("CREATE TABLE memory(character TEXT PRIMARY KEY, summary TEXT NOT NULL DEFAULT '', summary_ms INTEGER NOT NULL DEFAULT 0, notes TEXT NOT NULL DEFAULT '', boundary INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE facts(character TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, source_id INTEGER NOT NULL, quote TEXT NOT NULL, created INTEGER NOT NULL, PRIMARY KEY(character,key))")
        StoryStore.create(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN delivery TEXT NOT NULL DEFAULT 'SENT'")
            db.execSQL("ALTER TABLE messages ADD COLUMN delivery_error TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN attempt TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN reply_to INTEGER")
            db.execSQL("CREATE UNIQUE INDEX one_reply_per_turn ON messages(reply_to) WHERE reply_to IS NOT NULL")
        }
        if (old < 3) StoryStore.create(db)
        if (old < 4) db.execSQL("ALTER TABLE messages ADD COLUMN voice_tone TEXT NOT NULL DEFAULT 'natural'")
        if (old < 5) db.execSQL("ALTER TABLE messages ADD COLUMN awaiting_voice INTEGER NOT NULL DEFAULT 0")
    }
    private fun message(cursor: Cursor) = ChatMessage(cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getString(3),
        if (cursor.isNull(4)) null else cursor.getString(4), cursor.getString(5), cursor.getLong(6),
        Delivery.valueOf(cursor.getString(7)), cursor.getString(8), if (cursor.isNull(9)) null else cursor.getLong(9),
        cursor.getString(10), cursor.getInt(11) != 0)
    fun messages(character: String): List<ChatMessage> {
        val rows = ArrayList<ChatMessage>()
        readableDatabase.rawQuery("SELECT $messageColumns FROM (SELECT * FROM messages WHERE character=? ORDER BY id DESC LIMIT 300) ORDER BY id", arrayOf(character)).use {
            while (it.moveToNext()) rows.add(message(it))
        }
        return rows
    }
    fun replyFor(character: String, id: Long): ChatMessage? = readableDatabase.rawQuery(
        "SELECT $messageColumns FROM messages WHERE reply_to=? AND character=?", arrayOf(id.toString(), character)).use {
        if (it.moveToFirst()) message(it) else null
    }
    fun beginTurn(character: String, text: String, retryId: Long?, storyScope: String? = null,
        letter: java.time.LocalDate? = null, relationship: Boolean = false): TurnTicket {
        writableDatabase.beginTransaction()
        try {
            val attempt = UUID.randomUUID().toString()
            val id: Long
            val content: String
            if (retryId == null) {
                require(text.isNotBlank()) { "请输入消息" }
                id = add(character, "user", text); content = text
                if (storyScope != null) stories.bind(id, storyScope, letter, relationship)
            } else {
                require(retryId > boundary(character)) { "这条消息在记忆清除之前，请作为新消息发送" }
                content = readableDatabase.rawQuery("SELECT text FROM messages WHERE id=? AND character=? AND role='user' AND delivery IN ('FAILED','CANCELLED')", arrayOf(retryId.toString(), character)).use {
                    require(it.moveToFirst()) { "这条消息无法重试或正在回复" }; it.getString(0)
                }
                id = retryId
            }
            writableDatabase.update("messages", ContentValues().apply { put("delivery", "PENDING"); put("delivery_error", ""); put("attempt", attempt) }, "id=?", arrayOf(id.toString()))
            writableDatabase.setTransactionSuccessful()
            return TurnTicket(id, attempt, content)
        } finally { writableDatabase.endTransaction() }
    }
    fun endTurn(ticket: TurnTicket, state: Delivery, error: String = ""): Boolean {
        require(state != Delivery.PENDING)
        return writableDatabase.update("messages", ContentValues().apply { put("delivery", state.name); put("delivery_error", error.take(500)) },
            "id=? AND attempt=? AND delivery='PENDING'", arrayOf(ticket.id.toString(), ticket.attempt)) == 1
    }
    fun completeTurn(character: String, ticket: TurnTicket, result: ChatApi.Result, history: List<ChatMessage>,
        storyScope: String? = null, day: java.time.LocalDate = java.time.LocalDate.now(), awaitVoice: Boolean = false): Long {
        writableDatabase.beginTransaction()
        try {
            check(endTurn(ticket, Delivery.SENT)) { "请求已结束，回复不能重复保存" }
            val id = add(character, "assistant", result.reply.ja, result.reply.zh, result.model)
            writableDatabase.update("messages", ContentValues().apply {
                put("reply_to", ticket.id); put("voice_tone", ChatVoiceTone.normalize(result.reply.voiceTone))
                put("awaiting_voice", if (awaitVoice) 1 else 0)
            }, "id=?", arrayOf(id.toString()))
            updateMemory(character, result.reply.memory, history)
            if (storyScope != null) stories.record(storyScope, ticket, result.reply, history, day)
            writableDatabase.setTransactionSuccessful()
            return id
        } finally { writableDatabase.endTransaction() }
    }
    fun recoverInterruptedTurns() {
        writableDatabase.execSQL("UPDATE messages SET delivery='FAILED',delivery_error='上次回复中断，可手动重试' WHERE delivery='PENDING'")
    }
    fun add(character: String, role: String, text: String, translation: String = "", model: String = ""): Long =
        writableDatabase.insertOrThrow("messages", null, ContentValues().apply {
            put("character", character); put("role", role); put("text", text); put("translation", translation)
            put("model", model); put("created", System.currentTimeMillis())
        })
    fun attachAudio(id: Long, name: String) {
        writableDatabase.update("messages", ContentValues().apply { put("audio", name); put("awaiting_voice", 0) }, "id=?", arrayOf(id.toString()))
    }
    fun detachAudio(path: String) { writableDatabase.execSQL("UPDATE messages SET audio=NULL WHERE audio=?", arrayOf(path)) }
    fun audioReferences(): Map<String, ChatMessage> {
        val rows = HashMap<String, ChatMessage>()
        readableDatabase.rawQuery("SELECT id,role,text,translation,audio,model,created FROM messages WHERE audio IS NOT NULL", null).use {
            while (it.moveToNext()) rows[it.getString(4)] = ChatMessage(it.getLong(0), it.getString(1), it.getString(2),
                it.getString(3), it.getString(4), it.getString(5), it.getLong(6))
        }
        return rows
    }
    private fun ensureMemory(character: String) { writableDatabase.execSQL("INSERT OR IGNORE INTO memory(character) VALUES (?)", arrayOf(character)) }
    fun boundary(character: String): Long {
        ensureMemory(character)
        return readableDatabase.rawQuery("SELECT boundary FROM memory WHERE character=?", arrayOf(character)).use { it.moveToFirst(); it.getLong(0) }
    }
    fun memory(character: String): JSONObject {
        ensureMemory(character)
        val result = readableDatabase.rawQuery("SELECT summary,summary_ms,notes FROM memory WHERE character=?", arrayOf(character)).use {
            it.moveToFirst(); JSONObject().put("summary", it.getString(0)).put("summary_time_epoch_ms", it.getLong(1)).put("notes", it.getString(2))
        }
        val facts = JSONArray()
        readableDatabase.rawQuery("SELECT value,quote,created FROM facts WHERE character=? ORDER BY source_id DESC LIMIT 20", arrayOf(character)).use {
            while (it.moveToNext()) facts.put(JSONObject().put("value", it.getString(0)).put("quote", it.getString(1)).put("time_epoch_ms", it.getLong(2)))
        }
        return result.put("facts", facts)
    }
    fun saveNotes(character: String, notes: String) {
        ensureMemory(character)
        writableDatabase.update("memory", ContentValues().apply { put("notes", notes.take(2000)) }, "character=?", arrayOf(character))
    }
    fun resetMemory(character: String) {
        ensureMemory(character)
        writableDatabase.beginTransaction()
        try {
            val last = messages(character).lastOrNull()?.id ?: 0
            writableDatabase.delete("facts", "character=?", arrayOf(character))
            writableDatabase.update("memory", ContentValues().apply { put("summary", ""); put("summary_ms", 0); put("boundary", last) }, "character=?", arrayOf(character))
            writableDatabase.setTransactionSuccessful()
        } finally { writableDatabase.endTransaction() }
    }
    fun updateMemory(character: String, update: JSONObject?, rows: List<ChatMessage>) {
        if (update == null) return
        val available = rows.filter { it.id > boundary(character) }
        val users = available.filter { it.role == "user" }.associateBy { it.id }
        val facts = update.optJSONArray("facts") ?: JSONArray()
        writableDatabase.beginTransaction()
        try {
            for (i in 0 until minOf(facts.length(), 6)) {
                val fact = facts.optJSONObject(i) ?: continue
                val key = fact.opt("key") as? String ?: continue
                val value = fact.opt("value") as? String ?: continue
                val quote = fact.opt("quote") as? String ?: continue
                val row = users[fact.optLong("source_id", -1)] ?: continue
                if (!Regex("[a-z][a-z0-9_]{0,39}").matches(key) || value.length !in 1..200 || quote.length !in 2..300 || !row.text.contains(quote)) continue
                val newer = readableDatabase.rawQuery("SELECT source_id FROM facts WHERE character=? AND key=?", arrayOf(character, key)).use {
                    it.moveToFirst() && it.getLong(0) > row.id
                }
                if (newer) continue
                writableDatabase.insertWithOnConflict("facts", null, ContentValues().apply {
                    put("character", character); put("key", key); put("value", value); put("quote", quote); put("source_id", row.id); put("created", row.created)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            val summary = update.opt("summary") as? String
            val ids = update.optJSONArray("source_ids")
            if (summary != null && summary.length in 1..900 && ids != null && ids.length() > 0) {
                val cited = (0 until ids.length()).map { ids.optLong(it, -1) }
                if (cited.all { id -> available.any { it.id == id } }) {
                    val timestamp = available.filter { it.id in cited }.maxOf { it.created }
                    writableDatabase.update("memory", ContentValues().apply {
                        put("summary", summary); put("summary_ms", timestamp)
                    }, "character=? AND summary_ms<?", arrayOf(character, timestamp.toString()))
                }
            }
            writableDatabase.setTransactionSuccessful()
        } finally { writableDatabase.endTransaction() }
    }
}
