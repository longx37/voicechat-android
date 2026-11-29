package local.voicechat.android.chat

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ChatCoreTest {
    private fun row(id: Long, role: String, text: String, time: Long) = ChatMessage(id, role, text, "", null, "", time)

    @Test fun timeBoundaryStaysOnSecondTurnOfNewSession() {
        val rows = listOf(row(1, "user", "我在吃早餐", 1_000), row(2, "assistant", "はい。", 2_000),
            row(3, "user", "中午好", 8_000_000), row(4, "assistant", "こんにちは。", 8_001_000), row(5, "user", "吃什么呢", 8_002_000))
        val timed = ConversationClock.prepare(rows, 8_002_000, ZoneId.of("UTC"))
        assertEquals(listOf(3L, 4L, 5L), timed.messages.map { it.id })
        val resumed = ConversationClock.prepare(rows.dropLast(1) + row(5, "user", "继续上次的话题", 8_002_000), 8_002_000, ZoneId.of("UTC"))
        assertEquals(1L, resumed.messages.first().id)
    }

    @Test fun memoryRequiresQuotedUserSourceAndResetCreatesBoundary() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = ChatStore(app)
        try {
            val id = store.add("example", "user", "我喜欢热茶")
            val update = JSONObject().put("facts", JSONArray()
                .put(JSONObject().put("key", "tea").put("value", "喜欢热茶").put("source_id", id).put("quote", "喜欢热茶"))
                .put(JSONObject().put("key", "invented").put("value", "喜欢咖啡").put("source_id", id).put("quote", "喜欢咖啡")))
            store.updateMemory("example", update, store.messages("example"))
            assertEquals(1, store.memory("example").getJSONArray("facts").length())
            store.resetMemory("example")
            store.updateMemory("example", update, store.messages("example"))
            assertEquals(0, store.memory("example").getJSONArray("facts").length())
            assertEquals(id, store.boundary("example"))
            assertEquals(1, store.messages("example").size)
        } finally { store.close() }
    }

    @Test fun chatStreamIgnoresThinkingAndSendsReasoningControl() = runBlocking {
        MockWebServer().use { server ->
            val content = JSONObject().put("ja", "こんにちは。").put("zh", "你好。").toString()
            val delta = JSONObject().put("model", "example-model").put("choices", JSONArray().put(JSONObject()
                .put("index", 0).put("delta", JSONObject().put("reasoning_content", "hidden reasoning").put("content", content)).put("finish_reason", "stop")))
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: $delta\n\ndata: [DONE]\n\n"))
            val config = ApiConfig(ApiProvider.DEEPSEEK, server.url("/").toString(), "test-token", "deepseek-v4-pro", "low")
            val result = ChatApi().reply(config, REPLY_RULES, listOf(row(1, "user", "你好", 1000)))
            assertEquals("こんにちは。", result.reply.ja)
            val request = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("low", request.getString("reasoning_effort"))
            assertEquals("enabled", request.getJSONObject("thinking").getString("type"))
        }
    }

    @Test fun interruptedStreamDoesNotBecomeCompletedReply() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"))
            try { ChatApi().reply(ApiConfig(ApiProvider.CUSTOM, server.url("/").toString(), "test-token", "example"), REPLY_RULES, emptyList()); fail("Expected incomplete response rejection") }
            catch (expected: IllegalArgumentException) { assertTrue(expected.message!!.contains("提前结束")) }
        }
    }

    @Test fun bilingualPreviewIsEmittedBeforeTheFinalReply() = runBlocking {
        MockWebServer().use { server ->
            fun event(content: String, finish: Boolean = false) = "data: " + JSONObject().put("choices", JSONArray().put(
                JSONObject().put("index", 0).put("delta", JSONObject().put("content", content))
                    .put("finish_reason", if (finish) "stop" else JSONObject.NULL))) + "\n\n"
            val stream = event("{\"ja\":\"hel") + event("lo\",\"zh\":\"你好\"}", true) + "data: [DONE]\n\n"
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(stream))
            val previews = ArrayList<ReplyPreview>()
            val config = ApiConfig(ApiProvider.CUSTOM, server.url("/").toString(), "test-token", "example")
            val result = ChatApi(onPreview = previews::add).reply(config, REPLY_RULES, emptyList())
            assertEquals("hel", previews.first().ja)
            assertEquals("hello", result.reply.ja)
            assertEquals("你好", previews.last().zh)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun pronunciationOnlyChangesSpeechCopyAndFiltersFutureScenes() {
        val pack = CharacterPack(JSONObject().put("id", "example").put("stage_label", "相识阶段").put("system_prompt", "当前设定")
            .put("speech_readings", JSONArray().put(JSONObject().put("pattern", "花子").put("reading", "はなこ")))
            .put("allowed_scene_ids", JSONArray().put("opening")).put("scenes", JSONArray()
                .put(JSONObject().put("id", "later").put("summary", "future secret").put("tokens", JSONArray().put("后来").put("结婚")))))
        val displayed = "花子さん、こんにちは。"
        assertEquals("はなこさん、こんにちは。", pack.speechText(displayed))
        assertEquals("花子さん、こんにちは。", displayed)
        assertFalse(pack.context("后来结婚了吗").contains("future secret"))
    }
}
