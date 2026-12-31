package com.novel.reader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class HistoryItem(val url: String, val title: String, val index: Int, val total: Int, val time: Long)

/** Chapters you've listened to, newest first, with the paragraph you reached. */
object History {
    private const val KEY = "history"
    private const val MAX = 300

    fun load(ctx: Context): List<HistoryItem> {
        val raw = ctx.getSharedPreferences("reader", Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                HistoryItem(o.getString("u"), o.optString("t"), o.optInt("i"), o.optInt("n"), o.optLong("d"))
            }
        }.getOrDefault(emptyList())
    }

    fun save(ctx: Context, item: HistoryItem) {
        val list = listOf(item) + load(ctx).filter { it.url != item.url }
        val arr = JSONArray()
        list.take(MAX).forEach {
            arr.put(JSONObject().put("u", it.url).put("t", it.title).put("i", it.index).put("n", it.total).put("d", it.time))
        }
        ctx.getSharedPreferences("reader", Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences("reader", Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
