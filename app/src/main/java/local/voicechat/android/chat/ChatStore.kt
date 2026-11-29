package local.voicechat.android.chat

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

class ChatStore(context: Context) : SQLiteOpenHelper(context, "chat.sqlite3", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, character TEXT NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL, translation TEXT NOT NULL, audio TEXT, model TEXT NOT NULL, created INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX message_character ON messages(character,id)")
        db.execSQL("CREATE TABLE memory(character TEXT PRIMARY KEY, summary TEXT NOT NULL DEFAULT '', summary_ms INTEGER NOT NULL DEFAULT 0, notes TEXT NOT NULL DEFAULT '', boundary INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE facts(character TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, source_id INTEGER NOT NULL, quote TEXT NOT NULL, created INTEGER NOT NULL, PRIMARY KEY(character,key))")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit
    fun messages(character: String): List<ChatMessage> {
        val rows = ArrayList<ChatMessage>()
        readableDatabase.rawQuery("SELECT id,role,text,translation,audio,model,created FROM (SELECT * FROM messages WHERE character=? ORDER BY id DESC LIMIT 300) ORDER BY id", arrayOf(character)).use {
            while (it.moveToNext()) rows.add(ChatMessage(it.getLong(0), it.getString(1), it.getString(2), it.getString(3),
                if (it.isNull(4)) null else it.getString(4), it.getString(5), it.getLong(6)))
        }
        return rows
    }
    fun add(character: String, role: String, text: String, translation: String = "", model: String = ""): Long =
        writableDatabase.insertOrThrow("messages", null, ContentValues().apply {
            put("character", character); put("role", role); put("text", text); put("translation", translation)
            put("model", model); put("created", System.currentTimeMillis())
        })
    fun attachAudio(id: Long, name: String) { writableDatabase.update("messages", ContentValues().apply { put("audio", name) }, "id=?", arrayOf(id.toString())) }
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
                writableDatabase.insertWithOnConflict("facts", null, ContentValues().apply {
                    put("character", character); put("key", key); put("value", value); put("quote", quote); put("source_id", row.id); put("created", row.created)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            val summary = update.opt("summary") as? String
            val ids = update.optJSONArray("source_ids")
            if (summary != null && summary.length in 1..900 && ids != null && ids.length() > 0) {
                val cited = (0 until ids.length()).map { ids.optLong(it, -1) }
                if (cited.all { id -> available.any { it.id == id } }) writableDatabase.update("memory", ContentValues().apply {
                    put("summary", summary); put("summary_ms", available.filter { it.id in cited }.maxOf { it.created })
                }, "character=?", arrayOf(character))
            }
            writableDatabase.setTransactionSuccessful()
        } finally { writableDatabase.endTransaction() }
    }
}
