package local.voicechat.android

import android.app.Application
import android.app.Instrumentation
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import local.voicechat.android.chat.*
import local.voicechat.android.speech.SpeechTasks
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A local SSE peer pauses between deltas, making previews and cancellation deterministic. */
private class PausedReplyServer : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${server.localPort}"
    val finish = CountDownLatch(1)
    @Volatile private var connection: Socket? = null
    private val worker = Thread {
        runCatching {
            server.accept().use { socket ->
                connection = socket
                val input = socket.getInputStream()
                val header = StringBuilder()
                while (!header.endsWith("\r\n\r\n")) {
                    val value = input.read(); check(value >= 0 && header.length < 16_384)
                    header.append(value.toChar())
                }
                var remaining = Regex("(?im)^Content-Length:\\s*(\\d+)").find(header)?.groupValues?.get(1)?.toInt() ?: 0
                val buffer = ByteArray(8192)
                while (remaining > 0) { val count = input.read(buffer, 0, minOf(buffer.size, remaining)); check(count > 0); remaining -= count }
                val output = socket.getOutputStream()
                output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".toByteArray())
                fun chunk(text: String) {
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    output.write("${bytes.size.toString(16)}\r\n".toByteArray()); output.write(bytes); output.write("\r\n".toByteArray()); output.flush()
                }
                fun event(content: String, complete: Boolean) = "data: " + JSONObject().put("model", "sample").put("choices", JSONArray().put(
                    JSONObject().put("index", 0).put("delta", JSONObject().put("content", content))
                        .put("finish_reason", if (complete) "stop" else JSONObject.NULL))) + "\n\n"
                chunk(event("{\"ja\":\"こんにちは", false))
                check(finish.await(30, TimeUnit.SECONDS))
                chunk(event("。\",\"zh\":\"你好。\"}", true) + "data: [DONE]\n\n")
                output.write("0\r\n\r\n".toByteArray()); output.flush()
            }
        }
    }.apply { isDaemon = true; start() }
    override fun close() { finish.countDown(); connection?.close(); server.close(); worker.join(2000) }
}

@RunWith(AndroidJUnit4::class)
class StreamingChatDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private lateinit var context: ScopedDeviceContext
    private lateinit var tasks: SpeechTasks
    private lateinit var engine: ConversationEngine
    private lateinit var model: ChatViewModel
    private lateinit var server: PausedReplyServer
    private val models = ViewModelStore()
    @Before fun setup() {
        context = ScopedDeviceContext(InstrumentationRegistry.getInstrumentation().targetContext)
        server = PausedReplyServer()
        tasks = SpeechTasks(context, renderer = { _, _, _ -> error("No speech expected") }, launchService = {})
        engine = ConversationEngine(context)
        val app = Instrumentation.newApplication(Application::class.java, context)
        val owner = object : ViewModelStoreOwner { override val viewModelStore = models }
        compose.activityRule.scenario.onActivity { activity ->
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(app, tasks, engine) as T
            }
            model = ViewModelProvider(owner, factory)[ChatViewModel::class.java]
            model.options(false, 8)
            model.saveConfig(ApiConfig(ApiProvider.CUSTOM, server.url, "test-token", "sample"))
            activity.setContent { MaterialTheme { GameChatScreen(model, {}, {}, {}) } }
            model.edit("hello"); model.send()
        }
        compose.waitUntil(15_000) { model.state.value.partialJa == "こんにちは" }
    }
    @After fun cleanup() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { models.clear() }
        if (::server.isInitialized) server.close()
        if (::tasks.isInitialized) tasks.store.close()
        if (::context.isInitialized) context.close()
    }
    @Test fun actualScreenShowsPartialTextBeforeSavingTheCompletedReply() {
        compose.onNodeWithText("こんにちは").assertExists()
        val db = ChatStore(context)
        try {
            assertEquals(Delivery.PENDING, db.messages("default").single().delivery)
            server.finish.countDown()
            compose.waitUntil(15_000) { !model.state.value.busy }
            compose.onNodeWithText("こんにちは。").assertExists()
            compose.onNodeWithText("你好。").assertExists()
            assertEquals(2, db.messages("default").size)
            assertNull(engine.preview.value)
        } finally { db.close() }
    }
    @Test fun cancellingClearsTheVisiblePreviewAndDoesNotSaveAnAssistantMessage() {
        compose.activityRule.scenario.onActivity { model.cancel() }
        compose.waitUntil(10_000) { !model.state.value.busy }
        server.finish.countDown()
        compose.waitForIdle()
        compose.onNodeWithText("こんにちは").assertDoesNotExist()
        val db = ChatStore(context)
        try { assertEquals(Delivery.CANCELLED, db.messages("default").single().delivery) } finally { db.close() }
        assertNull(engine.preview.value)
    }
}
