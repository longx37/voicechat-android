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
import local.voicechat.android.speech.VoiceRequest
import local.voicechat.android.speech.VoiceJobKind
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
    @Test fun autoSpokenReplyStaysHiddenUntilAudioIsReady() = runBlocking {
        val hiddenId = awaitVoice()
        val (screen, _) = screen()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(screen.state.value.messages.none { it.id == hiddenId })
        assertEquals(PendingVoiceReply(hiddenId, "你好"), screen.state.value.pendingVoiceReply)
        assertFalse(screen.state.value.status.contains("1/40"))
        assertTrue(screen.state.value.voiceProgress.contains("1/40"))
        gate.complete(Unit)
        repeat(10) { shadowOf(Looper.getMainLooper()).idle(); kotlinx.coroutines.yield() }
        val reply = screen.state.value.messages.single { it.id == hiddenId }
        assertNotNull(reply.audio)
        assertNull(screen.state.value.pendingVoiceReply)
        assertEquals("", screen.state.value.voiceProgress)
        assertEquals("语音已生成", screen.state.value.status)
    }
    @Test fun stoppingAnAutoSpokenReplyKeepsItsTextHiddenAndAllowsRetry() {
        val hiddenId = awaitVoice()
        val (screen, _) = screen()
        shadowOf(Looper.getMainLooper()).idle()
        screen.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(screen.state.value.messages.none { it.id == hiddenId })
        assertEquals(hiddenId, screen.state.value.voiceRetryId)
    }
    private fun awaitVoice(): Long {
        val db = ChatStore(app)
        val id = try {
            val turn = db.beginTurn("default", "你好", null)
            db.completeTurn("default", turn, ChatApi.Result(ChatReply("おはよう。", "早上好。", null), "example"),
                db.messages("default"), awaitVoice = true)
        } finally { db.close() }
        service.tasks.submit(VoiceRequest("chat:$id", VoiceJobKind.CHAT, "おはよう。", "おはよう。",
            character = "default", messageId = id))
        return id
    }
}
