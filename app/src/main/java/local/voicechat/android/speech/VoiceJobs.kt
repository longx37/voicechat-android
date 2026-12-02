package local.voicechat.android.speech

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

enum class VoiceJobStatus { QUEUED, RUNNING, READY, FAILED, CANCELLED, DELETED }
enum class VoiceJobKind { CHAT, TEXT, BENCHMARK }
enum class SpeechBackend(val label: String) { CPU("CPU · 稳定") }

data class VoiceRequest(val key: String, val kind: VoiceJobKind, val text: String, val spoken: String,
    val steps: Int = 40, val character: String = "", val messageId: Long? = null,
    val backend: SpeechBackend = SpeechBackend.CPU, val autoplay: Boolean = true, val modelSignature: String = "",
    val referencePreset: String = "natural", val seed: Long? = null)

data class VoiceJob(val id: String, val request: VoiceRequest, val status: VoiceJobStatus,
    val progress: String, val output: String?, val created: Long, val updated: Long, val attempts: Int, val error: String)

/** A partial unique index deduplicates requests across screens and service starts. */
class VoiceJobs(context: Context) : SQLiteOpenHelper(context, "voice-jobs.sqlite3", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE jobs(id TEXT PRIMARY KEY,dedup_key TEXT NOT NULL,kind TEXT NOT NULL,
            text TEXT NOT NULL,spoken TEXT NOT NULL,steps INTEGER NOT NULL,character TEXT NOT NULL,
            message_id INTEGER,backend TEXT NOT NULL,autoplay INTEGER NOT NULL,status TEXT NOT NULL,
            progress TEXT NOT NULL,output TEXT,created INTEGER NOT NULL,updated INTEGER NOT NULL,
            attempts INTEGER NOT NULL DEFAULT 0,error TEXT NOT NULL DEFAULT '',model_signature TEXT NOT NULL DEFAULT '',
            reference_preset TEXT NOT NULL DEFAULT 'natural',seed INTEGER)""")
        db.execSQL("CREATE UNIQUE INDEX active_voice_key ON jobs(dedup_key) WHERE status IN ('QUEUED','RUNNING')")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE jobs ADD COLUMN model_signature TEXT NOT NULL DEFAULT ''")
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE jobs ADD COLUMN reference_preset TEXT NOT NULL DEFAULT 'natural'")
            db.execSQL("ALTER TABLE jobs ADD COLUMN seed INTEGER")
        }
    }

    private fun row(cursor: Cursor): VoiceJob {
        fun string(name: String) = cursor.getString(cursor.getColumnIndexOrThrow(name))
        fun number(name: String) = cursor.getLong(cursor.getColumnIndexOrThrow(name))
        val message = cursor.getColumnIndexOrThrow("message_id")
        val seed = cursor.getColumnIndexOrThrow("seed")
        val request = VoiceRequest(string("dedup_key"), VoiceJobKind.valueOf(string("kind")), string("text"), string("spoken"),
            number("steps").toInt(), string("character"), if (cursor.isNull(message)) null else cursor.getLong(message),
            SpeechBackend.valueOf(string("backend")), number("autoplay") != 0L, string("model_signature"),
            string("reference_preset"), if (cursor.isNull(seed)) null else cursor.getLong(seed))
        return VoiceJob(string("id"), request, VoiceJobStatus.valueOf(string("status")), string("progress"), string("output"),
            number("created"), number("updated"), number("attempts").toInt(), string("error"))
    }
    fun get(id: String): VoiceJob? = readableDatabase.rawQuery("SELECT * FROM jobs WHERE id=?", arrayOf(id)).use {
        if (it.moveToFirst()) row(it) else null
    }
    fun all(): List<VoiceJob> = readableDatabase.rawQuery("SELECT * FROM jobs ORDER BY created DESC", null).use {
        buildList { while (it.moveToNext()) add(row(it)) }
    }
    fun unfinished(): List<VoiceJob> = readableDatabase.rawQuery(
        "SELECT * FROM jobs WHERE status IN ('QUEUED','RUNNING') ORDER BY created,id", null).use {
        buildList { while (it.moveToNext()) add(row(it)) }
    }
    @Synchronized fun enqueue(request: VoiceRequest, reuseReady: Boolean, fileExists: (String) -> Boolean): VoiceJob {
        require(request.steps in listOf(8, 40) && request.spoken.isNotBlank() && request.spoken.length <= 4000)
        writableDatabase.beginTransaction()
        try {
            val active = readableDatabase.rawQuery("SELECT * FROM jobs WHERE dedup_key=? AND status IN ('QUEUED','RUNNING') LIMIT 1", arrayOf(request.key)).use {
                if (it.moveToFirst()) row(it) else null
            }
            if (active != null) { writableDatabase.setTransactionSuccessful(); return active }
            if (reuseReady) {
                val ready = readableDatabase.rawQuery("SELECT * FROM jobs WHERE dedup_key=? AND status='READY' ORDER BY created DESC", arrayOf(request.key)).use {
                    var found: VoiceJob? = null
                    while (it.moveToNext() && found == null) row(it).let { job -> if (job.output?.let(fileExists) == true) found = job }
                    found
                }
                if (ready != null) { writableDatabase.setTransactionSuccessful(); return ready }
            }
            val now = System.currentTimeMillis()
            val id = UUID.randomUUID().toString()
            writableDatabase.insertOrThrow("jobs", null, ContentValues().apply {
                put("id", id); put("dedup_key", request.key); put("kind", request.kind.name); put("text", request.text)
                put("spoken", request.spoken); put("steps", request.steps); put("character", request.character)
                if (request.messageId != null) put("message_id", request.messageId) else putNull("message_id")
                put("backend", request.backend.name); put("autoplay", if (request.autoplay) 1 else 0)
                put("model_signature", request.modelSignature)
                put("reference_preset", request.referencePreset); put("seed", request.seed)
                put("status", VoiceJobStatus.QUEUED.name); put("progress", "等待生成"); put("created", now); put("updated", now)
            })
            writableDatabase.setTransactionSuccessful()
            return get(id)!!
        } finally { writableDatabase.endTransaction() }
    }
    fun start(id: String): Boolean = writableDatabase.compileStatement(
        "UPDATE jobs SET status='RUNNING',attempts=attempts+1,updated=? WHERE id=? AND status IN ('QUEUED','RUNNING')").use {
        it.bindLong(1, System.currentTimeMillis()); it.bindString(2, id); it.executeUpdateDelete() == 1
    }
    @Synchronized fun retry(id: String) {
        val job = requireNotNull(get(id))
        require(job.status in setOf(VoiceJobStatus.FAILED, VoiceJobStatus.CANCELLED))
        require(unfinished().none { it.request.key == job.request.key }) { "这条语音已在生成队列中" }
        status(id, VoiceJobStatus.QUEUED, "等待继续生成")
    }
    fun progress(id: String, message: String) {
        writableDatabase.execSQL("UPDATE jobs SET progress=?,updated=? WHERE id=? AND status='RUNNING'", arrayOf(message, System.currentTimeMillis(), id))
    }
    fun status(id: String, state: VoiceJobStatus, progress: String, output: String? = null, error: String = ""): Boolean {
        val expected = when (state) {
            VoiceJobStatus.READY, VoiceJobStatus.FAILED -> " AND status='RUNNING'"
            VoiceJobStatus.QUEUED -> " AND status IN ('RUNNING','FAILED','CANCELLED')"
            else -> throw IllegalArgumentException("不允许的任务状态转换")
        }
        return writableDatabase.update("jobs", ContentValues().apply {
            put("status", state.name); put("progress", progress); put("updated", System.currentTimeMillis()); put("error", error)
            if (output != null) put("output", output)
        }, "id=?$expected", arrayOf(id)) == 1
    }
    fun cancelAll() { writableDatabase.execSQL("UPDATE jobs SET status='CANCELLED',progress='已停止，进度保留',updated=? WHERE status IN ('QUEUED','RUNNING')", arrayOf(System.currentTimeMillis())) }
    fun detach(path: String) { writableDatabase.execSQL("UPDATE jobs SET output=NULL,status='DELETED',progress='语音文件已删除',updated=? WHERE output=?", arrayOf(System.currentTimeMillis(), path)) }
    fun remove(id: String) { writableDatabase.delete("jobs", "id=? AND status NOT IN ('QUEUED','RUNNING')", arrayOf(id)) }
}
