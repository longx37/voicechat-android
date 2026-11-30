package local.voicechat.android.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.AtomicFile
import java.io.File

object SceneBackground {
    fun file(context: Context) = File(context.filesDir, "scene-background.jpg")
    fun import(context: Context, uri: Uri) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法读取背景图片" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2560) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, options) }
            ?: error("无法读取背景图片")
        val target = AtomicFile(file(context)); val output = target.startWrite()
        try { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)); target.finishWrite(output) }
        catch (error: Throwable) { target.failWrite(output); throw error }
        finally { bitmap.recycle() }
        context.getSharedPreferences("scene-art", 0).edit().putBoolean("custom", true).apply()
    }
}
