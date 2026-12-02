package local.voicechat.android.chat

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** Artwork is private and optional; appearance never changes persona or conversation memory. */
object SceneArt {
    private var cachedCatalog: JSONObject? = null
    private val specialSelection = ConcurrentHashMap<String, String>()
    private data class ConversationOutfit(val id: String, val day: LocalDate)
    private val conversationOutfits = ConcurrentHashMap<String, ConversationOutfit>()
    @Synchronized private fun catalog(context: Context): JSONObject = cachedCatalog ?: runCatching {
        context.assets.open("scene/catalog.json").bufferedReader().use { JSONObject(it.readText()) }
    }.getOrElse { JSONObject() }.also { cachedCatalog = it }
    private fun preferences(context: Context) = context.getSharedPreferences("scene-art", 0)
    private fun actor(context: Context, character: String) = catalog(context).optJSONObject("actors")?.optJSONObject(character)
    private fun bitmap(context: Context, path: String): ImageBitmap? = runCatching {
        require(path.startsWith("scene/") && !path.contains(".."))
        context.assets.open(path).use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
    }.getOrNull()

    fun background(context: Context, session: Long): ImageBitmap? {
        val list = catalog(context).optJSONArray("backgrounds") ?: return null
        val choices = (0 until list.length()).map(list::getString)
        if (choices.isEmpty()) return null
        val prefs = preferences(context)
        val previous = prefs.getString("background", "")
        val name = if (prefs.getLong("session", -1) == session && previous in choices) previous!!
        else choices.filter { choices.size == 1 || it != previous }.random().also {
            prefs.edit().putString("background", it).putLong("session", session).apply()
        }
        return bitmap(context, name)
    }
    private fun scene(context: Context, character: String, day: LocalDate = LocalDate.now()): String {
        val prefs = preferences(context)
        return if (prefs.getString("scene-date:$character", "") == day.toString())
            prefs.getString("scene:$character", "daily").orEmpty() else "daily"
    }
    private fun selected(context: Context, character: String, day: LocalDate): String? {
        val actor = actor(context, character) ?: return null
        val options = actor.optJSONObject("outfits") ?: return null
        val manual = outfit(context, character, day)
        if (options.has(manual)) return manual
        val category = SceneRules.category(scene(context, character, day), day.monthValue)
        val ordinary = options.keys().asSequence().filter { !options.getJSONObject(it).optBoolean("special") }.sorted().toList()
        val candidates = ordinary.filter { options.getJSONObject(it).optString("category") == category }
            .ifEmpty { ordinary.filter { options.getJSONObject(it).optString("category") == "daily_cool" } }
        return SceneRules.dailyOutfit(day, "$character:$category", candidates.map { it to options.getJSONObject(it).optString("name", it) })
            ?: actor.optString("default").takeIf { it in ordinary } ?: ordinary.firstOrNull()
    }
    fun portrait(context: Context, character: String, expression: String, day: LocalDate = LocalDate.now()): ImageBitmap? {
        val actor = actor(context, character) ?: return null
        val row = actor.optJSONObject("outfits")?.optJSONObject(selected(context, character, day).orEmpty()) ?: return null
        val pose = if (expression in setOf("k", "y", "j", "l")) "2" else "1"
        val sprites = row.optJSONObject("sprites") ?: return null
        return bitmap(context, sprites.optString("$pose-$expression", sprites.optString("1-a", sprites.optString("neutral"))))
    }
    fun outfits(context: Context, character: String): List<Pair<String, String>> {
        val options = actor(context, character)?.optJSONObject("outfits") ?: return emptyList()
        val rows = options.keys().asSequence().map { it to options.getJSONObject(it).optString("name", it) }.toList()
        return SceneRules.outfitOptions(rows, outfit(context, character))
    }
    fun expressions(context: Context, character: String): List<Pair<String, String>> {
        val list = actor(context, character)?.optJSONArray("expressions") ?: return emptyList()
        return (0 until list.length()).map { list.getJSONObject(it) }.filter { it.optString("code") != "z" }
            .map { it.getString("code") to it.getString("name") }
    }
    fun outfit(context: Context, character: String, day: LocalDate = LocalDate.now()): String {
        val stored = conversationOutfits[character]?.takeIf { it.day == day }?.id ?: specialSelection[character]
            ?: preferences(context).getString("outfit:$character", "").orEmpty()
        return actor(context, character)?.optJSONObject("outfit_aliases")?.optString(stored, stored) ?: stored
    }
    fun selectOutfit(context: Context, character: String, id: String) {
        val options = actor(context, character)?.optJSONObject("outfits")
        require(id.isEmpty() || options?.has(id) == true)
        specialSelection.remove(character)
        conversationOutfits.remove(character)
        if (id.isNotEmpty() && options!!.getJSONObject(id).optBoolean("special")) specialSelection[character] = id
        else preferences(context).edit().putString("outfit:$character", id).apply()
    }
    fun clearTransientOutfits(character: String) {
        specialSelection.remove(character)
        conversationOutfits.remove(character)
    }
    fun manualExpression(context: Context, character: String) = preferences(context).getString("expression:$character", "").orEmpty()
    fun selectExpression(context: Context, character: String, code: String) {
        require(code.isEmpty() || expressions(context, character).any { it.first == code })
        preferences(context).edit().putString("expression:$character", code).apply()
    }
    fun expression(context: Context, character: String): String = manualExpression(context, character).ifEmpty {
        SceneRules.expression(preferences(context).getString("emotion:$character", "neutral").orEmpty())
    }
    fun context(context: Context, character: String, userText: String): String {
        val actor = actor(context, character) ?: return ""
        val sceneContext = "\n" + SceneRules.PROMPT + "\n当前显示场景：${scene(context, character)}。"
        val options = actor.optJSONObject("outfits") ?: return sceneContext
        val current = selected(context, character, LocalDate.now())?.let(options::optJSONObject)
            ?.optString("name")?.let(SceneRules::outfitName).orEmpty()
        val appearance = sceneContext + "当前立绘服装：$current。服装只是显示状态，不改变人设。\n"
        if (!WardrobeRules.isRequest(userText)) return appearance
        val catalog = outfits(context, character).joinToString("、") { (id, label) ->
            val suffix = if (options.getJSONObject(id).optBoolean("special")) "（特殊差分）" else ""
            "$label$suffix [$id]"
        }
        return appearance + WardrobeRules.PROMPT + "\n可选服装：$catalog\n"
    }
    fun completed(context: Context, character: String, message: Long, userText: String, reply: ChatReply) {
        val prefs = preferences(context)
        if (prefs.getLong("message:$character", -1) == message) return
        val cue = reply.visual
        val day = LocalDate.now()
        val currentScene = scene(context, character, day)
        val next = SceneRules.currentScene(userText, cue)
        val edit = prefs.edit().putLong("message:$character", message).putString("emotion:$character", cue.emotion)
        if (next != null) {
            if (next != currentScene) clearTransientOutfits(character)
            edit.putString("scene:$character", next).putString("scene-date:$character", day.toString())
        }
        val request = cue.outfit
        val item = request?.let { actor(context, character)?.optJSONObject("outfits")?.optJSONObject(it.id) }
        if (request != null && item != null && WardrobeRules.accepts(request, userText, reply,
                next ?: currentScene, item.optString("category"), item.optBoolean("special"))) {
            specialSelection.remove(character)
            conversationOutfits[character] = ConversationOutfit(request.id, day)
        }
        edit.apply()
    }
}
