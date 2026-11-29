package local.voicechat.android.chat

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import local.voicechat.android.speech.VoiceEngine
import local.voicechat.android.FakeSpeechService
import local.voicechat.android.speech.SpeechRenderer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SpeechLifecycleRegressionTest {
    private lateinit var app: Application
    private val owners = ArrayList<ViewModelStore>()
    private lateinit var gate: CompletableDeferred<Unit>
    private val engineMutex = Mutex()
    private var calls = 0
    private var interrupted = false
    private var messageId = 0L
    private lateinit var service: FakeSpeechService

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        gate = CompletableDeferred()
        service = FakeSpeechService(app, render)
        val db = ChatStore(app)
        messageId = db.add("default", "assistant", "こんにちは。", "你好。")
        db.close()
    }
    @After fun cleanup() {
        owners.forEach { it.clear() }
        shadowOf(Looper.getMainLooper()).idle()
        gate.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        service.close()
        app.deleteDatabase("voice-jobs.sqlite3")
        File(app.filesDir, "chat-audio").deleteRecursively()
        File(app.filesDir, "audio-library").deleteRecursively()
    }
    private val render: SpeechRenderer = { _, _, progress ->
        engineMutex.withLock {
            calls++
            progress("正在生成：1/40")
            try { gate.await() } finally { if (!gate.isCompleted) interrupted = true }
            VoiceEngine.Speech(floatArrayOf(.1f, 0f, -.1f, 0f), 48000, JSONObject())
        }
    }
    private fun screen(): Pair<ChatViewModel, ViewModelStore> {
        val store = ViewModelStore().also(owners::add)
        val owner = object : ViewModelStoreOwner { override val viewModelStore = store }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(app, service.tasks) as T
        }
        return ViewModelProvider(owner, factory)[ChatViewModel::class.java] to store
    }
    @Test fun closingChatScreenDoesNotCancelSpeechGeneration() {
        val (screen, owner) = screen()
        screen.speak(messageId)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, calls)
        owner.clear()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Leaving the screen cancelled an active utterance", interrupted)
    }
    @Test fun secondScreenCannotQueueTheSameUtteranceAgain() = runBlocking {
        val (first, _) = screen()
        val (second, _) = screen()
        first.speak(messageId)
        shadowOf(Looper.getMainLooper()).idle()
        second.speak(messageId)
        shadowOf(Looper.getMainLooper()).idle()
        gate.complete(Unit)
        repeat(10) { shadowOf(Looper.getMainLooper()).idle(); kotlinx.coroutines.yield() }
        assertEquals("The same message was synthesized twice", 1, calls)
    }
}
