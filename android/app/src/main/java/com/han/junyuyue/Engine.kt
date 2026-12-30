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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions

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
    val appContext: Context = ctx.applicationContext
    val prefs: SharedPreferences = ctx.getSharedPreferences("junyuyue", Context.MODE_PRIVATE)

    var engine: String
        get() = prefs.getString("engine", "mlkit") ?: "mlkit"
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
    /** 按钮颜色编号 0–11（12种，设置里选，全App按钮生效） */
    var buttonColorIndex: Int
        get() = prefs.getInt("buttonColorIndex", 0).coerceIn(0, 11)
        set(v) = prefs.edit().putInt("buttonColorIndex", v.coerceIn(0, 11)).apply()
    /** 点击音效编号 0–11（12种，设置里选并试听） */
    var clickSoundIndex: Int
        get() = prefs.getInt("clickSoundIndex", 0).coerceIn(0, 11)
        set(v) = prefs.edit().putInt("clickSoundIndex", v.coerceIn(0, 11)).apply()
    var clickSoundOn: Boolean
        get() = prefs.getBoolean("clickSoundOn", true)
        set(v) = prefs.edit().putBoolean("clickSoundOn", v).apply()
    /** Gemma本地模型下载地址（可改） */
    var gemmaUrl: String
        get() = prefs.getString("gemmaUrl", GemmaLocal.DEFAULT_URL) ?: GemmaLocal.DEFAULT_URL
        set(v) = prefs.edit().putString("gemmaUrl", v).apply()
    /** Hugging Face Token（下载Gemma gated模型时用，可空） */
    var gemmaHfToken: String
        get() = prefs.getString("gemmaHfToken", "") ?: ""
        set(v) = prefs.edit().putString("gemmaHfToken", v).apply()
    /** 语音字幕译文自动朗读 */
    var voiceAutoSpeak: Boolean
        get() = prefs.getBoolean("voiceAutoSpeak", false)
        set(v) = prefs.edit().putBoolean("voiceAutoSpeak", v).apply()
    /** 语音识别引擎：offline=自带离线模型（推荐，不报错误码12）/ system=系统识别服务多路线兜底 */
    var voiceEngine: String
        get() = prefs.getString("voiceEngine", "offline") ?: "offline"
        set(v) = prefs.edit().putString("voiceEngine", v).apply()
    /**
     * 模型选择（Han 拍板）：local=本地模型（默认，离线Vosk识别+本机离线翻译，
     * 流畅断网可用）/ online=线上模型（系统/在线识别+在线翻译，本地不理想时切）。
     * 切换即时生效、重启保留；与 voiceEngine 同步（local<->offline，online<->system）。
     */
    var modelMode: String
        get() = prefs.getString("modelMode", "local") ?: "local"
        set(v) {
            prefs.edit().putString("modelMode", v)
                .putString("voiceEngine", if (v == "online") "system" else "offline")
                .apply()
        }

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
        fun code(c: String) = when (c) { "zh-CN" -> "zh"; "auto" -> detectLang(text); else -> c }
        val q = URLEncoder.encode(text, "UTF-8")
        val pair = URLEncoder.encode("${code(from)}|${code(to)}", "UTF-8")
        val url = "https://api.mymemory.translated.net/get?q=$q&langpair=$pair"
        val obj = JSONObject(httpGet(url))
        val out = obj.getJSONObject("responseData").getString("translatedText")
        if (out.contains("MYMEMORY WARNING") || out.contains("QUERY LENGTH LIMIT"))
            throw Exception("MyMemory免费额度已用完")
        return out
    }

    /** Heuristic source-language detection for auto mode. */
    fun detectLang(text: String): String {
        var han = 0; var kana = 0; var hangul = 0; var cyr = 0; var arab = 0; var thai = 0
        for (ch in text) when (ch.code) {
            in 0x4E00..0x9FFF -> han++
            in 0x3040..0x30FF -> kana++
            in 0xAC00..0xD7AF -> hangul++
            in 0x0400..0x04FF -> cyr++
            in 0x0600..0x06FF -> arab++
            in 0x0E00..0x0E7F -> thai++
        }
        return when {
            kana > 0 -> "ja"; hangul > 0 -> "ko"; thai > 0 -> "th"
            arab > 0 -> "ar"; cyr > 0 -> "ru"; han > 0 -> "zh-CN"; else -> "en"
        }
    }

    /** On-device ML Kit translation. First use per language pair downloads
     *  a ~30MB model (needs network once); afterwards fully offline,
     *  no API key, no quota. This is the reliable default engine. */
    private fun mlkit(text: String, from: String, to: String): String {
        val srcCode = if (from == "auto") detectLang(text) else from
        val src = TranslateLanguage.fromLanguageTag(srcCode)
            ?: throw Exception("本机引擎不支持源语言 $srcCode")
        val dst = TranslateLanguage.fromLanguageTag(to)
            ?: throw Exception("本机引擎不支持目标语言 $to")
        if (src == dst) return text
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(src).setTargetLanguage(dst).build()
        val client = Translation.getClient(options)
        try {
            val latch = CountDownLatch(1)
            var result: String? = null
            var error: Exception? = null
            client.downloadModelIfNeeded(DownloadConditions.Builder().build())
                .addOnSuccessListener {
                    client.translate(text)
                        .addOnSuccessListener { result = it; latch.countDown() }
                        .addOnFailureListener { error = it; latch.countDown() }
                }
                .addOnFailureListener { error = it; latch.countDown() }
            if (!latch.await(180, TimeUnit.SECONDS))
                throw Exception("本机模型下载超时，请检查网络后重试（只需下载一次）")
            error?.let { throw Exception("本机翻译失败：${it.message}") }
            val out = result?.trim().orEmpty()
            if (out.isEmpty()) throw Exception("本机翻译无结果")
            return out
        } finally {
            client.close()
        }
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

    /** Blocking call; run on IO dispatcher.
     *  Selected engine first, then every other free engine, so a blocked
     *  or quota-exhausted online engine never leaves the user with nothing. */
    fun translate(text: String, from: String, to: String, store: Store): String =
        translateMode(text, from, to, store, null)

    /** modeOverride: API/MCP 调用时临时指定 local/online，不改用户设置。 */
    fun translateMode(text: String, from: String, to: String, store: Store,
                      modeOverride: String?): String {
        val t = text.trim()
        if (t.isEmpty()) return ""
        val mode = modeOverride ?: store.modelMode
        // 本地模型（默认）：本机离线翻译优先，失败自动线上兜底不报错；
        // 线上模型：在线翻译优先（大模型/Gemma按设置页引擎），失败本机兜底。
        if (mode == "online" && store.engine == "llm")
            return llm(t, from, to, store)
        if (mode == "online" && store.engine == "gemma")
            return GemmaLocal.translate(store.appContext, t, from, to)
        val order = if (mode == "online")
            listOf("google", "mymemory", "mlkit")
        else
            listOf("mlkit", "google", "mymemory")
        val errors = mutableListOf<String>()
        for (eng in order) {
            try {
                val out = when (eng) {
                    "mlkit" -> mlkit(t, from, to)
                    "mymemory" -> myMemory(t, from, to)
                    else -> google(t, from, to)
                }
                if (out.isNotBlank()) return out
                errors.add("$eng 无结果")
            } catch (e: Exception) {
                errors.add("$eng：${e.message}")
            }
        }
        throw Exception("全部引擎失败（${errors.joinToString("；")}）。请检查网络后重试")
    }
}
