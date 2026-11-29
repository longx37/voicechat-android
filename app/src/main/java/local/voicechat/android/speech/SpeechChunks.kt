package local.voicechat.android.speech

/** Keep punctuation when splitting; use code-point boundaries for emoji. */
object SpeechChunks {
    private val boundaries = setOf('。', '！', '？', '!', '?', '、', ',', '\n', ' ')

    fun split(text: String, limit: Int = 100): List<String> {
        require(limit >= 2)
        val result = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            val remaining = text.codePointCount(start, text.length)
            var end = if (remaining <= limit) text.length else text.offsetByCodePoints(start, limit)
            if (end < text.length) {
                val lower = text.offsetByCodePoints(start, limit / 2)
                val punctuation = (end - 1 downTo lower).firstOrNull { text[it] in boundaries }
                if (punctuation != null) end = punctuation + 1
            }
            result.add(text.substring(start, end))
            start = end
        }
        return result
    }

    fun halve(text: String): List<String> {
        val count = text.codePointCount(0, text.length)
        require(count >= 2) { "当前文字无法生成合理长度的语音，请换一种表达" }
        val midpoint = text.offsetByCodePoints(0, count / 2)
        return listOf(text.substring(0, midpoint), text.substring(midpoint)).filter { it.isNotBlank() }
            .also { require(it.size >= 2) { "请把文字分成更短的句子" } }
    }
}
