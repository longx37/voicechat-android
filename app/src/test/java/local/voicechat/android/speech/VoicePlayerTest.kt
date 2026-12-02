package local.voicechat.android.speech

import android.app.Application
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VoicePlayerTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val created = ArrayList<MediaPlayer>()
    private val player = VoicePlayer()
    private fun file(name: String) = File(app.cacheDir, name).apply { writeBytes(byteArrayOf(1)) }
    @Before fun setup() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(1000, 0) }
        ShadowMediaPlayer.setCreateListener { media, _ -> created.add(media) }
    }
    @After fun cleanup() { player.stop() }
    @Test fun completedPartsPlayInOrderAndAreDeletedAfterPlayback() {
        val first = file("first.wav"); val second = file("second.wav")
        player.beginQueue("job")
        assertTrue(player.enqueue("job", first)); assertTrue(player.enqueue("job", second))
        assertEquals(1, created.size)
        shadowOf(created[0]).invokeCompletionListener()
        assertFalse(first.exists()); assertTrue(second.exists()); assertEquals(2, created.size)
        assertTrue(created[1].isPlaying)
        shadowOf(created[1]).invokeCompletionListener()
        assertFalse(second.exists()); assertEquals(2, created.size)
    }
    @Test fun manualPlaybackRejectsLatePartsFromTheOldGeneration() {
        player.beginQueue("job"); player.enqueue("job", file("first.wav"))
        val manual = file("manual.wav"); player.play(manual)
        val late = file("late.wav")
        assertFalse(player.enqueue("job", late)); assertFalse(late.exists())
        assertFalse(player.beginQueue("next-job"))
        player.playAutomatic(manual)
        assertEquals(2, created.size); assertTrue(created.last().isPlaying)
        shadowOf(created.last()).invokeCompletionListener()
        assertTrue(player.beginQueue("next-job"))
        player.stop(); assertTrue(manual.exists()); manual.delete()
    }
    @Test fun manualPreviewPlaysCompletedPartsWithoutLettingAutoplayInterrupt() {
        val first = file("preview-first.wav"); val second = file("preview-second.wav")
        assertTrue(player.playPreview(listOf(first, second)))
        assertFalse(player.beginQueue("generating"))
        shadowOf(created[0]).invokeCompletionListener()
        assertFalse(first.exists()); assertTrue(created[1].isPlaying)
        shadowOf(created[1]).invokeCompletionListener()
        assertFalse(second.exists()); assertTrue(player.beginQueue("generating"))
    }
    @Test fun stoppingCleansBothPlayingAndQueuedTemporaryParts() {
        val first = file("first.wav"); val second = file("second.wav")
        player.beginQueue("job"); player.enqueue("job", first); player.enqueue("job", second)
        player.cancelQueue("different"); assertTrue(first.exists())
        player.cancelQueue("job"); assertFalse(first.exists()); assertFalse(second.exists())
    }
}
