package local.voicechat.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.UUID

/** Device fixtures own a separate filesystem, database paths and preference namespace. */
internal class ScopedDeviceContext(private val target: Context) : ContextWrapper(target), AutoCloseable {
    private val prefix = "checks-${UUID.randomUUID()}"
    val root = File(target.cacheDir, prefix).apply { mkdirs() }
    private val preferenceNames = java.util.Collections.synchronizedSet(HashSet<String>())
    override fun getApplicationContext(): Context = this
    override fun getFilesDir() = File(root, "files").apply { mkdirs() }
    override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val qualified = "$prefix-$name"
        preferenceNames.add(qualified)
        return target.getSharedPreferences(qualified, mode)
    }
    override fun getDatabasePath(name: String) = File(File(root, "databases").apply { mkdirs() }, name)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
        openOrCreateDatabase(name, mode, factory, null)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, handler: DatabaseErrorHandler?): SQLiteDatabase =
        SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, handler)
    override fun deleteDatabase(name: String) = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
    override fun close() {
        check(root.canonicalFile.parentFile == target.cacheDir.canonicalFile && root.name == prefix)
        synchronized(preferenceNames) {
            for (name in preferenceNames) {
                target.getSharedPreferences(name, 0).edit().commit()
                check(target.deleteSharedPreferences(name))
            }
        }
        check(root.deleteRecursively())
    }
}
