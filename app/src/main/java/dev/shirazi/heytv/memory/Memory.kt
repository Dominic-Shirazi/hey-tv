// Household memory, kept on each Player (the TV it belongs to) in files/memory.json:
//   * aliases — "the ducks" -> "Oregon Ducks", or what Whisper keeps mishearing -> what was meant.
//     Applied to the words before anything parses them.
//   * notes   — free facts ("Dad likes westerns"), shown to Bonsai2 with every request.
//   * watched — the last few things played, so "the show we were watching" has an answer and
//     Whisper can be primed with titles this house actually says.
// Small enough to include whole (no embeddings). Written by voice: "remember that ...",
// "forget ...", and automatically when something plays.

package dev.shirazi.heytv.memory

import android.content.Context
import dev.shirazi.heytv.util.HeyLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class Memory private constructor(private val file: File) {
    private var data: JSONObject = load()

    @Synchronized fun aliases(): Map<String, String> {
        val a = data.optJSONObject("aliases") ?: return emptyMap()
        return a.keys().asSequence().associateWith { a.getString(it) }
    }

    @Synchronized fun notes(): List<String> = data.optJSONArray("notes").strings()

    @Synchronized fun watched(): List<JSONObject> = data.optJSONArray("watched")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()

    @Synchronized fun addAlias(said: String, meant: String) {
        data.getJSONObject("aliases").put(said.trim().lowercase(), meant.trim())
        save()
    }

    @Synchronized fun addNote(note: String) {
        val n = note.trim().trimEnd('.')
        if (n.isNotEmpty() && notes().none { it.equals(n, true) }) { data.getJSONArray("notes").put(n); save() }
    }

    /** Removes notes and aliases mentioning [what]; returns how many went. */
    @Synchronized fun forget(what: String): Int {
        val w = what.trim().lowercase().removePrefix("that ").removePrefix("the fact that ")
        var n = 0
        val keepNotes = notes().filterNot { it.lowercase().contains(w) || w.contains(it.lowercase()) }
        n += notes().size - keepNotes.size
        data.put("notes", JSONArray(keepNotes))
        val a = data.getJSONObject("aliases")
        a.keys().asSequence().toList().filter { k -> w.contains(k) || k.contains(w) || a.getString(k).lowercase().contains(w) }.forEach { a.remove(it); n++ }
        save()
        return n
    }

    @Synchronized fun recordWatched(title: String, kind: String?, year: Int?, season: Int? = null, episode: Int? = null) {
        val list = watched().filterNot { it.optString("title").equals(title, true) }.toMutableList()
        list.add(0, JSONObject().put("title", title).put("kind", kind).put("year", year).put("season", season).put("episode", episode)
            .put("at", System.currentTimeMillis()))
        data.put("watched", JSONArray(list.take(MAX_WATCHED)))
        save()
    }

    /** Replaces aliased phrases ("the ducks game" -> "Oregon Ducks game"), whole words only. */
    fun applyAliases(text: String): String = aliases().entries.sortedByDescending { it.key.length }.fold(text) { acc, (said, meant) ->
        acc.replace(Regex("(?i)(?<![a-z0-9])" + Regex.escape(said) + "(?![a-z0-9])"), meant)
    }

    /** The block Bonsai2 sees after its instructions (changes rarely, so it stays prefix-cached). */
    fun promptBlock(): String {
        val notes = notes(); val aliases = aliases(); val w = watched().take(8)
        if (notes.isEmpty() && aliases.isEmpty() && w.isEmpty()) return ""
        return buildString {
            append("About this household (use it to understand requests):\n")
            notes.forEach { append("- ").append(it).append('\n') }
            aliases.forEach { (k, v) -> append("- \"").append(k).append("\" means ").append(v).append('\n') }
            if (w.isNotEmpty()) append("Recently watched: ").append(w.joinToString("; ") { describe(it) }).append('\n')
        }.trim()
    }

    /** Words to prime Whisper with: titles this house watches and what its aliases mean. */
    fun hints(): List<String> = (watched().map { it.optString("title") } + aliases().values + aliases().keys)
        .filter { it.isNotBlank() }.distinct().take(30)

    fun toJson(): JSONObject = synchronized(this) { JSONObject(data.toString()) }

    private fun describe(o: JSONObject) = o.optString("title") +
        (if (o.has("season") && !o.isNull("season")) " S${o.optInt("season")}E${o.optInt("episode")}" else "") +
        (if (o.optString("kind") == "tv") " (show)" else "")

    private fun load(): JSONObject = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject()).apply {
        if (!has("aliases")) put("aliases", JSONObject())
        if (!has("notes")) put("notes", JSONArray())
        if (!has("watched")) put("watched", JSONArray())
    }

    private fun save() {
        runCatching { val tmp = File(file.path + ".tmp"); tmp.writeText(data.toString(2)); tmp.renameTo(file) }
            .onFailure { HeyLog.w("memory: save failed", it) }
    }

    private fun JSONArray?.strings(): List<String> = this?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()

    companion object {
        private const val MAX_WATCHED = 20
        @Volatile private var shared: Memory? = null
        fun get(ctx: Context): Memory = shared ?: synchronized(this) {
            shared ?: Memory(File(ctx.applicationContext.filesDir, "memory.json")).also { shared = it }
        }
    }
}

/**
 * One line of JSON per turn in files/turns.jsonl: what was heard, what it was understood as,
 * what happened. For finding out what actually went wrong ("what did Whisper hear?").
 */
object TurnLog {
    private const val MAX_BYTES = 2_000_000L

    @Synchronized fun add(ctx: Context, o: JSONObject) {
        runCatching {
            val f = File(ctx.applicationContext.filesDir, "turns.jsonl")
            if (f.length() > MAX_BYTES) f.renameTo(File(f.path + ".1"))
            f.appendText(o.put("ts", System.currentTimeMillis()).toString() + "\n")
        }.onFailure { HeyLog.w("turn log failed", it) }
    }

    fun tail(ctx: Context, n: Int): List<String> = runCatching {
        File(ctx.applicationContext.filesDir, "turns.jsonl").readLines().takeLast(n)
    }.getOrDefault(emptyList())
}
