package app.airplayer

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Resume positions, the recently played list and the few settings. */
object Store {
    /** One played file: where it stopped, how long it is and when it was last played. */
    data class Recent(val uri: String, val title: String, val pos: Long, val dur: Long, val at: Long = 0) {
        /** Stopped part-way: worth offering under "Continue watching". */
        val unfinished: Boolean get() = pos >= 30_000 && (dur <= 0 || pos <= dur * 97 / 100)
    }

    private const val MAX_RECENT = 300

    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("airplayer", Context.MODE_PRIVATE)

    fun recents(c: Context): List<Recent> {
        val out = ArrayList<Recent>()
        try {
            val a = JSONArray(prefs(c).getString("recent", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Recent(o.getString("u"), o.optString("t"), o.optLong("p"), o.optLong("d"), o.optLong("w")))
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun save(c: Context, list: List<Recent>) {
        val a = JSONArray()
        for (r in list) a.put(JSONObject().put("u", r.uri).put("t", r.title).put("p", r.pos).put("d", r.dur).put("w", r.at))
        prefs(c).edit().putString("recent", a.toString()).apply()
    }

    /** Remembers where playback of [uri] stopped and moves it to the top of the recent list. */
    fun remember(c: Context, uri: String, title: String, pos: Long, dur: Long) {
        val list = ArrayList(recents(c))
        list.removeAll { it.uri == uri }
        list.add(0, Recent(uri, title, pos, dur, System.currentTimeMillis()))
        while (list.size > MAX_RECENT) list.removeAt(list.size - 1)
        save(c, list)
    }

    fun forget(c: Context, uri: String) {
        val list = ArrayList(recents(c))
        if (list.removeAll { it.uri == uri }) save(c, list)
    }

    fun clear(c: Context) = save(c, emptyList())

    /** Position to resume from, or 0 when the file was finished, barely started or never played. */
    fun resumePos(c: Context, uri: String): Long {
        val r = recents(c).firstOrNull { it.uri == uri } ?: return 0
        return if (r.unfinished) r.pos else 0
    }
}

fun fmtTime(ms: Long): String {
    if (ms < 0) return "--:--"
    val s = ms / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%02d:%02d", m, sec)
}

fun fmtSize(b: Long): String = when {
    b >= 1L shl 30 -> String.format("%.2f GB", b / 1073741824.0)
    b >= 1L shl 20 -> String.format("%.0f MB", b / 1048576.0)
    else -> String.format("%.0f KB", b / 1024.0)
}
