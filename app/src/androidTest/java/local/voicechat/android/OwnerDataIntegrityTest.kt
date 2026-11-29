package local.voicechat.android

import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/** Owner records stay on-device: only counts and digests are used to verify the upgrade. */
@RunWith(AndroidJUnit4::class)
class OwnerDataIntegrityTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val checkpoint get() = AtomicFile(File(context.cacheDir, "owner-upgrade-integrity.json"))
    private fun snapshot(): JSONObject {
        val db = SQLiteDatabase.openDatabase(context.getDatabasePath("chat.sqlite3").path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            db.rawQuery("SELECT count(*) FROM messages WHERE delivery='PENDING'", null).use {
                it.moveToFirst(); assertEquals("Wait for the live reply before upgrading", 0, it.getInt(0))
            }
            val result = JSONObject()
            val queries = mapOf(
                "messages" to "SELECT id,character,role,text,translation,model,created,delivery,delivery_error,attempt,reply_to FROM messages ORDER BY id",
                "memory" to "SELECT * FROM memory ORDER BY character",
                "facts" to "SELECT * FROM facts ORDER BY character,key")
            for ((name, query) in queries) db.rawQuery(query, null).use { rows ->
                val digest = MessageDigest.getInstance("SHA-256")
                while (rows.moveToNext()) for (column in 0 until rows.columnCount) {
                    digest.update(rows.getType(column).toByte())
                    val value = if (rows.isNull(column)) "null" else rows.getString(column)
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array()); digest.update(bytes)
                }
                result.put(name, JSONObject().put("count", rows.count)
                    .put("sha256", digest.digest().joinToString("") { "%02x".format(it) }))
            }
            return result
        } finally { db.close() }
    }
    @Test fun recordBeforeUpgrade() {
        val before = snapshot()
        val stream = checkpoint.startWrite()
        try { stream.write(before.toString().toByteArray()); checkpoint.finishWrite(stream) }
        catch (error: Throwable) { checkpoint.failWrite(stream); throw error }
    }
    @Test fun verifyAfterUpgradeAndTests() {
        val before = checkpoint.openRead().use { JSONObject(it.bufferedReader().readText()) }
        val after = snapshot()
        for (name in listOf("messages", "memory", "facts")) {
            assertEquals("Owner $name count changed", before.getJSONObject(name).getInt("count"), after.getJSONObject(name).getInt("count"))
            assertEquals("Owner $name data changed", before.getJSONObject(name).getString("sha256"), after.getJSONObject(name).getString("sha256"))
        }
        checkpoint.delete()
    }
}
