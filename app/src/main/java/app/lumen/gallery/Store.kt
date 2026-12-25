package app.lumen.gallery

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Everything the app remembers itself: albums made here, hidden items and settings. */
object Store {
    lateinit var prefs: SharedPreferences
    private lateinit var file: File

    class Album(var name: String, val ids: LinkedHashSet<Long>)

    val albums = ArrayList<Album>()
    val hidden = HashSet<Long>()

    fun init(c: Context) {
        if (::prefs.isInitialized) return
        prefs = c.getSharedPreferences("p", Context.MODE_PRIVATE)
        file = File(c.filesDir, "library.json")
        runCatching {
            if (!file.exists()) return
            val o = JSONObject(file.readText())
            o.getJSONArray("hidden").longs(hidden)
            val a = o.getJSONArray("albums")
            for (i in 0 until a.length()) a.getJSONObject(i).let { albums.add(Album(it.getString("name"), LinkedHashSet<Long>().also { s -> it.getJSONArray("ids").longs(s) })) }
        }
    }

    private fun JSONArray.longs(to: MutableCollection<Long>) { for (i in 0 until length()) to.add(getLong(i)) }

    fun save() {
        val o = JSONObject().put("hidden", JSONArray(hidden)).put("albums", JSONArray().apply {
            albums.forEach { put(JSONObject().put("name", it.name).put("ids", JSONArray(it.ids))) }
        })
        val tmp = File(file.path + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(file)
    }
}
