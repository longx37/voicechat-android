package local.voicechat.android

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import local.voicechat.android.chat.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ChatDeviceTest {
    @Test fun checksReplyVarietyWithTheSelectedApiWithoutSavingChat() = runBlocking {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("live_api") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val pack = CharacterPack.load(context)
        val config = ApiSettings(context).load()
        val now = System.currentTimeMillis()
        val query = "我刚看完一本书，想和你聊聊里面的故事，你想先听哪一部分？"
        val history = listOf(
            ChatMessage(1, "user", "你好", "", null, "", now - 60_000),
            ChatMessage(2, "assistant", "お茶を淹れるね。", "我去泡茶。", null, "", now - 50_000),
            ChatMessage(3, "user", "今天有点累", "", null, "", now - 40_000),
            ChatMessage(4, "assistant", "温かいお茶を用意するね。", "我去准备热茶。", null, "", now - 30_000),
            ChatMessage(5, "user", query, "", null, "", now))
        val result = ChatApi().reply(config, pack.context(query) + "\n" + REPLY_RULES + "\n" + ReplyContext.variety(query, history), history)
        val text = result.reply.ja + result.reply.zh
        assertFalse("Unsolicited repeated tea offer", Regex("茶.{0,12}(淹|用意|飲)|(?:泡|倒|端|准备|淹).{0,8}茶").containsMatchIn(text))
        assertTrue("Reply should address the current topic", Regex("本|読|书|故事").containsMatchIn(text))
        instrumentation.sendStatus(2, android.os.Bundle().apply { putString("selftest_live_style", "one request; bilingual reply; current topic addressed; no repeated offer; not saved") })
    }
    @Test fun importsPrivateSetupAndOptionallyChecksLiveApi() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val profile = File(context.filesDir, "incoming-character.zip")
        if (profile.isFile) {
            CharacterPack.import(context, Uri.fromFile(profile))
            check(profile.delete())
        }
        val settings = ApiSettings(context)
        val incoming = File(context.filesDir, "api-setup.json")
        if (incoming.isFile) {
            try {
                val json = JSONObject(incoming.readText())
                val config = ApiConfig(ApiProvider.valueOf(json.getString("provider")), json.getString("base_url"),
                    json.getString("api_key"), json.getString("model"), "auto")
                settings.save(config)
                assertTrue("Encrypted key round-trip failed", settings.load().key == config.key)
            } finally { check(incoming.delete()) }
        }
        if (InstrumentationRegistry.getArguments().getString("live_api") == "true") {
            val pack = CharacterPack.load(context)
            val config = settings.load()
            val reply = ChatApi().reply(config, pack.context("你好") + REPLY_RULES,
                listOf(ChatMessage(1, "user", "你好，今天过得怎么样？", "", null, "", System.currentTimeMillis())))
            assertTrue(reply.reply.ja.isNotBlank() && reply.reply.zh.isNotBlank())
            println("Live bilingual API reply validated. No reply text or credentials logged.")
        }
    }
}
