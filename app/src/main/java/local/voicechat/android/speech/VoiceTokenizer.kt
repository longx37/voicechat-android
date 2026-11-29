package local.voicechat.android.speech

import org.json.JSONObject
import java.io.File
import java.text.Normalizer

/** Unigram Viterbi with UTF-8 byte fallback, using the pack's exported scores. */
class VoiceTokenizer(tokenizer: JSONObject, metadata: JSONObject) {
    data class Encoded(val normalized: String, val ids: LongArray)
    private class Node {
        val children = HashMap<Char, Node>()
        var id = -1
    }
    private val root = Node()
    private val vocab = tokenizer.getJSONObject("model").getJSONArray("vocab")
    private val scores = DoubleArray(vocab.length())
    private val tokenIds = HashMap<String, Int>()
    private val unknown = tokenizer.getJSONObject("model").getInt("unk_id")
    private val bos = metadata.getInt("bos_id")
    private val forced = HashMap<Int, List<Int>>()
    private val added = tokenizer.getJSONArray("added_tokens").let { list ->
        (0 until list.length()).map { list.getJSONObject(it) }.onEach {
            require(!it.getBoolean("single_word") && !it.getBoolean("lstrip") && !it.getBoolean("rstrip"))
        }.associate { it.getString("content") to it.getInt("id") }
    }
    private val addedPattern = Regex(added.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) })
    private val metaspace = tokenizer.getJSONObject("pre_tokenizer").getString("replacement")

    init {
        val model = tokenizer.getJSONObject("model")
        require(model.getString("type") == "Unigram" && model.getBoolean("byte_fallback"))
        require(tokenizer.isNull("normalizer"))
        require(tokenizer.getJSONObject("pre_tokenizer").getString("prepend_scheme") == "never")
        for (i in scores.indices) {
            val row = vocab.getJSONArray(i)
            val piece = row.getString(0)
            scores[i] = row.getDouble(1)
            tokenIds[piece] = i
            var node = root
            for (char in piece) node = node.children.getOrPut(char) { Node() }
            node.id = i
        }
        val splits = metadata.getJSONObject("forced")
        for (key in splits.keys()) {
            val ids = splits.getJSONArray(key)
            forced[key.toInt()] = (0 until ids.length()).map { ids.getInt(it) }
        }
    }

    fun encode(text: String, maxTokens: Int): Encoded {
        require(text.length <= 4000) { "文字太长，请分成短句生成" }
        val normalized = normalize(text)
        require(normalized.isNotBlank()) { "请输入要合成的日文" }
        val result = arrayListOf(bos)
        var start = 0
        for (match in addedPattern.findAll(normalized)) {
            append(normalized.substring(start, match.range.first), result)
            result.add(added.getValue(match.value))
            start = match.range.last + 1
        }
        append(normalized.substring(start), result)
        val expanded = result.flatMap { forced[it] ?: listOf(it) }
        require(expanded.size <= maxTokens) { "文字超出模型长度限制，请分成短句生成" }
        return Encoded(normalized, expanded.map(Int::toLong).toLongArray())
    }

    private fun append(raw: String, result: MutableList<Int>) {
        val text = raw.replace(" ", metaspace)
        if (text.isEmpty()) return
        val best = DoubleArray(text.length + 1) { Double.NEGATIVE_INFINITY }.apply { this[0] = 0.0 }
        val previous = IntArray(text.length + 1) { -1 }
        val selected = IntArray(text.length + 1) { unknown }
        val unknownScore = scores.min() - 10.0
        fun offer(start: Int, end: Int, id: Int, score: Double) {
            val candidate = best[start] + score
            if (previous[end] == -1 || candidate > best[end]) {
                best[end] = candidate; previous[end] = start; selected[end] = id
            }
        }
        var start = 0
        while (start < text.length) {
            val singleEnd = start + Character.charCount(text.codePointAt(start))
            var node = root
            var end = start
            var hasSingle = false
            while (end < text.length) {
                node = node.children[text[end]] ?: break
                end++
                if (node.id >= 0) {
                    offer(start, end, node.id, scores[node.id])
                    if (end == singleEnd) hasSingle = true
                }
            }
            if (!hasSingle) offer(start, singleEnd, unknown, unknownScore)
            start = singleEnd
        }
        val pieces = ArrayList<Pair<Int, String>>()
        var end = text.length
        while (end > 0) {
            val begin = previous[end]
            check(begin >= 0) { "分词失败" }
            pieces.add(selected[end] to text.substring(begin, end))
            end = begin
        }
        pieces.reverse()
        val pending = StringBuilder()
        fun flushUnknown() {
            if (pending.isEmpty()) return
            val bytes = pending.toString().toByteArray(Charsets.UTF_8).map {
                tokenIds["<0x%02X>".format(it.toInt() and 255)]
            }
            if (bytes.all { it != null }) result.addAll(bytes.filterNotNull()) else result.add(unknown)
            pending.setLength(0)
        }
        for ((id, piece) in pieces) {
            if (id == unknown && piece != vocab.getJSONArray(unknown).getString(0)) pending.append(piece)
            else { flushUnknown(); result.add(id) }
        }
        flushUnknown()
    }

    companion object {
        fun load(directory: File) = VoiceTokenizer(
            JSONObject(File(directory, "tokenizer.json").readText()),
            JSONObject(File(directory, "tokenizer-meta.json").readText()))

        /** Match the upstream normalizer while keeping displayed text untouched. */
        fun normalize(input: String): String {
            var text = input
            val replacements = linkedMapOf("\t" to "", "[n]" to "", "\\[n\\]" to "", "　" to "",
                "？" to "?", "！" to "!", "♥" to "♡", "●" to "○", "◯" to "○", "〇" to "○")
            for ((from, to) in replacements) text = text.replace(from, to)
            text = text.replace(Regex("[;▼♀♂《》≪≫\uE63E①②③④⑤⑥]"), "")
                .replace(Regex("[\u02d7\u2010-\u2015\u2043\u2212\u23af\u23e4\u2500\u2501\u2e3a\u2e3b]"), "")
                .replace(Regex("[\uff5e\u301c]"), "ー").replace(Regex("…{3,}"), "……")
            val brackets = mapOf('「' to '」', '『' to '』', '（' to '）', '【' to '】', '(' to ')')
            while (text.length >= 2 && brackets[text.first()] == text.last()) {
                var depth = 0
                var encloses = true
                for (i in text.indices) {
                    if (text[i] == text.first()) depth++ else if (text[i] == text.last()) depth--
                    if (depth == 0 && i < text.lastIndex) { encloses = false; break }
                }
                if (!encloses || depth != 0) break
                text = text.substring(1, text.lastIndex)
            }
            return Normalizer.normalize(text, Normalizer.Form.NFKC).replace("...", "…").replace("..", "…").trim()
        }
    }
}
