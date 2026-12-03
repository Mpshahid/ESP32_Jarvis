package com.jarvis.tab

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The recent turns the online AI sees before a question, and where the new turn is recorded: the owner's own
 * ([Memory], kept in memory.json) or a guest's ([GuestConversation], RAM only). [Mind.ask] is given the turn's one.
 */
interface Conversation {
    /** The last [n] turns (what was said, her reply), oldest first. */
    fun history(n: Int): List<Pair<String, String>>
    fun addTurn(user: String, reply: String)
    /** The last turn's reply was not what she said (the tablet spoke instead): keep what was really said. */
    fun replaceLastReply(was: String, now: String)
}

/**
 * Sofia's long-term memory. Everything stays in the app's private storage on the tablet; only the
 * parts a question needs are sent to the AI.
 *
 *  - facts:    key points about the user, saved from conversations ("Alex's dentist appointment is on 12 March")
 *  - sessions: one line per conversation ("Planned the weekend trip to Bath")
 *  - turns:    the owner's last conversation turns, so a restart doesn't make her forget what was just said
 *              (a guest's turns are never kept here: see [GuestConversation])
 *  - diary:    one file per day of everything the panel noticed (arrivals, moods, music, visitors...),
 *              kept for 30 days, for "how was my day?" and the evening summary
 */
class Memory(context: Context) : Conversation {

    class Fact(val text: String, val t: Long)
    class Session(val text: String, val t: Long)

    private val file = File(context.filesDir, "memory.json")
    private val diaryDir = File(context.filesDir, "diary").apply { mkdirs() }
    private val facts = ArrayList<Fact>()
    private val sessions = ArrayList<Session>()
    private val turns = ArrayList<Pair<String, String>>()
    private val pending = ArrayList<Pair<String, String>>()       // turns whose key points have not been saved yet

    init { load(); pruneDiary() }

    // ---------------------------------------------------------------- facts

    @Synchronized fun facts(): List<Fact> = ArrayList(facts)

    /** Saves a key point (ignores one that is already there). Returns false when it was a duplicate. */
    @Synchronized fun remember(text: String): Boolean {
        val t = text.trim().removeSuffix(".").trim().take(220)
        if (t.length < 4) return false
        val key = norm(t)
        if (facts.any { norm(it.text) == key }) return false
        facts += Fact(t, System.currentTimeMillis())
        while (facts.size > MAX_FACTS) { facts.removeAt(0); dropped++ }  // hard limit; tidying (below) normally keeps it far from this
        save(); return true
    }

    /** How many points were pushed out at the hard limit since the last call (so it can be reported, not silent). */
    private var dropped = 0
    @Synchronized fun takeDropped(): Int = dropped.also { dropped = 0 }

    /** Replaces the whole list after a tidy-up (duplicates merged). Dates of unchanged points are kept. */
    @Synchronized fun replaceFacts(texts: List<String>) {
        val old = facts.associateBy { norm(it.text) }
        val now = System.currentTimeMillis()
        val next = texts.map { it.trim().removeSuffix(".").trim().take(220) }.filter { it.length >= 4 }.distinctBy { norm(it) }
            .map { Fact(it, old[norm(it)]?.t ?: now) }
        facts.clear(); facts += next
        save()
    }

    // ---------------------------------------------------------------- turns waiting to be read for key points

    @Synchronized fun pending(): List<Pair<String, String>> = ArrayList(pending)
    @Synchronized fun addPending(user: String, reply: String) { pending += user.take(1500) to reply.take(1500); while (pending.size > 40) pending.removeAt(0); save() }
    /** Takes the waiting turns out (put them back with [restorePending] if reading them failed). */
    @Synchronized fun takePending(): List<Pair<String, String>> = ArrayList(pending).also { pending.clear(); save() }
    @Synchronized fun restorePending(list: List<Pair<String, String>>) { pending.addAll(0, list); while (pending.size > 40) pending.removeAt(0); save() }

    /** Removes the facts that contain [match] (case-insensitive). Returns what was removed. */
    @Synchronized fun forget(match: String): List<String> {
        val m = norm(match)
        if (m.length < 3) return emptyList()
        val gone = facts.filter { norm(it.text).contains(m) || m.contains(norm(it.text)) }
        if (gone.isNotEmpty()) { facts.removeAll(gone.toSet()); save() }
        return gone.map { it.text }
    }

    @Synchronized fun forgetExact(text: String): Boolean = facts.removeAll { it.text == text }.also { if (it) save() }

    // ---------------------------------------------------------------- conversations

    @Synchronized fun sessions(): List<Session> = ArrayList(sessions)
    @Synchronized fun addSession(text: String) {
        if (text.isBlank()) return
        sessions += Session(text.trim().take(200), System.currentTimeMillis())
        while (sessions.size > 30) sessions.removeAt(0)
        save()
    }

    @Synchronized override fun history(n: Int): List<Pair<String, String>> = turns.takeLast(n)
    @Synchronized override fun addTurn(user: String, reply: String) {
        turns += user.take(2000) to reply.take(2000)
        while (turns.size > 20) turns.removeAt(0)
        save()
    }

