package com.han.junyuyue

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * 朗读（TTS）统一封装，v1.0.9 修复「点朗读没声音也没提示」。
 *
 * 旧版病因（查实）：TextToSpeech 初始化回调是空的 {}，点朗读时引擎可能
 * 还没初始化完，speak() 直接返回 ERROR 被吞掉；setLanguage 的返回值
 * （缺语言包 LANG_MISSING_DATA / 不支持 LANG_NOT_SUPPORTED）从没检查，
 * 手机没装中文/日文语音包时就静默无声；也没有错误监听和音频焦点。
 *
 * 本封装：等初始化完成再播（未就绪先排队并提示）、逐语言检查可用性并
 * 给具体原因、长文本分句排队、申请音频焦点、播完/出错都回调。
 */
class TtsSpeaker(ctx: Context) {
    private val appCtx = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var ready = false
    @Volatile private var initFailed: String? = null
    private var pending: Triple<String, String, (Boolean, String) -> Unit>? = null
    private var tts: TextToSpeech? = null
    private var focusRequest: AudioFocusRequest? = null
    @Volatile private var lastCallback: ((Boolean, String) -> Unit)? = null

    init {
        tts = TextToSpeech(appCtx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ready = true
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) {
                        if (id?.startsWith("jyy-last") == true) {
                            abandonFocus()
                            lastCallback?.invoke(true, "朗读完成")
                        }
                    }
                    @Deprecated("deprecated")
                    override fun onError(id: String?) = onError(id, -1)
                    override fun onError(id: String?, code: Int) {
                        abandonFocus()
                        lastCallback?.invoke(false,
                            "朗读失败（错误码$code）：系统语音引擎播不出来，" +
                                "请到 设置→朗读（TTS）→打开系统TTS设置 检查默认引擎和语言包")
                    }
                })
                pending?.let { (text, code, cb) -> pending = null; speakNow(text, code, cb) }
            } else {
                initFailed = "系统语音引擎初始化失败（状态码$status）：手机可能没装TTS引擎，" +
                    "请到 设置→朗读（TTS）→打开系统TTS设置 安装/启用引擎（如讯飞、Google语音服务）"
                pending?.let { (_, _, cb) -> pending = null; cb(false, initFailed!!) }
            }
        }
    }

    /** 语言候选：先完整地区码，再退到语言码，提高命中率。 */
    private fun localeCandidates(code: String): List<Locale> = when (code) {
        "zh-CN", "zh" -> listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINESE, Locale("zh"))
        "en" -> listOf(Locale.US, Locale.ENGLISH, Locale.UK)
        "ja" -> listOf(Locale.JAPANESE, Locale.JAPAN, Locale("ja"))
        "auto" -> listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINESE)
        else -> listOf(Langs.byCode(code).locale, Locale(code.substringBefore('-')))
    }

    private fun requestFocus() {
        try {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= 26) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                    ).build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        } catch (_: Exception) { }
    }

    private fun abandonFocus() {
        try {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= 26) focusRequest?.let { am.abandonAudioFocusRequest(it) }
            else @Suppress("DEPRECATION") am.abandonAudioFocus(null)
        } catch (_: Exception) { }
    }

    /**
     * 朗读 text（code 为语言码 zh-CN/en/ja 等）。callback 在主线程回调：
     * 成功 (true,"正在朗读…/朗读完成")，失败 (false, 具体原因+怎么办)。
     */
    fun speak(text: String, code: String, callback: (Boolean, String) -> Unit) {
        val t = text.trim()
        if (t.isEmpty()) { callback(false, "没有可朗读的文字，先翻译出译文再点朗读"); return }
        initFailed?.let { callback(false, it); return }
        if (!ready) {
            pending = Triple(t, code, callback)
            callback(true, "语音引擎初始化中，马上朗读…（几秒没声请看设置→朗读）")
            // 兜底：8 秒还没就绪就报具体原因，不无限等
            main.postDelayed({
                if (pending != null) {
                    pending = null
                    callback(false, "语音引擎8秒还没初始化好：手机可能没装/没启用TTS引擎，" +
                        "请到 设置→朗读（TTS）→打开系统TTS设置 检查")
                }
            }, 8000)
            return
        }
        speakNow(t, code, callback)
    }

    private fun speakNow(text: String, code: String, callback: (Boolean, String) -> Unit) {
        val engine = tts
        if (engine == null) { callback(false, "语音引擎不存在，请重启App再试"); return }
        // 逐个候选语言试，检查 setLanguage 返回值（旧版没查，这是无声主因之一）
        var chosen: Locale? = null
        var lastResult = TextToSpeech.LANG_NOT_SUPPORTED
        for (loc in localeCandidates(code)) {
            val r = engine.isLanguageAvailable(loc)
            if (r >= TextToSpeech.LANG_AVAILABLE) {
                val set = engine.setLanguage(loc)
                if (set >= TextToSpeech.LANG_AVAILABLE) { chosen = loc; break }
                lastResult = set
            } else lastResult = r
        }
        if (chosen == null) {
            val langName = Langs.byCode(code).name
            val why = if (lastResult == TextToSpeech.LANG_MISSING_DATA)
                "手机缺${langName}语音包（LANG_MISSING_DATA）"
            else "手机的语音引擎不支持${langName}（LANG_NOT_SUPPORTED）"
            callback(false, "朗读不了：$why。请到 设置→朗读（TTS）→打开系统TTS设置，" +
                "在引擎里下载${langName}语音包，或换一个支持${langName}的引擎（如讯飞语音引擎）")
            return
        }
        lastCallback = callback
        requestFocus()
        // 长文本按句分段排队，避免超引擎单次长度上限被拒
        val chunks = splitChunks(text)
        var ok = true
        chunks.forEachIndexed { i, chunk ->
            val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val id = if (i == chunks.lastIndex) "jyy-last-$i" else "jyy-$i"
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            if (engine.speak(chunk, mode, params, id) != TextToSpeech.SUCCESS) ok = false
        }
        if (ok) callback(true, "正在朗读（${Langs.byCode(code).name}）…没声请调大媒体音量")
        else {
            abandonFocus()
            callback(false, "朗读被系统拒绝：请调大媒体音量，或到 设置→朗读（TTS）检查引擎")
        }
    }

    private fun splitChunks(text: String): List<String> {
        if (text.length <= 500) return listOf(text)
        val out = mutableListOf<String>()
        var cur = StringBuilder()
        for (part in text.split(Regex("(?<=[。！？.!?；;\\n])"))) {
            if (cur.length + part.length > 500 && cur.isNotEmpty()) {
                out.add(cur.toString()); cur = StringBuilder()
            }
            cur.append(part)
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out.ifEmpty { listOf(text.take(500)) }
    }

    fun stop() { try { tts?.stop() } catch (_: Exception) { }; abandonFocus() }
    fun shutdown() { stop(); try { tts?.shutdown() } catch (_: Exception) { }; tts = null }

    companion object {
        /** 打开系统TTS设置（文字转语音），打不开退到系统设置首页。 */
        fun openSystemTtsSettings(ctx: Context): Boolean {
            val intents = listOf(
                Intent("com.android.settings.TTS_SETTINGS"),
                Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS),
                Intent(android.provider.Settings.ACTION_SETTINGS)
            )
            for (i in intents) {
                try {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(i); return true
                } catch (_: Exception) { }
            }
            return false
        }
    }
}
