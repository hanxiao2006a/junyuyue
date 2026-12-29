package com.han.junyuyue

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

data class Lang(val code: String, val name: String, val locale: Locale)

object Langs {
    val all = listOf(
        Lang("auto", "自动检测", Locale.CHINESE),
        Lang("zh-CN", "中文", Locale.SIMPLIFIED_CHINESE),
        Lang("en", "英语", Locale.US),
        Lang("ja", "日语", Locale.JAPANESE),
        Lang("ko", "韩语", Locale.KOREAN),
        Lang("fr", "法语", Locale.FRENCH),
        Lang("de", "德语", Locale.GERMAN),
        Lang("es", "西班牙语", Locale("es")),
        Lang("ru", "俄语", Locale("ru")),
        Lang("it", "意大利语", Locale.ITALIAN),
        Lang("pt", "葡萄牙语", Locale("pt")),
        Lang("ar", "阿拉伯语", Locale("ar")),
        Lang("th", "泰语", Locale("th")),
        Lang("vi", "越南语", Locale("vi"))
    )
    fun byCode(code: String): Lang = all.firstOrNull { it.code == code } ?: all[1]
    val targets: List<Lang> get() = all.filter { it.code != "auto" }
}

data class HistoryItem(
    val src: String, val dst: String, val from: String, val to: String,
    val time: Long, var fav: Boolean = false
)

class Store(ctx: Context) {
    val prefs: SharedPreferences = ctx.getSharedPreferences("junyuyue", Context.MODE_PRIVATE)

    var engine: String
        get() = prefs.getString("engine", "google") ?: "google"
        set(v) = prefs.edit().putString("engine", v).apply()
    var fromLang: String
        get() = prefs.getString("fromLang", "auto") ?: "auto"
        set(v) = prefs.edit().putString("fromLang", v).apply()
    var toLang: String
        get() = prefs.getString("toLang", "zh-CN") ?: "zh-CN"
        set(v) = prefs.edit().putString("toLang", v).apply()
    var apiKey: String
        get() = prefs.getString("apiKey", "") ?: ""
        set(v) = prefs.edit().putString("apiKey", v).apply()
    var apiBase: String
        get() = prefs.getString("apiBase", "https://api.deepseek.com/v1") ?: "https://api.deepseek.com/v1"
        set(v) = prefs.edit().putString("apiBase", v).apply()
    var apiModel: String
        get() = prefs.getString("apiModel", "deepseek-chat") ?: "deepseek-chat"
        set(v) = prefs.edit().putString("apiModel", v).apply()
    var fontSize: Int
        get() = prefs.getInt("fontSize", 18)
        set(v) = prefs.edit().putInt("fontSize", v).apply()
    var overlayAlpha: Int
        get() = prefs.getInt("overlayAlpha", 85)
        set(v) = prefs.edit().putInt("overlayAlpha", v).apply()
    var regionTop: Int
        get() = prefs.getInt("regionTop", 70)
        set(v) = prefs.edit().putInt("regionTop", v).apply()
    var regionBottom: Int
        get() = prefs.getInt("regionBottom", 95)
        set(v) = prefs.edit().putInt("regionBottom", v).apply()
    var autoCopy: Boolean
        get() = prefs.getBoolean("autoCopy", false)
        set(v) = prefs.edit().putBoolean("autoCopy", v).apply()
    var showOriginal: Boolean
        get() = prefs.getBoolean("showOriginal", true)
        set(v) = prefs.edit().putBoolean("showOriginal", v).apply()

    fun history(): MutableList<HistoryItem> {
        val raw = prefs.getString("history", "[]") ?: "[]"
        val out = mutableListOf<HistoryItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    HistoryItem(
                        o.optString("src"), o.optString("dst"),
                        o.optString("from"), o.optString("to"),
                        o.optLong("time"), o.optBoolean("fav")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun saveHistory(list: List<HistoryItem>) {
        val arr = JSONArray()
        list.take(500).forEach {
            arr.put(
                JSONObject().put("src", it.src).put("dst", it.dst)
                    .put("from", it.from).put("to", it.to)
                    .put("time", it.time).put("fav", it.fav)
            )
        }
        prefs.edit().putString("history", arr.toString()).apply()
    }

    fun addHistory(item: HistoryItem) {
        val list = history()
        list.removeAll { it.src == item.src && it.dst == item.dst }
        list.add(0, item)
        saveHistory(list)
    }
}

object Translator {
    private fun httpGet(urlStr: String): String {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 Junyuyue/1.0")
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = BufferedReader(InputStreamReader(stream, "UTF-8")).readText()
            if (code !in 200..299) throw Exception("网络错误 $code")
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun google(text: String, from: String, to: String): String {
        val q = URLEncoder.encode(text, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$from&tl=$to&dt=t&q=$q"
        val arr = JSONArray(httpGet(url))
        val segs = arr.getJSONArray(0)
        val sb = StringBuilder()
        for (i in 0 until segs.length()) {
            val seg = segs.getJSONArray(i)
            if (!seg.isNull(0)) sb.append(seg.getString(0))
        }
        return sb.toString()
    }

    private fun myMemory(text: String, from: String, to: String): String {
        val f = if (from == "auto") "en" else from
        val q = URLEncoder.encode(text, "UTF-8")
        val url = "https://api.mymemory.translated.net/get?q=$q&langpair=$f|$to"
        val obj = JSONObject(httpGet(url))
        return obj.getJSONObject("responseData").getString("translatedText")
    }

    private fun llm(text: String, from: String, to: String, store: Store): String {
        if (store.apiKey.isBlank()) throw Exception("请先在设置里填大模型 API Key")
        val base = store.apiBase.trimEnd('/')
        val conn = URL("$base/chat/completions").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer ${store.apiKey}")
        val fromName = Langs.byCode(from).name
        val toName = Langs.byCode(to).name
        val body = JSONObject()
            .put("model", store.apiModel)
            .put(
                "messages", JSONArray()
                    .put(
                        JSONObject().put("role", "system").put(
                            "content",
                            "你是专业翻译。把用户文本从${fromName}翻译成${toName}，只输出译文，不要解释，不要加引号。"
                        )
                    )
                    .put(JSONObject().put("role", "user").put("content", text))
            )
            .put("temperature", 0.2)
        try {
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = BufferedReader(InputStreamReader(stream, "UTF-8")).readText()
            if (code !in 200..299) throw Exception("大模型错误 $code：${resp.take(160)}")
            return JSONObject(resp).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content").trim()
        } finally {
            conn.disconnect()
        }
    }

    /** Blocking call; run on IO dispatcher. Falls back across free engines. */
    fun translate(text: String, from: String, to: String, store: Store): String {
        val t = text.trim()
        if (t.isEmpty()) return ""
        return when (store.engine) {
            "mymemory" -> try {
                myMemory(t, from, to)
            } catch (e: Exception) {
                google(t, from, to)
            }
            "llm" -> llm(t, from, to, store)
            else -> try {
                google(t, from, to)
            } catch (e: Exception) {
                myMemory(t, from, to)
            }
        }
    }
}
