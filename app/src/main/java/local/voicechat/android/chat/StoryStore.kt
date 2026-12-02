package local.voicechat.android.chat

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.time.LocalDate
import org.json.JSONObject

internal class StoryStore(private val db: SQLiteDatabase) {
    companion object {
        fun create(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE daily_letters(scope TEXT NOT NULL, day TEXT NOT NULL, ja TEXT NOT NULL,
                zh TEXT NOT NULL, title TEXT NOT NULL, episode INTEGER NOT NULL, opened INTEGER NOT NULL DEFAULT 0,
                continuation TEXT NOT NULL DEFAULT '', memory TEXT NOT NULL DEFAULT '', PRIMARY KEY(scope,day))""")
            db.execSQL("""CREATE TABLE story_turns(turn_id INTEGER PRIMARY KEY, scope TEXT NOT NULL,
                letter_day TEXT, relationship INTEGER NOT NULL)""")
            db.execSQL("""CREATE TABLE bond_state(scope TEXT PRIMARY KEY, score INTEGER NOT NULL DEFAULT 100,
                stage INTEGER NOT NULL DEFAULT 0, growth INTEGER NOT NULL DEFAULT 1,
                discussed INTEGER NOT NULL DEFAULT 0, deferred INTEGER NOT NULL DEFAULT 0)""")
            db.execSQL("""CREATE TABLE bond_entries(id INTEGER PRIMARY KEY AUTOINCREMENT, scope TEXT NOT NULL,
                day TEXT NOT NULL, delta INTEGER NOT NULL, reason TEXT NOT NULL, evidence TEXT NOT NULL,
                letter_day TEXT, kind TEXT NOT NULL)""")
            db.execSQL("CREATE INDEX bond_by_scope ON bond_entries(scope,id)")
        }
    }

    data class Turn(val letter: DailyLetter?, val relationship: Boolean)
    data class Seed(val recent: List<String>, val continuation: String?, val episode: Int)

    fun letter(scope: String, day: LocalDate): DailyLetter? =
        db.rawQuery("SELECT ja,zh,title,episode,opened FROM daily_letters WHERE scope=? AND day=?", arrayOf(scope, day.toString())).use {
            if (it.moveToFirst()) DailyLetter(day, it.getString(0), it.getString(1), it.getString(2), it.getInt(3), it.getInt(4) != 0)
            else null
        }

    fun seed(scope: String, day: LocalDate): Seed {
        val recent = db.rawQuery("SELECT title FROM daily_letters WHERE scope=? AND day<? ORDER BY day DESC LIMIT 7",
            arrayOf(scope, day.toString())).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
        return db.rawQuery("SELECT continuation,episode FROM daily_letters WHERE scope=? AND day=?",
            arrayOf(scope, day.minusDays(1).toString())).use {
            if (it.moveToFirst() && it.getInt(1) < 3 && it.getString(0).isNotBlank()) Seed(recent, it.getString(0), it.getInt(1) + 1)
            else Seed(recent, null, 1)
        }
    }

    fun save(scope: String, letter: DailyLetter): DailyLetter {
        db.insertWithOnConflict("daily_letters", null, ContentValues().apply {
            put("scope", scope); put("day", letter.day.toString()); put("ja", letter.ja); put("zh", letter.zh)
            put("title", letter.title); put("episode", letter.episode)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        return requireNotNull(letter(scope, letter.day))
    }

    fun open(scope: String, day: LocalDate) {
        db.execSQL("UPDATE daily_letters SET opened=1 WHERE scope=? AND day=?", arrayOf(scope, day.toString()))
    }

    fun bind(turnId: Long, scope: String, letter: LocalDate?, relationship: Boolean) {
        if (letter == null && !relationship) return
        db.insertOrThrow("story_turns", null, ContentValues().apply {
            put("turn_id", turnId); put("scope", scope); put("letter_day", letter?.toString()); put("relationship", relationship)
        })
    }

    fun turn(scope: String, turnId: Long): Turn =
        db.rawQuery("SELECT letter_day,relationship FROM story_turns WHERE turn_id=? AND scope=?", arrayOf(turnId.toString(), scope)).use {
            if (it.moveToFirst()) Turn(if (it.isNull(0)) null else letter(scope, LocalDate.parse(it.getString(0))), it.getInt(1) != 0)
            else Turn(null, false)
        }

    fun bond(scope: String, includeChanges: Boolean = false): BondState {
        val state = db.rawQuery("SELECT score,stage,growth,discussed,deferred FROM bond_state WHERE scope=?", arrayOf(scope)).use {
            if (it.moveToFirst()) BondState(it.getInt(0), BondStage.entries[it.getInt(1)], it.getInt(2) != 0,
                it.getInt(3) != 0, it.getInt(4) != 0) else BondState()
        }
        if (!includeChanges) return state
        val changes = db.rawQuery(
            "SELECT id,delta,reason FROM bond_entries WHERE scope=? ORDER BY id DESC LIMIT 20", arrayOf(scope)).use { rows ->
            buildList { while (rows.moveToNext()) add(BondEntry(rows.getLong(0), rows.getInt(1), rows.getString(2))) }
        }
        val memories = db.rawQuery("SELECT day,title,memory FROM daily_letters WHERE scope=? AND memory<>'' ORDER BY day DESC LIMIT 10",
            arrayOf(scope)).use { rows ->
            buildList { while (rows.moveToNext()) add(SharedStory(rows.getString(0), rows.getString(1), rows.getString(2))) }
        }
        return state.copy(changes = changes, memories = memories)
    }

    private fun ensureBond(scope: String) {
        db.execSQL("INSERT OR IGNORE INTO bond_state(scope) VALUES (?)", arrayOf(scope))
    }

    fun growth(scope: String, enabled: Boolean) {
        ensureBond(scope)
        db.execSQL("UPDATE bond_state SET growth=? WHERE scope=?", arrayOf(if (enabled) 1 else 0, scope))
    }

    fun defer(scope: String, value: Boolean) {
        ensureBond(scope)
        db.execSQL("UPDATE bond_state SET deferred=? WHERE scope=?", arrayOf(if (value) 1 else 0, scope))
    }

    fun advance(scope: String, expected: BondStage): Boolean {
        val state = bond(scope)
        if (!state.discussed || state.offered != expected) return false
        return db.update("bond_state", ContentValues().apply {
            put("stage", expected.ordinal); put("discussed", 0); put("deferred", 0)
        }, "scope=? AND stage=?", arrayOf(scope, state.stage.ordinal.toString())) == 1
    }

    // The reply, points and continuation are committed in the same chat transaction.
    fun record(scope: String, ticket: TurnTicket, result: ChatReply, history: List<ChatMessage>, day: LocalDate) {
        val turn = turn(scope, ticket.id)
        if (turn.relationship && result.relationshipDiscussed && bond(scope).offered != null) {
            ensureBond(scope)
            db.execSQL("UPDATE bond_state SET discussed=1 WHERE scope=?", arrayOf(scope))
        }
        val letter = turn.letter
        if (letter != null && evidence(ticket, result.eventMemory) != null) {
            result.eventMemory?.strictText("summary", 240)?.let { memory ->
                db.execSQL("UPDATE daily_letters SET memory=? WHERE scope=? AND day=?", arrayOf(memory, scope, letter.day.toString()))
            }
        }
        if (letter != null && letter.episode < 3 && letter.day == day) {
            val followup = result.eventFollowup
            val summary = followup?.strictText("summary", 240)
            if (result.eventClosed || (summary != null && evidence(ticket, followup) != null)) {
                db.execSQL("UPDATE daily_letters SET continuation=? WHERE scope=? AND day=?",
                    arrayOf(if (result.eventClosed) "" else summary, scope, letter.day.toString()))
            }
        }
        val update = result.bond
        val kind = if (update == null) "familiarity" else update.strictText("kind", 16) ?: return
        if (update != null && kind !in setOf("attention", "meaningful", "boundary", "harm")) return
        val quote = if (update == null) {
            familiarityQuote(scope, ticket.text, day) ?: return
        } else evidence(ticket, update) ?: return
        val reason = if (update == null) "一起聊了些具体的事" else update.strictText("reason", 80) ?: return
        if (kind == "meaningful" || kind == "boundary") {
            val prior = update?.strictText("prior_quote", 160)?.takeIf { it.length >= 4 } ?: return
            if (history.none { it.id != ticket.id && (it.text.contains(prior) || it.translation.contains(prior)) }) return
        }
        val base = when (kind) {
            "familiarity" -> 1
            "attention" -> 3
            "meaningful" -> 8
            "boundary" -> -5
            "harm" -> -10
            else -> return
        }
        val normalized = quote.lowercase().filter(Char::isLetterOrDigit)
        if (normalized.length < 4) return
        val duplicate = db.rawQuery("""SELECT 1 FROM bond_entries WHERE scope=? AND
            ((day>=? AND evidence=?) OR (letter_day=? AND kind=?)) LIMIT 1""",
            arrayOf(scope, day.minusDays(7).toString(), normalized, letter?.day?.toString().orEmpty(), kind)).use { it.moveToFirst() }
        if (duplicate) return
        val used = db.rawQuery("SELECT COALESCE(SUM(ABS(delta)),0) FROM bond_entries WHERE scope=? AND day=? AND delta ${if (base > 0) ">" else "<"} 0",
            arrayOf(scope, day.toString())).use { it.moveToFirst(); it.getInt(0) }
        val score = bond(scope).score
        val remaining = ((if (base > 0) 25 else 15) - used).coerceAtLeast(0)
        val limited = base.coerceIn(-remaining, remaining)
        val delta = (score + limited).coerceIn(0, 1000) - score
        if (delta == 0) return
        ensureBond(scope)
        db.insertOrThrow("bond_entries", null, ContentValues().apply {
            put("scope", scope); put("day", day.toString()); put("delta", delta); put("reason", reason)
            put("evidence", normalized); put("letter_day", letter?.day?.toString()); put("kind", kind)
        })
        db.execSQL("UPDATE bond_state SET score=? WHERE scope=?", arrayOf(score + delta, scope))
    }

    private fun familiarityQuote(scope: String, text: String, day: LocalDate): String? {
        val quote = text.trim().take(180)
        val content = quote.filter(Char::isLetterOrDigit)
        if (content.length < 12 || content.toSet().size < 7 ||
            Regex("好感度|给我加分|增加好感|bond|affection points", RegexOption.IGNORE_CASE).containsMatchIn(text)) return null
        val alreadyCounted = db.rawQuery("SELECT 1 FROM bond_entries WHERE scope=? AND day=? AND kind='familiarity' LIMIT 1",
            arrayOf(scope, day.toString())).use { it.moveToFirst() }
        if (alreadyCounted) return null
        return quote
    }

    private fun evidence(ticket: TurnTicket, update: JSONObject?): String? =
        update?.strictText("quote", 180)?.takeIf { it.length >= 4 && ticket.text.contains(it) }
}

internal fun JSONObject.strictText(key: String, max: Int): String? =
    (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= max }
