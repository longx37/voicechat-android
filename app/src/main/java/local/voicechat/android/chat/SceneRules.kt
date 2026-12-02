package local.voicechat.android.chat

import org.json.JSONObject
import java.time.LocalDate

data class SceneCue(val emotion: String = "neutral", val scene: String = "keep", val changed: Boolean = false,
    val outfit: WardrobeCue? = null) {
    companion object {
        private val emotions = setOf("neutral", "happy", "shy", "surprised", "worried", "sad", "angry", "awkward", "crying", "affectionate", "wink", "proud", "serious")
        private val scenes = setOf("keep", "daily", "school", "outdoors", "home", "sleep", "swimming", "festival", "christmas", "work")
        fun parse(json: JSONObject?): SceneCue = SceneCue(
            json?.optString("emotion")?.takeIf { it in emotions } ?: "neutral",
            json?.optString("scene")?.takeIf { it in scenes } ?: "keep",
            json?.opt("scene_changed") == true, WardrobeCue.parse(json?.optJSONObject("outfit")))
    }
}

object SceneRules {
    private val sourcePrefix = Regex("^《[^》]+》\\s*")
    private val editionSuffix = Regex("\\s+[A-Z](?=\\s*(?:[（(]|$))")
    internal fun outfitName(name: String): String = name.trim().replace(sourcePrefix, "").replace(editionSuffix, "")
        .trim().removeSuffix("（仅手动）")

    internal fun outfitOptions(rows: List<Pair<String, String>>, selected: String): List<Pair<String, String>> =
        rows.sortedBy { it.first }.map { (id, label) -> id to outfitName(label) }.groupBy { it.second }.values.map { variants ->
            variants.firstOrNull { it.first == selected } ?: variants.first()
        }

    internal fun dailyOutfit(day: LocalDate, salt: String, candidates: List<Pair<String, String>>): String? {
        if (candidates.isEmpty()) return null
        val families = candidates.sortedBy { it.first }.groupBy { (_, name) ->
            outfitName(name)
        }.values.toList()
        val rotation = day.toEpochDay() + salt.hashCode()
        val variants = families[Math.floorMod(rotation, families.size.toLong()).toInt()]
        val edition = Math.floorDiv(rotation, families.size.toLong())
        return variants[Math.floorMod(edition, variants.size.toLong()).toInt()].first
    }

    fun category(scene: String, month: Int): String = when (scene) {
        "swimming" -> "swimwear"
        "festival" -> "festival"
        "christmas" -> "christmas"
        "work" -> "work"
        "sleep" -> "sleepwear"
        "home" -> "loungewear"
        "school" -> if (month in 6..9) "school_warm" else "school_winter"
        "outdoors" -> if (month in listOf(12, 1, 2)) "coat" else if (month in 6..9) "daily_warm" else "daily_cool"
        else -> if (month in 6..9) "daily_warm" else "daily_cool"
    }
    fun expression(emotion: String): String = when (emotion) {
        "happy" -> "g"
        "shy" -> "k"
        "surprised" -> "d"
        "worried" -> "c"
        "sad" -> "f"
        "angry" -> "b"
        "awkward" -> "j"
        "crying" -> "v"
        "affectionate" -> "l"
        "wink" -> "s"
        "proud" -> "m"
        "serious" -> "t"
        else -> "a"
    }
    fun currentScene(userText: String, cue: SceneCue): String? {
        if (!cue.changed || cue.scene == "keep") return null
        if (Regex("回忆|想起|还记得|提到|说的是|思い出").containsMatchIn(userText)) return null
        val historical = Regex("去年|以前|上次|回忆|假如|假设|如果|比如|曾经|昨日|もし|思い出")
        val present = Regex("现在|此刻|这会儿|正在|已经到了|我们到了|今から|いま|今は|到家了|回家了")
        if (historical.containsMatchIn(userText) && !present.containsMatchIn(userText)) return null
        if (Regex("打算|想去|准备去|明天|以后|将来|つもり|予定").containsMatchIn(userText) &&
            !Regex("已经到了|我们到了|正在|到家了|回家了").containsMatchIn(userText)) return null
        if (Regex("不去|没去|没有去|不在|并不|不是在|别去|行かない").containsMatchIn(userText)) return null
        if (cue.scene == "work" &&
            (!Regex("店|咖啡馆|餐馆").containsMatchIn(userText) ||
                !Regex("上班|工作|打工|值班|帮忙|勤務|仕事|手伝").containsMatchIn(userText))) return null
        return cue.scene
    }
    const val PROMPT = """
可增加visual对象：{"emotion":"neutral","scene":"keep","scene_changed":false}。这是显示控制资料，不写进ja/zh台词。
emotion只描述你自己本句的主要情绪，可用neutral/happy/shy/surprised/worried/sad/angry/awkward/crying/affectionate/wink/proud/serious。不要照搬用户或第三者的情绪；否定、引用和假设不是你自己的情绪，不明确用neutral。
scene可用keep/daily/school/outdoors/home/sleep/swimming/festival/christmas/work。只在用户明确确认此刻已经进入相应场景时设置scene_changed=true，否则keep/false。过去、假设、随口提及、日期或时刻本身不能确认场景；自动衣着中，睡衣对应在家准备睡觉，泳装对应实际游泳，work对应角色当前在店里工作。更换场景不得推进剧情或关系阶段。
"""
}
