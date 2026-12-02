package local.voicechat.android.chat

import org.json.JSONObject

data class WardrobeCue(val id: String, val request: String, val consent: String) {
    companion object {
        fun parse(row: JSONObject?): WardrobeCue? {
            if (row == null || row.opt("agreed") != true) return null
            return WardrobeCue(row.strictText("id", 64) ?: return null,
                row.strictText("request_quote", 160) ?: return null,
                row.strictText("consent_quote", 100) ?: return null)
        }
    }
}

internal object WardrobeRules {
    private val requestVerb = Regex("换|穿|戴|脱|想看你|给我看|着替|着て|着け|脱いで|見せて|裸になって")
    private val unrelatedRequest = Regex("别换|不要换|不用换|不必换|不许换|别穿|不要穿|不用穿|别脱|不要脱|脱がないで|着替えないで|如果.{0,24}(会怎样|会怎么样|会如何|怎么办)|假设|假如|曾经|以前你会|(?:明天|后天|下次|改天|以后|将来).{0,16}(?:换|穿|戴|脱|着替|着て)")
    private val positive = Regex("^(好|可以|うん|はい)[，。！!、。]?$|好[呀啊的吧]|可以[呀啊的哦呢，。！!]|当然可以|没问题|我.{0,6}(这就|现在就).{0,9}(换|穿|脱)|换给你看|穿给你看|这就换|我去换|いい[よわ]|いいです[よね]|わかった|分かった|もちろん|着替えるね|着替えてくる|着てみる|うん[、。！]|はい[、。！]")
    private val deferredOrRefused = Regex("不行|不可以|不同意|不答应|不想[换穿脱]|不[会能][换穿脱]|还是算了|又没答应|不能答应|改天再|以后再|明天再|有机会再|等.{0,12}再[换穿脱]|無理|だめ|駄目|着たくない|着替えない|脱がない|また今度|後で")
    private val privateScenes = setOf("home", "sleep")
    private val privateHere = Regex("(?:现在|此刻|这会儿).{0,12}(?:只有我们|就我们俩|我们.{0,6}独处)|(?:我们|咱们).{0,6}(?:现在|已经)在(?:家|房间)|(?:只有我们俩|就我们两个人).{0,10}(?:在家|在房间|在这里)|今.{0,12}二人きり")
    private val otherPeople = Regex("(?:还有|还在|有人|大家|同学们|客人们|别人也).{0,10}(?:在场|在这里|在房间|在看)|公共场合|在外面|在街上")

    fun isRequest(text: String) = requestVerb.containsMatchIn(text) && !unrelatedRequest.containsMatchIn(text)

    fun accepts(cue: WardrobeCue, userText: String, reply: ChatReply, scene: String,
        category: String, special: Boolean): Boolean {
        if (cue.request !in userText || !isRequest(cue.request) || !isRequest(userText)) return false
        if ((cue.consent !in reply.ja && cue.consent !in reply.zh) || !positive.containsMatchIn(cue.consent) ||
            deferredOrRefused.containsMatchIn(reply.ja) || deferredOrRefused.containsMatchIn(reply.zh)) return false
        if (!special) return true
        val name = when (category) {
            "nude" -> Regex("裸体|全裸|裸着|不穿衣服|脱光|脱掉.{0,4}衣服|裸にな|服を脱")
            "underwear" -> Regex("内衣|内裤|下着")
            else -> Regex("特殊|差分|特別")
        }
        return name.containsMatchIn(cue.request) && !otherPeople.containsMatchIn(userText) &&
            (scene in privateScenes || privateHere.containsMatchIn(userText))
    }

    const val PROMPT = """
可按用户这轮的明确请求换成下列服装。由你依当前人设、关系阶段和场景决定是否愿意。日常衣服可以在合适时答应。特殊差分只在对方明确点名且确实是私下、关系和当下情节也合适时考虑。泛指换一套、玩笑、假设、回忆或对方未明确提出时，保持穿着；拒绝、含糊和以后再换也保持穿着。
只有在本句明确答应现在换时，才在 visual.outfit 内写 {"id":"列表里的ID","agreed":true,"request_quote":"从当前用户的明确换装请求中逐字摘录","consent_quote":"从这句ja或zh里逐字摘录表示此刻同意换的短语"}。如果用户的指代可能是多件衣服，先澄清。不要把内部ID、字段或换装说明写进台词。换装不会更新剧情关系或好感阶段。
"""
}
