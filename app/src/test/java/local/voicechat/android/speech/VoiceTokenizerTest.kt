package local.voicechat.android.speech

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VoiceTokenizerTest {
    private fun tokenizer(): VoiceTokenizer {
        val vocab = JSONArray().apply {
            for ((text, score) in listOf("<unk>" to 0.0, "<s>" to 0.0, "a" to -1.0, "b" to -1.0,
                "ab" to -3.0, "▁" to -1.0, "<0xC3>" to -4.0, "<0xA9>" to -4.0)) {
                put(JSONArray().put(text).put(score))
            }
        }
        val data = JSONObject().put("normalizer", JSONObject.NULL)
            .put("model", JSONObject().put("type", "Unigram").put("byte_fallback", true).put("unk_id", 0).put("vocab", vocab))
            .put("pre_tokenizer", JSONObject().put("replacement", "▁").put("prepend_scheme", "never"))
            .put("added_tokens", JSONArray().put(JSONObject().put("content", "<s>").put("id", 1)
                .put("single_word", false).put("lstrip", false).put("rstrip", false)))
        return VoiceTokenizer(data, JSONObject().put("bos_id", 1).put("forced", JSONObject()))
    }

    @Test fun choosesHighestScoreAndUsesByteFallback() {
        assertArrayEquals(longArrayOf(1, 2, 3, 5, 6, 7), tokenizer().encode("ab é", 20).ids)
        assertArrayEquals(longArrayOf(1, 2, 1, 3), tokenizer().encode("a<s>b", 20).ids)
    }

    @Test fun refusesToSilentlyTruncateText() {
        try { tokenizer().encode("abab", 3); fail("Expected length validation") }
        catch (expected: IllegalArgumentException) { assertTrue(expected.message!!.contains("短句")) }
    }

    @Test fun normalizesSpeechTextWithoutRewritingDisplayedInput() {
        assertEquals("今日はいい天気!!", VoiceTokenizer.normalize("「（今日は　いい天気！！）」"))
        assertEquals("「こんにちは」「また明日」", VoiceTokenizer.normalize("「こんにちは」「また明日」"))
        assertEquals("……猫……", VoiceTokenizer.normalize("......猫………"))
    }

    @Test fun matchesUpstreamTokenizerOnLocalModelVocabulary() {
        val path = System.getProperty("voice.fixture.dir")
        assumeTrue("Provide -PvoiceFixtureDir pointing to locally generated parity cases", path != null)
        val directory = File(path!!)
        val tokenizer = VoiceTokenizer.load(directory)
        val cases = JSONArray(File(directory, "tokenizer-parity.json").readText())
        assertTrue(cases.length() >= 100)
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val actual = tokenizer.encode(case.getString("input"), 4000)
            val ids = case.getJSONArray("ids")
            assertEquals("Normalization case $index", case.getString("normalized"), actual.normalized)
            assertArrayEquals("Token IDs case $index", LongArray(ids.length()) { ids.getLong(it) }, actual.ids)
        }
    }
}
