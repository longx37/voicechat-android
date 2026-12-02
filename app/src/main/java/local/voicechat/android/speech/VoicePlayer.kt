package local.voicechat.android.speech

import android.media.MediaPlayer
import java.io.File

/** One player for the application, so two screens cannot replay the same completion. */
class VoicePlayer {
    /** Device diagnostics count starts without exposing filenames or dialogue. */
    @Volatile internal var startCount = 0L
        private set
    @Volatile internal var revision = 0L
        private set
    private var player: MediaPlayer? = null
    private val pending = ArrayDeque<File>()
    private var owner: String? = null
    private var temporary: File? = null
    private var manualPlayback = false
    @Synchronized fun play(file: File) {
        stop()
        manualPlayback = true
        try { start(file) } catch (error: Exception) { stop(); throw error }
    }
    @Synchronized fun playPreview(files: List<File>): Boolean {
        if (files.isEmpty()) return false
        stop()
        manualPlayback = true
        pending.addAll(files)
        next()
        return player != null
    }
    @Synchronized fun playAutomatic(file: File) {
        if (manualPlayback) return
        stop()
        start(file)
    }
    @Synchronized fun beginQueue(id: String): Boolean {
        if (manualPlayback) return false
        stop()
        owner = id
        return true
    }
    @Synchronized fun enqueue(id: String, file: File): Boolean {
        if (owner != id) { file.delete(); return false }
        pending.addLast(file)
        if (player == null) next()
        return owner == id
    }
    @Synchronized fun cancelQueue(id: String) { if (owner == id) stop() }
    @Synchronized private fun completed(media: MediaPlayer) {
        if (player === media) {
            media.release(); player = null; temporary?.delete(); temporary = null; next()
        }
    }
    private fun next() {
        if (pending.isEmpty()) { manualPlayback = false; return }
        val file = pending.removeFirst(); temporary = file
        runCatching { start(file) }.onFailure { stop() }
    }
    private fun start(file: File) {
        val created = MediaPlayer()
        try {
            created.setDataSource(file.absolutePath)
            created.setOnCompletionListener(::completed)
            created.prepare(); created.start(); player = created; startCount++
        } catch (error: Exception) { created.release(); throw error }
    }
    @Synchronized fun stop() {
        revision++
        manualPlayback = false
        player?.release(); player = null; owner = null
        temporary?.delete(); temporary = null
        pending.forEach(File::delete); pending.clear()
    }
}
