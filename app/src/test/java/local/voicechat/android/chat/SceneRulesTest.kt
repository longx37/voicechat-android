package local.voicechat.android.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SceneRulesTest {
    @Test fun unknownControlFieldsCannotSelectSpecialClothing() {
        val cue = SceneCue.parse(JSONObject("""{"emotion":"pout","scene":"nude","scene_changed":"true"}"""))
        assertEquals(SceneCue(), cue)
        assertEquals("a", SceneRules.expression(cue.emotion))
    }
    @Test fun recalledOrNegatedScenesDoNotChangeClothes() {
        val swimming = SceneCue("happy", "swimming", true)
        assertNull(SceneRules.currentScene("去年我们去游泳了", swimming))
        assertNull(SceneRules.currentScene("现在我们不去游泳", swimming))
        assertNull(SceneRules.currentScene("现在想起去年去游泳的事", swimming))
        assertNull(SceneRules.currentScene("我们明天打算去游泳", swimming))
        assertEquals("swimming", SceneRules.currentScene("现在我们到了泳池，准备下水游泳", swimming))
        assertNull(SceneRules.currentScene("现在去游泳", swimming.copy(changed = false)))
    }
    @Test fun winterDoesNotPutIndoorDailyConversationInACoat() {
        assertEquals("daily_cool", SceneRules.category("daily", 1))
        assertEquals("coat", SceneRules.category("outdoors", 1))
        assertEquals("sleepwear", SceneRules.category("sleep", 7))
        assertEquals("school_warm", SceneRules.category("school", 7))
    }
    @Test fun automaticOutfitsRotateAcrossMonthBoundaryWithoutSwitchingEditionOfSameStyle() {
        val last = LocalDate.of(2026, 11, 30)
        val next = last.plusDays(1)
        val outfits = listOf("1-a" to "《1》 深色衣服 A", "2-a" to "《2》 深色衣服 A", "2-b" to "浅色衣服")
        val first = SceneRules.dailyOutfit(last, "example:daily_cool", outfits)
        val following = SceneRules.dailyOutfit(next, "example:daily_cool", outfits)
        assertNotEquals(first, following)
        assertTrue(first == "2-b" || following == "2-b")
        assertEquals(following, SceneRules.dailyOutfit(next, "example:daily_cool", outfits.reversed()))
        assertEquals("2-b", SceneRules.dailyOutfit(next, "example:festival", outfits.takeLast(1)))
    }
    @Test fun outfitMenuPreservesTheSelectedVariantAndWorkRequiresAnActualShopShift() {
        val outfits = listOf("a" to "《1》 冬装 A", "b" to "《2》 冬装 B", "c" to "浅色衣服")
        assertEquals(listOf("b" to "冬装", "c" to "浅色衣服"), SceneRules.outfitOptions(outfits, "b"))
        val work = SceneCue.parse(JSONObject("""{"scene":"work","scene_changed":true}"""))
        assertNull(SceneRules.currentScene("今天是圣诞节", work))
        assertNull(SceneRules.currentScene("明天要去店里打工", work))
        assertEquals("work", SceneRules.currentScene("她现在正在店里值班", work))
        assertEquals("work", SceneRules.category("work", 2))
    }
    @Test fun optionalVisualMetadataDoesNotEnterSpokenText() {
        val reply = ChatReply.parse("""{"ja":"こんにちは。","zh":"你好。","visual":{"emotion":"happy","scene":"home","scene_changed":true}}""")
        assertEquals("こんにちは。", reply.ja)
        assertEquals("happy", reply.visual.emotion)
        assertEquals("home", reply.visual.scene)
        assertEquals(SceneCue(), ChatReply.parse("""{"ja":"こんにちは。","zh":"你好。"}""").visual)
    }
    @Test fun wardrobeNeedsAnActualRequestAndAgreementInThisReply() {
        val request = "能换上兔耳睡衣吗？"
        val reply = ChatReply.parse("""{"ja":"うん、着替えてくるね。","zh":"好呀，我这就换。","visual":{"outfit":{"id":"pajamas","agreed":true,"request_quote":"换上兔耳睡衣","consent_quote":"我这就换"}}}""")
        val cue = requireNotNull(reply.visual.outfit)
        assertTrue(WardrobeRules.accepts(cue, request, reply, "daily", "sleepwear", false))
        assertFalse(WardrobeRules.accepts(cue, "这件衣服很可爱", reply, "daily", "sleepwear", false))
        assertFalse(WardrobeRules.accepts(cue, "明天能换上兔耳睡衣吗？", reply, "daily", "sleepwear", false))
        assertFalse(WardrobeRules.accepts(cue, request, reply.copy(zh = "好呀，不过我改天再换。"), "daily", "sleepwear", false))
        assertFalse(WardrobeRules.accepts(cue.copy(consent = "当然可以"), request, reply, "daily", "sleepwear", false))
    }
    @Test fun specialOutfitNeedsPrivacyAndAnExplicitRequestForThatCategory() {
        val cue = WardrobeCue("special", "脱掉衣服", "好呀")
        val reply = ChatReply("いいよ。", "好呀。", null)
        assertFalse(WardrobeRules.accepts(cue, "你愿意脱掉衣服吗？", reply, "daily", "nude", true))
        assertFalse(WardrobeRules.accepts(cue, "现在有人在看，你愿意脱掉衣服吗？", reply, "home", "nude", true))
        assertFalse(WardrobeRules.accepts(cue, "我们现在在房间，你愿意脱掉衣服吗？", reply, "daily", "underwear", true))
        assertTrue(WardrobeRules.accepts(cue, "我们现在在房间，你愿意脱掉衣服吗？", reply, "daily", "nude", true))
    }
}
