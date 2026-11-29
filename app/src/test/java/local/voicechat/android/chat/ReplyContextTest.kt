package local.voicechat.android.chat

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReplyContextTest {
    private fun row(id: Long, role: String, text: String) = ChatMessage(id, role, text, "", null, "example", id)
    @Test fun repeatedTeaOffersAreDiscouragedUntilTheUserAsksForTea() {
        val history = listOf(row(1, "assistant", "お茶を淹れるね。"), row(2, "assistant", "温かいお茶はどう？"))
        assertTrue(ReplyContext.variety("工作有点烦", history).contains("\"repeated_tea_action\":true"))
        assertTrue(ReplyContext.variety("想喝茶", history).contains("\"repeated_tea_action\":false"))
        assertTrue(ReplyContext.variety("some tea please", history).contains("\"repeated_tea_action\":false"))
    }
    @Test fun oldOffersDoNotCausePermanentTopicBlocking() {
        val history = listOf(row(1, "assistant", "お茶"), row(2, "assistant", "お茶")) +
            (3L..7L).map { row(it, "assistant", "別の話。") }
        assertTrue(ReplyContext.variety("你好", history).contains("\"repeated_tea_action\":false"))
    }
    @Test fun requestBudgetKeepsWholeRecentMessagesAndTheirOriginalIds() {
        val history = (1L..80L).map { row(it, if (it % 2L == 1L) "user" else "assistant", "x".repeat(1700)) } + row(81, "user", "最新的问题")
        val selected = ReplyContext.window(history)
        assertTrue(selected.size <= 24)
        assertTrue(selected.sumOf { it.text.length + it.translation.length + 80 } <= 22_000)
        assertEquals("user", selected.first().role)
        assertEquals(history.last(), selected.last())
        assertTrue(history.containsAll(selected))
    }
}
