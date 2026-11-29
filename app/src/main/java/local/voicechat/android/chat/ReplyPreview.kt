package local.voicechat.android.chat

/** Read only complete escape sequences from an unfinished bilingual JSON response. */
data class ReplyPreview(val ja: String = "", val zh: String = "") {
    companion object {
        fun parse(raw: String): ReplyPreview {
            data class StringPrefix(val value: String, val end: Int, val closed: Boolean)
            fun string(start: Int): StringPrefix {
                val out = StringBuilder(); var index = start + 1; var closed = false
                while (index < raw.length) {
                    val c = raw[index++]
                    if (c == '"') { closed = true; break }
                    if (c != '\\') { out.append(c); continue }
                    if (index == raw.length) break
                    when (val escape = raw[index++]) {
                        '"', '\\', '/' -> out.append(escape)
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'u' -> {
                            if (index + 4 > raw.length) break
                            val value = raw.substring(index, index + 4).toIntOrNull(16) ?: break
                            out.append(value.toChar()); index += 4
                        }
                        else -> break
                    }
                }
                if (out.lastOrNull()?.isHighSurrogate() == true) out.setLength(out.length - 1)
                return StringPrefix(out.toString(), index, closed)
            }
            var index = raw.indexOf('{')
            if (index < 0) return ReplyPreview()
            var depth = 0; var expectingKey = false; var key: String? = null
            var ja = ""; var zh = ""
            while (index < raw.length) {
                when (raw[index]) {
                    '{', '[' -> { depth++; if (depth == 1) expectingKey = true }
                    '}', ']' -> { depth--; if (depth == 0) break }
                    ',' -> if (depth == 1) { expectingKey = true; key = null }
                    '"' -> {
                        val value = string(index)
                        if (depth == 1 && expectingKey) { key = value.value; expectingKey = false }
                        else if (depth == 1) when (key) {
                            "ja" -> ja = value.value.take(1000)
                            "zh" -> zh = value.value.take(2000)
                        }
                        index = value.end
                        if (!value.closed) break
                        continue
                    }
                }
                index++
            }
            return ReplyPreview(ja, zh)
        }
    }
}
