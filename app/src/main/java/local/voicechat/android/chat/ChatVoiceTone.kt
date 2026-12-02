package local.voicechat.android.chat

internal object ChatVoiceTone {
    const val NATURAL = "natural"
    private val presets = setOf(NATURAL, "gentle", "concerned", "shy", "playful", "serious", "surprised", "happy", "angry", "sad")

    fun normalize(value: Any?): String = (value as? String)?.takeIf { it in presets } ?: NATURAL

    fun fromReply(value: Any?, visual: SceneCue): String = if (value != null) normalize(value) else when (visual.emotion) {
        "affectionate" -> "gentle"
        "worried" -> "concerned"
        "wink" -> "playful"
        "crying" -> "sad"
        else -> normalize(visual.emotion)
    }

    fun select(requested: String, available: List<String>): String = normalize(requested).takeIf { it in available } ?: NATURAL

    const val PROMPT = """
每次回复给一个顶层 voice_tone 字段，只描述你实际说出这句日文时的语气。结合本轮上下文与 ja 的内容，整条只选一个：natural（日常、平静或不明确）、gentle（轻声、温柔）、concerned（关心、担忧地询问或安慰）、shy（害羞、难为情）、playful（带笑打趣）、serious（郑重、认真地商量）、surprised（意外或惊讶）、happy（开心或欣喜）、angry（本句明显生气或不满）、sad（本句伤心或低落）。
以角色本句的说法为准。对方难过而你在安慰时可用 concerned 或 gentle。只提到、引用、假设或否定某种情绪时用实际语气，平常交流优先用 natural。不要在 ja 或 zh 里写语气标签或表演说明。
"""
}
