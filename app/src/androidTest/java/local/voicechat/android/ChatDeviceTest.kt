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
