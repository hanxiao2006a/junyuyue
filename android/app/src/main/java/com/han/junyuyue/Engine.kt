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
    /** v1.1.4 结合上下文纠正翻译开关（默认开）：带前几段原文+译文给引擎 */
    var contextCorrect: Boolean
        get() = prefs.getBoolean("contextCorrect", true)
        set(v) = prefs.edit().putBoolean("contextCorrect", v).apply()
    /** 上下文带几段（1-5，默认3） */
    var contextCount: Int
        get() = prefs.getInt("contextCount", 3).coerceIn(1, 5)
        set(v) = prefs.edit().putInt("contextCount", v.coerceIn(1, 5)).apply()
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

    private fun llm(text: String, from: String, to: String, store: Store,
                    context: List<ContextPair> = emptyList()): String =
        LlmClient.translate(store, store.onlineProvider, text, from, to, context)

    /** Blocking call; run on IO dispatcher.
     *  Selected engine first, then every other free engine, so a blocked
     *  or quota-exhausted online engine never leaves the user with nothing. */
    fun translate(text: String, from: String, to: String, store: Store,
                  channel: String = "text"): String =
        translateMode(text, from, to, store, null, channel)

    /**
     * modeOverride: API/MCP 调用时临时指定 local/online，不改用户设置。
     * channel: 上下文通道（subtitle/voice/text/ocr/file/api/test），
     *          v1.1.4 结合上下文纠正：开关开时带该通道前几段给引擎，
     *          翻完自动记入；explicitContext 非空时用调用方给的前文
     *          （API 可传 context 数组），不读不写通道记忆。
     *          channel=test 不记上下文（测试连接不污染记忆）。
     */
    fun translateMode(text: String, from: String, to: String, store: Store,
                      modeOverride: String?, channel: String = "text",
                      explicitContext: List<ContextPair>? = null): String {
        val t = text.trim()
        if (t.isEmpty()) return ""
        val mode = modeOverride ?: store.modelMode
        val context: List<ContextPair> = when {
            !store.contextCorrect -> emptyList()
            explicitContext != null -> explicitContext.takeLast(store.contextCount)
            channel == "test" -> emptyList()
            else -> ContextMemory.get(channel, from, to, store.contextCount)
        }
        fun done(out: String): String {
            if (store.contextCorrect && explicitContext == null && channel != "test")
                ContextMemory.record(channel, from, to, t, out)
            return out
        }
        // 本地模型（默认）：本机离线翻译优先，失败自动线上兜底不报错；
        // 线上模型：在线翻译优先（大模型/Gemma按设置页引擎），失败本机兜底。
        if (mode == "online" && store.engine == "llm")
            return done(llm(t, from, to, store, context))
        if (mode == "online" && store.engine == "gemma")
            return done(GemmaLocal.translate(store.appContext, t, from, to, context))
        val order = if (mode == "online")
            when (store.engine) {
                "mymemory" -> listOf("mymemory", "google", "mlkit")
                "mlkit" -> listOf("mlkit", "google", "mymemory")
                else -> listOf("google", "mymemory", "mlkit")
            }
        else
            listOf("mlkit", "google", "mymemory")
        // 免费引擎上下文策略：前文拼接一起送翻再截本段（见TranslateContext），
        // 截取失败退回只翻本段，绝不把前文译文当本段结果。
        val joined = ContextCorrect.joinInput(context, t)
        val errors = mutableListOf<String>()
        for (eng in order) {
            try {
                fun run(input: String) = when (eng) {
                    "mlkit" -> mlkit(input, from, to)
                    "mymemory" -> myMemory(input, from, to)
                    else -> google(input, from, to)
                }
                if (joined != null) {
                    val extracted = try {
                        ContextCorrect.extractCurrent(run(joined), context.size)
                    } catch (_: Exception) { null }
                    if (!extracted.isNullOrBlank()) return done(extracted)
                }
                val out = run(t)
                if (out.isNotBlank()) return done(out)
                errors.add("$eng 无结果")
            } catch (e: Exception) {
                errors.add("$eng：${e.message}")
            }
        }
        throw Exception("全部引擎失败（${errors.joinToString("；")}）。请检查网络后重试")
    }
}
