package local.voicechat.android.speech

import android.media.MediaPlayer
import java.io.File

/** One player for the application, so two screens cannot replay the same completion. */
class VoicePlayer {
    private var player: MediaPlayer? = null
    fun play(file: File) {
        stop()
        val created = MediaPlayer()
        try {
            created.setDataSource(file.absolutePath)
            created.setOnCompletionListener { if (player === it) { it.release(); player = null } }
            created.prepare(); player = created; created.start()
        } catch (error: Exception) { created.release(); throw error }
    }
    fun stop() { player?.release(); player = null }
}
