package local.voicechat.android.chat

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Per-character chat/remembered data only. No API settings, models, pictures or audio payloads. */
object ChatBackup {
    private const val LIMIT = 32 * 1024 * 1024
    data class Document(val json: JSONObject) {
        val count: Int get() = json.getJSONArray("messages").length()
        val created: Long get() = json.getLong("created")
    }
    fun restorePoint(context: Context) = File(context.filesDir, "chat-backups/before-restore.zip")
    private fun rows(db: SQLiteDatabase, sql: String, character: String): JSONArray = db.rawQuery(sql, arrayOf(character)).use { cursor ->
        JSONArray().apply {
            while (cursor.moveToNext()) put(JSONObject().apply {
                for (i in 0 until cursor.columnCount) put(cursor.getColumnName(i), when (cursor.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                    else -> cursor.getString(i)
                })
            })
        }
    }
    fun snapshot(context: Context, profile: CharacterPack): Document {
        val store = ChatStore(context)
        try {
            store.memory(profile.id)
            val db = store.readableDatabase
            db.beginTransaction()
            try {
                val messages = rows(db, "SELECT id,role,text,translation,model,created,delivery,delivery_error,reply_to,voice_tone,awaiting_voice FROM messages WHERE character=? ORDER BY id", profile.id)
                val memory = rows(db, "SELECT summary,summary_ms,notes,boundary FROM memory WHERE character=?", profile.id).getJSONObject(0)
                val facts = rows(db, "SELECT key,value,source_id,quote,created FROM facts WHERE character=?", profile.id)
                return Document(JSONObject().put("kind", "voicechat_chat_backup").put("schema", 1)
                    .put("character", profile.id).put("stage", profile.stage).put("created", System.currentTimeMillis())
                    .put("messages", messages).put("memory", memory).put("facts", facts))
            } finally { db.endTransaction() }
        } finally { store.close() }
    }
    fun write(document: Document, output: OutputStream) {
        val bytes = document.json.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= LIMIT) { "聊天备份超过32MB，无法导出当前格式" }
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("chat.json")); zip.write(bytes); zip.closeEntry()
        }
    }
    fun read(input: InputStream): Document = ZipInputStream(input).use { zip ->
        val entry = requireNotNull(zip.nextEntry) { "备份为空" }
        require(entry.name == "chat.json" && !entry.isDirectory && entry.size <= LIMIT) { "不是支持的聊天备份" }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = zip.read(buffer); if (count < 0) break
            require(output.size() + count <= LIMIT) { "聊天备份过大" }
            output.write(buffer, 0, count)
        }
        require(zip.nextEntry == null) { "备份包含额外或重复文件" }
        Document(JSONObject(output.toByteArray().toString(Charsets.UTF_8))).also(::validate)
    }
    fun matches(document: Document, profile: CharacterPack) {
        validate(document)
        require(document.json.getString("character") == profile.id && document.json.getString("stage") == profile.stage) {
            "备份的角色或阶段不同，请先导入对应阶段的角色设定"
        }
    }
    private fun validate(document: Document) {
        val json = document.json
        require(json.getString("kind") == "voicechat_chat_backup" && json.getInt("schema") == 1) { "不支持的聊天备份版本" }
        require(Regex("[a-zA-Z0-9_-]{1,64}").matches(json.getString("character")))
        require(json.getLong("created") >= 0 && json.getString("stage").length <= 1000)
        val messages = json.getJSONArray("messages")
        require(messages.length() <= 100_000)
        val byId = HashMap<Long, JSONObject>()
        val replies = HashSet<Long>()
        var previousId = 0L
        for (i in 0 until messages.length()) {
            val row = messages.getJSONObject(i); val id = row.getLong("id")
            require(id > previousId && byId.put(id, row) == null) { "备份消息ID无效或顺序不正确" }
            previousId = id
            require(row.getString("role") in setOf("user", "assistant"))
            require(row.getString("text").length <= 100_000 && row.getString("translation").length <= 100_000)
            require(row.getString("model").length <= 1000 && row.getLong("created") >= 0)
            val delivery = Delivery.valueOf(row.getString("delivery"))
            require(row.getString("role") == "user" || delivery == Delivery.SENT)
            require(row.getString("delivery_error").length <= 1000)
        }
        for (row in byId.values) if (!row.isNull("reply_to")) {
            val source = row.getLong("reply_to")
            require(row.getString("role") == "assistant" && source < row.getLong("id") && byId[source]?.getString("role") == "user" && replies.add(source)) { "备份回复引用无效" }
        }
        val memory = json.getJSONObject("memory"); val boundary = memory.getLong("boundary")
        require(memory.getString("summary").length <= 900 && memory.getString("notes").length <= 2000)
        require(memory.getLong("summary_ms") >= 0 && (boundary == 0L || byId.containsKey(boundary)))
        val facts = json.getJSONArray("facts"); require(facts.length() <= 10_000)
        val keys = HashSet<String>()
        for (i in 0 until facts.length()) {
            val fact = facts.getJSONObject(i); val source = fact.getLong("source_id")
            val key = fact.getString("key"); val quote = fact.getString("quote")
            require(Regex("[a-z][a-z0-9_]{0,39}").matches(key) && keys.add(key))
            require(fact.getString("value").length in 1..200 && quote.length in 2..300 && fact.getLong("created") >= 0)
            require(source > boundary && byId[source]?.getString("role") == "user" && byId[source]!!.getString("text").contains(quote)) { "备份记忆缺少有效用户原话" }
        }
    }
    /** Caller must exclude live chat/speech tasks. AUTOINCREMENT prevents old voice jobs attaching to new rows. */
    fun restore(context: Context, profile: CharacterPack, document: Document) {
        matches(document, profile)
        val before = snapshot(context, profile)
        val point = restorePoint(context); point.parentFile!!.mkdirs()
        val atomic = AtomicFile(point); val stream = atomic.startWrite()
        try {
            // Finish the ZIP without closing the AtomicFile stream before its fsync.
            write(before, object : java.io.FilterOutputStream(stream) {
                override fun write(bytes: ByteArray, offset: Int, length: Int) { stream.write(bytes, offset, length) }
                override fun close() { flush() }
            })
            atomic.finishWrite(stream)
        } catch (error: Throwable) { atomic.failWrite(stream); throw error }
        val store = ChatStore(context)
        try {
            val db = store.writableDatabase; val json = document.json
            db.beginTransaction()
            try {
                db.delete("facts", "character=?", arrayOf(profile.id))
                db.delete("memory", "character=?", arrayOf(profile.id))
                db.delete("messages", "character=?", arrayOf(profile.id))
                val mapping = HashMap<Long, Long>(); val messages = json.getJSONArray("messages")
                for (i in 0 until messages.length()) {
                    val row = messages.getJSONObject(i)
                    val state = Delivery.valueOf(row.getString("delivery"))
                    val id = db.insertOrThrow("messages", null, ContentValues().apply {
                        put("character", profile.id); put("role", row.getString("role")); put("text", row.getString("text"))
                        put("translation", row.getString("translation")); put("model", row.getString("model")); put("created", row.getLong("created"))
                        put("delivery", if (state == Delivery.PENDING) Delivery.FAILED.name else state.name)
                        put("delivery_error", if (state == Delivery.PENDING) "备份时回复未完成，可手动重试" else row.getString("delivery_error"))
                        put("voice_tone", ChatVoiceTone.normalize(row.opt("voice_tone")))
                        put("awaiting_voice", if (row.getString("role") == "assistant" && row.optInt("awaiting_voice") == 1) 1 else 0)
                        putNull("audio")
                    })
                    mapping[row.getLong("id")] = id
                }
                for (i in 0 until messages.length()) {
                    val row = messages.getJSONObject(i)
                    if (!row.isNull("reply_to")) db.update("messages", ContentValues().apply { put("reply_to", mapping.getValue(row.getLong("reply_to"))) },
                        "id=?", arrayOf(mapping.getValue(row.getLong("id")).toString()))
                }
                val memory = json.getJSONObject("memory")
                db.insertOrThrow("memory", null, ContentValues().apply {
                    put("character", profile.id); put("summary", memory.getString("summary")); put("summary_ms", memory.getLong("summary_ms"))
                    put("notes", memory.getString("notes")); put("boundary", mapping[memory.getLong("boundary")] ?: 0L)
                })
                val facts = json.getJSONArray("facts")
                for (i in 0 until facts.length()) {
                    val row = facts.getJSONObject(i)
                    db.insertOrThrow("facts", null, ContentValues().apply {
                        put("character", profile.id); put("key", row.getString("key")); put("value", row.getString("value"))
                        put("source_id", mapping.getValue(row.getLong("source_id"))); put("quote", row.getString("quote")); put("created", row.getLong("created"))
                    })
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        } finally { store.close() }
    }
}
