package app.aiyixia

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 一条观看记录：看的哪部、哪一集、看到哪里。 */
class Watched(val item: Api.Item, val epKey: String, val epName: String, val pos: Long, val dur: Long) {
    fun toJson(): JSONObject = JSONObject().put("item", item.toJson()).put("epKey", epKey).put("epName", epName).put("pos", pos).put("dur", dur)
}

/** 设置和观看记录。 */
class Store(ctx: Context) {
    private val sp = ctx.getSharedPreferences("tv", Context.MODE_PRIVATE)

    var speed: Float
        get() = sp.getFloat("speed", 1f)
        set(v) = sp.edit().putFloat("speed", v).apply()
    var skipAds: Boolean
        get() = sp.getBoolean("skipAds", true)
        set(v) = sp.edit().putBoolean("skipAds", v).apply()
    var autoNext: Boolean
        get() = sp.getBoolean("autoNext", true)
        set(v) = sp.edit().putBoolean("autoNext", v).apply()

    var history: List<Watched> = load()
        private set

    private fun load(): List<Watched> = runCatching {
        val a = JSONArray(sp.getString("history", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Watched(Api.itemOf(it.getJSONObject("item")), it.optString("epKey"), it.optString("epName"), it.optLong("pos"), it.optLong("dur"))
        }
    }.getOrDefault(emptyList())

    fun watched(key: String) = history.firstOrNull { it.item.key == key }

    fun remember(w: Watched) {
        history = (listOf(w) + history.filter { it.item.key != w.item.key }).take(40)
        sp.edit().putString("history", JSONArray(history.map { it.toJson() }).toString()).apply()
    }

    fun forget(key: String) {
        history = history.filter { it.item.key != key }
        sp.edit().putString("history", JSONArray(history.map { it.toJson() }).toString()).apply()
    }
}
