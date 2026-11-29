package local.voicechat.android.speech

import org.junit.Assert.*
import org.junit.Test

class SpeechChunksTest {
    @Test fun longTextKeepsEveryCharacterAndPrefersPunctuation() {
        val text = "今日は天気がいいですね。".repeat(30) + "また明日。"
        val parts = SpeechChunks.split(text, 40)
        assertTrue(parts.size > 1)
        assertEquals(text, parts.joinToString(""))
        assertTrue(parts.all { it.codePointCount(0, it.length) <= 40 })
        assertTrue(parts.dropLast(1).all { it.last() == '。' })
    }

    @Test fun emojiBoundariesAndTwoCharacterFallbackStayValid() {
        val text = "🐱".repeat(11)
        val parts = SpeechChunks.split(text, 4)
        assertEquals(text, parts.joinToString(""))
        assertTrue(parts.all { it.length % 2 == 0 })
        assertEquals(listOf("猫", "犬"), SpeechChunks.halve("猫犬"))
    }
}