    @Synchronized override fun replaceLastReply(was: String, now: String) {
        val last = turns.lastOrNull() ?: return
        if (last.second != was.take(2000)) return
        turns[turns.size - 1] = last.first to now.take(2000)
        save()
    }

    /** Forget everything: facts, conversations and the diary. */
    @Synchronized fun clearAll() {
        facts.clear(); sessions.clear(); turns.clear(); pending.clear(); save()
        diaryDir.listFiles()?.forEach { it.delete() }
        todayKey = ""; todayCache = JSONArray()
    }

    // ---------------------------------------------------------------- diary

    private var todayKey = ""
    private var todayCache = JSONArray()

    @Synchronized fun diaryAdd(t: Long, kind: String, text: String) {
        val day = DAY.format(Date(t))
        if (day != todayKey) { todayKey = day; todayCache = readDay(day) }
        todayCache.put(JSONObject().put("t", t).put("kind", kind).put("text", text.take(300)))
        runCatching { File(diaryDir, "$day.json").writeText(todayCache.toString()) }
    }

    /** All entries of [day] (yyyy-MM-dd), oldest first. */
    @Synchronized fun diary(day: String): List<JSONObject> {
        val arr = if (day == todayKey) todayCache else readDay(day)
        return List(arr.length()) { arr.getJSONObject(it) }
    }

    @Synchronized fun diaryDays(): Int = diaryDir.listFiles()?.size ?: 0

    private fun readDay(day: String): JSONArray =
        runCatching { JSONArray(File(diaryDir, "$day.json").readText()) }.getOrDefault(JSONArray())

    private fun pruneDiary() {
        val keep = System.currentTimeMillis() - 30 * 86_400_000L
        diaryDir.listFiles()?.forEach { f ->
            val d = runCatching { DAY.parse(f.name.removeSuffix(".json"))?.time }.getOrNull()
            if (d == null || d < keep) f.delete()
        }
    }

    // ---------------------------------------------------------------- storage

    private fun load() {
        val o = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return
        o.optJSONArray("facts")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { facts += Fact(it.optString("text"), it.optLong("t")) } }
        o.optJSONArray("sessions")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { sessions += Session(it.optString("text"), it.optLong("t")) } }
        o.optJSONArray("turns")?.let { a -> for (i in 0 until a.length()) a.optJSONArray(i)?.let { turns += it.optString(0) to it.optString(1) } }
        o.optJSONArray("pending")?.let { a -> for (i in 0 until a.length()) a.optJSONArray(i)?.let { pending += it.optString(0) to it.optString(1) } }
    }

    private fun save() {
        val o = JSONObject()
            .put("facts", JSONArray(facts.map { JSONObject().put("text", it.text).put("t", it.t) }))
            .put("sessions", JSONArray(sessions.map { JSONObject().put("text", it.text).put("t", it.t) }))
            .put("turns", JSONArray(turns.map { JSONArray().put(it.first).put(it.second) }))
            .put("pending", JSONArray(pending.map { JSONArray().put(it.first).put(it.second) }))
        runCatching { val tmp = File(file.path + ".tmp"); tmp.writeText(o.toString()); tmp.renameTo(file) }
    }

    private fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex(" +"), " ").trim()

    companion object {
        /** Hard limit. Above [TIDY_ABOVE] the app asks the AI to merge duplicates, so this is rarely reached. */
        const val MAX_FACTS = 150
        const val TIDY_ABOVE = 80
        val DAY get() = SimpleDateFormat("yyyy-MM-dd", Locale.UK)
    }
}

/**
 * A guest's conversation (someone the camera can't vouch is the owner). It is kept in RAM only and never written to
 * memory.json, so their follow-up questions make sense while the owner's turns never reach their requests. It is
 * forgotten after [keepMs] with nothing said, and when the owner is back ([clear]).
 */
class GuestConversation(private val keepMs: Long = 5 * 60_000L, private val clock: () -> Long = System::currentTimeMillis) : Conversation {
    private val turns = ArrayList<Pair<String, String>>()
    private var lastAt = 0L

    @Synchronized override fun history(n: Int): List<Pair<String, String>> { expire(); return turns.takeLast(n) }

    @Synchronized override fun addTurn(user: String, reply: String) {
        expire()
        turns += user.take(2000) to reply.take(2000)
        while (turns.size > MAX_TURNS) turns.removeAt(0)
        lastAt = clock()
    }

    @Synchronized override fun replaceLastReply(was: String, now: String) {
        expire()
        val last = turns.lastOrNull() ?: return
        if (last.second != was.take(2000)) return
        turns[turns.size - 1] = last.first to now.take(2000)
    }

    @Synchronized fun clear() = turns.clear()

    private fun expire() { if (turns.isNotEmpty() && clock() - lastAt > keepMs) turns.clear() }

    companion object {
        /** As many turns as the AI is ever sent. */
        const val MAX_TURNS = 8
    }
}

/**
 * Which conversation a turn continues, decided once at its start: the owner's ([owner], kept in memory.json) when
 * the owner is talking, otherwise the guest's ([guest], RAM only). The owner talking again ends the guest's one.
 */
class Conversations(private val owner: Conversation, val guest: GuestConversation) {
    fun forTurn(ownerSpeaking: Boolean): Conversation = if (ownerSpeaking) owner.also { guest.clear() } else guest
}
