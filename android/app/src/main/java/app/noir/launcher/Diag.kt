package app.noir.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * A small rolling log of what NOIR's launcher did (start, sleep/wake, intro, crashes of the page's
 * renderer, memory warnings), kept on the device so a problem like a black screen can be traced
 * afterwards. Shown in Settings → System → Diagnostics, merged with the page's own log.
 */
object Diag {
    private const val MAX = 150
    private var ctx: Context? = null

    fun init(c: Context) { ctx = c.applicationContext }

    @Synchronized
    fun log(event: String, detail: String = "") {
        val c = ctx ?: return
        val prefs = c.getSharedPreferences("noir.diag", Context.MODE_PRIVATE)
        val list = try { JSONArray(prefs.getString("events", "[]")) } catch (_: Exception) { JSONArray() }
        list.put(JSONObject().put("t", System.currentTimeMillis()).put("src", "launcher").put("e", event).put("d", detail))
        val trimmed = JSONArray()
        for (i in maxOf(0, list.length() - MAX) until list.length()) trimmed.put(list.get(i))
        prefs.edit().putString("events", trimmed.toString()).apply()
    }

    fun events(): String = ctx?.getSharedPreferences("noir.diag", Context.MODE_PRIVATE)?.getString("events", "[]") ?: "[]"
}
