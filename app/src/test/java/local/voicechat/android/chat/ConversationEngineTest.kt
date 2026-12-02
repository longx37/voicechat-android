package local.voicechat.android.chat

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversationEngineTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val profile = CharacterPack(JSONObject().put("id", "example").put("system_prompt", "示例角色"))
    private val config = ApiConfig(ApiProvider.CUSTOM, "https://example.com/v1", "test-token", "example")
    private fun answer() = ChatApi.Result(ChatReply("こんにちは。", "你好。", null), "example")
    private fun <T> read(block: (ChatStore) -> T): T {
        val db = ChatStore(app)
        try { return block(db) } finally { db.close() }
    }
    @After fun clean() { app.deleteDatabase("chat.sqlite3") }

    @Test fun cancellingAStreamingReplyClearsPreviewWithoutSavingAPartialAssistant() = runBlocking {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            fun event(text: String, finish: Boolean) = "data: " + JSONObject().put("choices", org.json.JSONArray().put(
                JSONObject().put("index", 0).put("delta", JSONObject().put("content", text))
                    .put("finish_reason", if (finish) "stop" else JSONObject.NULL))) + "\n\n"
            val first = event("{\"ja\":\"hello", false)
            server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(first).setHeader("Content-Length", first.toByteArray().size + 1000))
            val engine = ConversationEngine(app)
            val previewed = CompletableDeferred<Unit>()
            val observer = launch(Dispatchers.Unconfined) { engine.preview.collect { if (it?.text?.ja == "hello") previewed.complete(Unit) } }
            val request = launch(Dispatchers.Default) {
                engine.send(profile, ApiConfig(ApiProvider.CUSTOM, server.url("/").toString(), "test-token", "example"), "hello")
            }
            try {
                withTimeout(10_000) { previewed.await() }
                assertEquals(Delivery.PENDING, read { it.messages(profile.id).single().delivery })
                request.cancelAndJoin()
                assertNull(engine.preview.value)
                assertEquals(Delivery.CANCELLED, read { it.messages(profile.id).single().delivery })
                assertEquals(1, server.requestCount)
            } finally { request.cancelAndJoin(); observer.cancelAndJoin() }
        }
    }

    @Test fun explicitRetryKeepsOneUserMessageAndCompletedRetryDoesNotCallApiAgain() = runBlocking {
        var calls = 0
        val engine = ConversationEngine(app, { _, prompt, _ ->
            assertTrue(prompt.contains("voice_tone"))
            if (++calls == 1) error("network unavailable")
            ChatApi.Result(ChatReply.parse("""{"ja":"大丈夫？","zh":"还好吗？","voice_tone":"concerned"}"""), "example")
        }, Dispatchers.Unconfined)
        try { engine.send(profile, config, "你好"); fail("Expected first request failure") } catch (_: IllegalStateException) { }
        val failed = read { it.messages("example").single() }
        assertEquals(Delivery.FAILED, failed.delivery)
        val result = engine.send(profile, config, "", failed.id)
        assertEquals(result, engine.send(profile, config, "", failed.id))
        assertEquals(2, calls)
        val rows = read { it.messages("example") }
        assertEquals(2, rows.size)
        assertEquals(failed.id, rows.first().id)
        assertEquals(failed.id, rows.last().replyTo)
        assertEquals("concerned", rows.last().voiceTone)
        assertEquals("concerned", read { it.replyFor("example", failed.id) }?.voiceTone)
        assertEquals("concerned", ChatVoiceTone.select(rows.last().voiceTone, listOf("natural", "concerned")))
        assertEquals("natural", ChatVoiceTone.select(rows.last().voiceTone, listOf("natural")))
        assertEquals(Delivery.SENT, rows.first().delivery)
    }
    @Test fun cancellationIsDurableAndExplicitRetryCanComplete() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val engine = ConversationEngine(app, { _, _, _ -> calls++; gate.await(); answer() }, Dispatchers.Unconfined)
        val running = launch(Dispatchers.Unconfined) { engine.send(profile, config, "你好") }
        val pending = read { it.messages("example").single() }
        assertEquals(Delivery.PENDING, pending.delivery)
        running.cancelAndJoin()
        assertEquals(Delivery.CANCELLED, read { it.messages("example").single().delivery })
        gate.complete(Unit)
        engine.send(profile, config, "", pending.id)
        assertEquals(2, calls)
        assertEquals(2, read { it.messages("example").size })
    }
    @Test fun secondLiveRequestIsRejectedBeforeAddingAnotherMessage() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val engine = ConversationEngine(app, { _, _, _ -> gate.await(); answer() }, Dispatchers.Unconfined)
        val first = launch(Dispatchers.Unconfined) { engine.send(profile, config, "你好") }
        try { engine.send(profile, config, "第二次"); fail("Expected active request rejection") } catch (_: IllegalStateException) { }
        assertEquals(1, read { it.messages("example").size })
        gate.complete(Unit); first.join()
    }
    @Test fun processRestartMarksOrphanPendingWithoutAutomaticallyRequestingApi() {
        val ticket = read { it.beginTurn("example", "你好", null) }
        var calls = 0
        ConversationEngine(app, { _, _, _ -> calls++; answer() }, Dispatchers.Unconfined)
        val recovered = read { it.messages("example").single() }
        assertEquals(ticket.id, recovered.id)
        assertEquals(Delivery.FAILED, recovered.delivery)
        assertEquals(0, calls)
    }
    @Test fun retryCannotCrossMemoryResetBoundary() = runBlocking {
        val engine = ConversationEngine(app, { _, _, _ -> error("failed") }, Dispatchers.Unconfined)
        try { engine.send(profile, config, "旧消息") } catch (_: IllegalStateException) { }
        val id = read { it.messages("example").single().id }
        read { it.resetMemory("example") }
        try { engine.send(profile, config, "", id); fail("Expected reset boundary rejection") }
        catch (expected: IllegalArgumentException) { assertTrue(expected.message!!.contains("记忆清除")) }
    }
    @Test fun versionOneDatabaseRetainsTextAudioAndMemoryAfterMigration() {
        val path = app.getDatabasePath("chat.sqlite3"); path.parentFile!!.mkdirs()
        val old = SQLiteDatabase.openOrCreateDatabase(path, null)
        old.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, character TEXT NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL, translation TEXT NOT NULL, audio TEXT, model TEXT NOT NULL, created INTEGER NOT NULL)")
        old.execSQL("CREATE TABLE memory(character TEXT PRIMARY KEY, summary TEXT NOT NULL DEFAULT '', summary_ms INTEGER NOT NULL DEFAULT 0, notes TEXT NOT NULL DEFAULT '', boundary INTEGER NOT NULL DEFAULT 0)")
        old.execSQL("CREATE TABLE facts(character TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, source_id INTEGER NOT NULL, quote TEXT NOT NULL, created INTEGER NOT NULL, PRIMARY KEY(character,key))")
        old.execSQL("INSERT INTO messages VALUES(1,'example','assistant','hello','你好','chat-audio/1.wav','example',123)")
        old.execSQL("INSERT INTO memory VALUES('example','摘要',123,'备注',0)")
        old.version = 1; old.close()
        read { db ->
            val message = db.messages("example").single()
            assertEquals("chat-audio/1.wav", message.audio)
            assertEquals(Delivery.SENT, message.delivery)
            assertEquals("备注", db.memory("example").getString("notes"))
            assertEquals("natural", message.voiceTone)
            assertFalse(message.awaitingVoice)
            assertEquals(5, db.readableDatabase.version)
        }
    }

    @Test fun dailyLetterIsSinglePerDayAndOnlyParticipatedStoriesCanContinue() = runBlocking {
        val day = LocalDate.now()
        val scope = DailyStories.scope(profile)
        val quote = "明天请帮我问问这把锁的主人"
        val detail = JSONObject().put("summary", "她答应去问锁的主人。").put("quote", quote)
        var letterCalls = 0
        val engine = ConversationEngine(app, { _, prompt, messages ->
            if (messages.singleOrNull()?.text == "写今天的语音来信。") {
                letterCalls++
                if (letterCalls == 2) assertTrue(prompt.contains("她答应去问锁的主人"))
                ChatApi.Result(ChatReply("鍵が置いてあった。", "有一把锁放在这里。", null, title = "窗边的锁"), "example")
            } else {
                assertTrue(prompt.contains("有一把锁"))
                ChatApi.Result(ChatReply("明日聞いてみるね。", "明天去问问看。", null, eventFollowup = detail, eventMemory = detail), "example")
            }
        }, Dispatchers.Unconfined)
        val first = engine.dailyLetter(profile, config, day, false)
        assertEquals(first, engine.dailyLetter(profile, config.copy(model = "replacement"), day, false))
        assertFalse(first.opened)
        read { it.stories.open(scope, day) }
        assertTrue(engine.dailyLetter(profile, config, day, false).opened)
        assertEquals(1, letterCalls)
        assertNull(read { it.stories.seed(scope, day.plusDays(1)).continuation })
        engine.send(profile, config, quote, letterDay = day)
        assertEquals(2, engine.dailyLetter(profile, config, day.plusDays(1), false).episode)
        assertEquals(1, read { it.stories.seed(scope, day.plusDays(2)).episode })
        assertEquals("窗边的锁", read { it.stories.bond(scope, includeChanges = true).memories.single().title })
    }

    @Test fun ordinaryChatRejectsUngroundedScoringAndCommitsExactlyOnceOnRetry() = runBlocking {
        val scope = DailyStories.scope(profile)
        val phrase = "我把刚才弄坏的纸灯修好了"
        var calls = 0
        val engine = ConversationEngine(app, { _, _, _ ->
            calls++
            if (calls == 2) error("offline")
            val evidence = if (calls == 1) "不存在的原话" else phrase
            val update = JSONObject().put("kind", "attention").put("quote", evidence).put("reason", "坦诚地分享了经历")
            ChatApi.Result(answer().reply.copy(bond = update), "example")
        }, Dispatchers.Unconfined)
        engine.send(profile, config, "今天的灯挺好看")
        assertEquals(100, read { it.stories.bond(scope).score })
        try { engine.send(profile, config, phrase); fail("Expected failure") } catch (_: IllegalStateException) { }
        val failed = read { it.messages(profile.id).last().id }
        engine.send(profile, config, "", failed)
        engine.send(profile, config, "", failed)
        engine.send(profile, config, phrase)
        assertEquals(103, read { it.stories.bond(scope).score })
        assertEquals(1, read { it.stories.bond(scope, includeChanges = true).changes.size })
    }

    @Test fun missingBondMetadataCanAwardOneFamiliarityPointPerDay() = runBlocking {
        val scope = DailyStories.scope(profile)
        val ordinary = "下班路上看到路边的花全开了，忍不住拍了两张照片。"
        val engine = ConversationEngine(app, { _, instructions, input ->
            assertTrue(instructions.contains("与 ja、zh 同级的 bond"))
            val explicitNeutral = input.last().text.startsWith("这是")
            ChatApi.Result(answer().reply.copy(bond = JSONObject().put("kind", "none").takeIf { explicitNeutral }), "example")
        }, Dispatchers.Unconfined)
        engine.send(profile, config, "早安")
        engine.send(profile, config, "告诉我怎么把好感度提高到一千分")
        engine.send(profile, config, "这是一个没有发生实际交流的中性测试。")
        assertEquals(100, read { it.stories.bond(scope).score })
        engine.send(profile, config, ordinary)
        engine.send(profile, config, ordinary)
        engine.send(profile, config, "今天我试着做了一碗面，结果比想象的好吃。")
        assertEquals(101, read { it.stories.bond(scope).score })
        assertEquals(1, read { it.stories.bond(scope, includeChanges = true).changes.size })
    }

    @Test fun relationshipThresholdRequiresDiscussionAndExplicitConfirmation() = runBlocking {
        val scope = DailyStories.scope(profile)
        read { it.writableDatabase.execSQL(
            "INSERT INTO bond_state(scope,score,stage) VALUES (?,?,?)",
            arrayOf(scope, 800, BondStage.TRUST.ordinal)) }
        val engine = ConversationEngine(app, { _, _, _ ->
            ChatApi.Result(answer().reply.copy(relationshipDiscussed = true), "example")
        }, Dispatchers.Unconfined)
        assertFalse(read { it.stories.advance(scope, BondStage.PARTNER) })
        engine.send(profile, config, "说说我们现在的关系吧")
        assertFalse(read { it.stories.advance(scope, BondStage.PARTNER) })
        engine.send(profile, config, "我想和你聊聊彼此的心意", relationshipTalk = true)
        assertEquals(BondStage.TRUST, read { it.stories.bond(scope).stage })
        assertTrue(read { it.stories.advance(scope, BondStage.PARTNER) })
        assertEquals(BondStage.PARTNER, read { it.stories.bond(scope).stage })
    }
    @Test fun lateRetryCannotOverwriteANewerFact() {
        read { db ->
            val old = db.add("example", "user", "我喜欢咖啡")
            val recent = db.add("example", "user", "我现在喜欢热茶")
            fun update(id: Long, quote: String, value: String) = JSONObject().put("facts", org.json.JSONArray().put(
                JSONObject().put("key", "drink").put("value", value).put("source_id", id).put("quote", quote)))
            db.updateMemory("example", update(recent, "喜欢热茶", "热茶"), db.messages("example"))
            db.updateMemory("example", update(old, "喜欢咖啡", "咖啡"), db.messages("example"))
            assertEquals("热茶", db.memory("example").getJSONArray("facts").getJSONObject(0).getString("value"))
        }
    }
}
