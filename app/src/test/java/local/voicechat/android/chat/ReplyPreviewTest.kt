package local.voicechat.android.chat

import org.junit.Assert.*
import org.junit.Test

class ReplyPreviewTest {
    @Test fun unfinishedJsonShowsDecodedTextWithoutRawEscapesOrOtherFields() {
        val partial = ReplyPreview.parse("{\"ja\":\"hello\\nworld\\u4f60\\u5")
        assertEquals("hello\nworld你", partial.ja)
        assertEquals("", partial.zh)
        assertEquals("你好", ReplyPreview.parse("{\"ja\":\"hello\",\"zh\":\"你好").zh)
    }
    @Test fun escapedFieldNamesInsideDialogueDoNotBecomeTranslation() {
        val partial = ReplyPreview.parse("{\"ja\":\"\\\"zh\\\":\\\"example\\\"")
        assertEquals("\"zh\":\"example\"", partial.ja)
        assertEquals("", partial.zh)
        assertEquals("", ReplyPreview.parse("{\"ja\":\"\\ud83d").ja)
    }
    @Test fun nestedMemoryFieldsCannotBeDisplayedAsDialogue() {
        val preview = ReplyPreview.parse("{\"memory\":{\"ja\":\"private notes\",\"facts\":[{\"zh\":\"not dialogue\"}]},\"zh\":\"你好\",\"ja\":\"hello")
        assertEquals("hello", preview.ja)
        assertEquals("你好", preview.zh)
        assertEquals(ReplyPreview(), ReplyPreview.parse("{\"memory\":{\"ja\":\"unfinished"))
    }
}
