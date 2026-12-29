package com.han.junyuyue

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.Executors

/** Shared live-subtitle state between capture service and UI. */
object SubtitleBus {
    @Volatile var original: String = ""
    @Volatile var translated: String = ""
    @Volatile var running: Boolean = false
    var listener: (() -> Unit)? = null
    fun publish(o: String, t: String) {
        original = o
        translated = t
        listener?.invoke()
    }
}

/** Floating subtitle window shown over other apps (video / game). Drag to move, long-press to close. */
class OverlayService : Service() {
    private var wm: WindowManager? = null
    private var view: TextView? = null
    private var params: WindowManager.LayoutParams? = null

    companion object {
        @Volatile var instance: OverlayService? = null
        fun update(text: String) {
            instance?.let { svc ->
                Handler(Looper.getMainLooper()).post { svc.view?.text = text }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val store = Store(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val alpha = (store.overlayAlpha.coerceIn(30, 100) * 255 / 100)
        val tv = TextView(this).apply {
            text = "君语悦字幕窗：等待字幕…（拖动移动，长按关闭）"
            setTextColor(Color.WHITE)
            textSize = store.fontSize.toFloat()
            setPadding(36, 24, 36, 24)
            setBackgroundColor(Color.argb(alpha, 20, 20, 30))
            gravity = Gravity.CENTER
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            y = 120
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        tv.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY; startX = lp.x; startY = lp.y; true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (ev.rawX - downX).toInt()
                    lp.y = startY - (ev.rawY - downY).toInt()
                    wm?.updateViewLayout(tv, lp)
                    true
                }
                else -> false
            }
        }
        tv.setOnLongClickListener {
            stopSelf()
            true
        }
        view = tv
        params = lp
        wm?.addView(tv, lp)
    }

    override fun onDestroy() {
        view?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        view = null
        if (instance == this) instance = null
        super.onDestroy()
    }
}

/**
 * Screen-capture OCR subtitle service: periodically captures the screen,
 * crops the user-selected subtitle region, OCRs it, translates, and shows
 * the result in the floating window. This is the mobile replacement for
 * LunaTranslator's desktop HOOK text extraction (mobile sandbox forbids
 * injecting into other apps).
 */
class CaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var lastText = ""
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra("resultCode", 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra("data", Intent::class.java)
        else intent?.getParcelableExtra("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundWithNotification()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(resultCode, data)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        virtualDisplay = projection?.createVirtualDisplay(
            "junyuyue", w, h, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, handler
        )
        SubtitleBus.running = true
        schedule()
        return START_NOT_STICKY
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel("subtitle", "实时字幕", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, "subtitle") else @Suppress("DEPRECATION") Notification.Builder(this)
        val notif = builder
            .setContentTitle("君语悦实时字幕运行中")
            .setContentText("正在识别屏幕字幕区域并翻译")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notif)
        }
    }

    private fun schedule() {
        handler.postDelayed({
            captureOnce()
            if (SubtitleBus.running) schedule()
        }, 2500)
    }

    private fun captureOnce() {
        if (busy) return
        val reader = imageReader ?: return
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return
        busy = true
        io.execute {
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * image.width
                val bmp = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888
                )
                bmp.copyPixelsFromBuffer(buffer)
                val store = Store(this)
                val top = (image.height * store.regionTop.coerceIn(0, 98) / 100)
                val bottom = (image.height * store.regionBottom.coerceIn(1, 100) / 100)
                val cropH = (bottom - top).coerceAtLeast(10)
                val cropped = Bitmap.createBitmap(bmp, 0, top, image.width, cropH)
                val recognizer = TextRecognition.getClient(
                    ChineseTextRecognizerOptions.Builder().build()
                )
                recognizer.process(InputImage.fromBitmap(cropped, 0))
                    .addOnSuccessListener { result ->
                        val text = result.text.replace("\n", " ").trim()
                        if (text.length >= 2 && text != lastText) {
                            lastText = text
                            io.execute {
                                val translated = try {
                                    Translator.translate(text, store.fromLang, store.toLang, store)
                                } catch (e: Exception) {
                                    "翻译失败：${e.message}"
                                }
                                val show = if (store.showOriginal) "$text\n$translated" else translated
                                OverlayService.update(show)
                                SubtitleBus.publish(text, translated)
                                if (store.autoCopy) copyToClipboard(this, translated)
                            }
                        }
                        busy = false
                    }
                    .addOnFailureListener { busy = false }
            } catch (_: Exception) {
                busy = false
            } finally {
                image.close()
            }
        }
    }

    override fun onDestroy() {
        SubtitleBus.running = false
        handler.removeCallbacksAndMessages(null)
        virtualDisplay?.release()
        projection?.stop()
        imageReader?.close()
        super.onDestroy()
    }
}

/** Shared voice-subtitle state between voice service and UI. */
object VoiceBus {
    @Volatile var heard: String = ""
    @Volatile var translated: String = ""
    @Volatile var running: Boolean = false
    var listener: (() -> Unit)? = null
    fun publish(h: String, t: String) {
        heard = h
        translated = t
        listener?.invoke()
    }
}

/**
 * Continuous voice-subtitle service: no on-screen subtitles, only foreign
 * audio. Listens with the microphone (speaker playback), recognizes each
 * sentence, auto-translates to the target language (Chinese by default),
 * shows it in the floating window, then automatically listens again.
 * Runs as a microphone foreground service so it keeps working after the
 * user switches to the movie/game app. Note: headphones = mic hears
 * nothing; recognition language follows Store.fromLang, "auto" requests
 * device language detection (API 33+) and falls back to English.
 */
class VoiceSubtitleService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var active = false
    @Volatile private var listening = false
    private var lastFinal = ""
    private var errorStreak = 0
    private var lastError = 0
    private var maxRms = -10f
    private var lastRmsShowAt = 0L
    private var onDeviceMode = false
    private var modeSwitches = 0
    private var langTagIndex = 0
    private var sessionStartedAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY
        active = true
        VoiceBus.running = true
        startForegroundWithNotification()
        tts = TextToSpeech(this) { }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            OverlayService.update("君语悦：这台手机没有语音识别服务，语音字幕用不了")
            stopSelf()
            return START_NOT_STICKY
        }
        createRecognizer()
        OverlayService.update("君语悦语音字幕：正在听声音…（外放电影声音，拖动移动，长按关闭）")
        handler.post { startListening() }
        handler.postDelayed(watchdog, 20000)
        return START_NOT_STICKY
    }

    private fun createRecognizer() {
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = if (onDeviceMode && Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        ) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        else SpeechRecognizer.createSpeechRecognizer(this)
        recognizer?.setRecognitionListener(listener)
        listening = false
    }

    /** 识别语言完整标签：旧版只传 en/ja 等短码，部分手机识别服务不认、直接没匹配。 */
    private fun langTags(fromLang: String): List<String> = when (fromLang) {
        "auto", "en" -> listOf("en-US", "en-GB", "en")
        "zh-CN" -> listOf("zh-CN", "zh")
        "ja" -> listOf("ja-JP", "ja")
        "ko" -> listOf("ko-KR", "ko")
        "fr" -> listOf("fr-FR", "fr")
        "de" -> listOf("de-DE", "de")
        "es" -> listOf("es-ES", "es")
        "ru" -> listOf("ru-RU", "ru")
        "it" -> listOf("it-IT", "it")
        "pt" -> listOf("pt-PT", "pt-BR", "pt")
        "ar" -> listOf("ar-SA", "ar")
        "th" -> listOf("th-TH", "th")
        "vi" -> listOf("vi-VN", "vi")
        else -> listOf(fromLang)
    }

    private fun errorName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "网络超时（识别服务连不上，检查网络/VPN）"
        SpeechRecognizer.ERROR_NETWORK -> "网络错误（识别服务连不上，检查网络/VPN）"
        SpeechRecognizer.ERROR_AUDIO -> "录音失败（麦克风被占用或被系统拦截）"
        SpeechRecognizer.ERROR_SERVER -> "识别服务器错误"
        SpeechRecognizer.ERROR_CLIENT -> "识别服务异常（已自动重建）"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没听到说话声"
        SpeechRecognizer.ERROR_NO_MATCH -> "听到了声音但没识别出文字"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别服务忙（已自动重试）"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "麦克风权限不足"
        12 -> "手机识别服务不支持这个语言"
        13 -> "这个语言的识别包还没下载"
        else -> "识别错误"
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel("voice", "语音字幕", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, "voice") else @Suppress("DEPRECATION") Notification.Builder(this)
        val notif = builder
            .setContentTitle("君语悦语音字幕运行中")
            .setContentText("正在听声音识别并翻译成字幕")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(2, notif)
        }
    }

    private fun startListening() {
        if (!active || listening) return
        val store = Store(this)
        val tags = langTags(store.fromLang)
        val tag = tags[langTagIndex.coerceIn(0, tags.size - 1)]
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            // 电影台词停顿多：放宽静音判定，别一句没说完就超时判没听清
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 8000L)
            if (store.fromLang == "auto" && Build.VERSION.SDK_INT >= 33 && !onDeviceMode) {
                putExtra("android.speech.extra.ENABLE_LANGUAGE_DETECTION", true)
            }
        }
        try {
            maxRms = -10f
            sessionStartedAt = System.currentTimeMillis()
            recognizer?.startListening(intent)
            listening = true
        } catch (_: Exception) {
            listening = false
            createRecognizer()
            scheduleRestart(1500)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!active) return
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, delayMs)
    }

    private val restartRunnable = Runnable { startListening() }

    /** 看门狗：识别服务卡死（20秒无任何回调）就重建再听，旧版会一直假装在听。 */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!active) return
            if (listening && System.currentTimeMillis() - sessionStartedAt > 25000) {
                createRecognizer()
                startListening()
            }
            handler.postDelayed(this, 20000)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            listening = false
            errorStreak = 0
            val text = results?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val detected = results?.getString("android.speech.extra.DETECTED_LANGUAGE")
            if (text.isNotEmpty() && text != lastFinal) {
                lastFinal = text
                translateAndShow(text, detected)
            }
            scheduleRestart(350)
        }

        override fun onPartialResults(partial: Bundle?) {
            val text = partial?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (text.isNotEmpty()) {
                errorStreak = 0
                VoiceBus.publish(text, VoiceBus.translated)
                OverlayService.update("听到的原文：$text")
            }
        }

        override fun onError(error: Int) {
            listening = false
            errorStreak++
            lastError = error
            val store = Store(this@VoiceSubtitleService)
            // 语言不支持/语言包没下：换下一个语言标签再试
            if ((error == 12 || error == 13) &&
                langTagIndex < langTags(store.fromLang).size - 1) {
                langTagIndex++
                errorStreak = 0
                OverlayService.update("君语悦语音字幕：换识别语言标签重试…")
                scheduleRestart(600)
                return
            }
            // 网络/语言类错误连错3次：切本机离线识别（不用网络），再不行切回
            if (errorStreak == 3 && modeSwitches < 2 &&
                (error == SpeechRecognizer.ERROR_NETWORK ||
                    error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                    error == 12 || error == 13) &&
                Build.VERSION.SDK_INT >= 31 &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(this@VoiceSubtitleService)
            ) {
                onDeviceMode = !onDeviceMode
                modeSwitches++
                errorStreak = 0
                createRecognizer()
                OverlayService.update(
                    if (onDeviceMode) "君语悦语音字幕：已切换本机离线识别，继续听…"
                    else "君语悦语音字幕：已切回系统识别服务，继续听…")
                scheduleRestart(800)
                return
            }
            // 服务忙/异常或连错6次：销毁重建识别器（旧版不重建会一直没听清）
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == SpeechRecognizer.ERROR_CLIENT || errorStreak % 6 == 0) {
                createRecognizer()
            }
            if (errorStreak == 3 || errorStreak == 6 || errorStreak == 9 ||
                errorStreak % 12 == 0) {
                val vol = if (maxRms > 2f) "麦克风有声音（音量${maxRms.toInt()}）"
                    else "麦克风几乎没声音（音量${maxRms.toInt()}），声音外放并调大"
                OverlayService.update(
                    "君语悦语音字幕：${errorName(error)}（错误码$error）。$vol；" +
                        "有字幕的视频用「实时字幕」框选字幕更准")
            }
            val delay = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 500L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1800L
                else -> if (errorStreak > 8) 3000L else 1200L
            }
            scheduleRestart(delay)
        }

        override fun onReadyForSpeech(params: Bundle?) {
            sessionStartedAt = System.currentTimeMillis()
        }
        override fun onBeginningOfSpeech() {
            sessionStartedAt = System.currentTimeMillis()
        }
        override fun onRmsChanged(rmsdB: Float) {
            if (rmsdB > maxRms) maxRms = rmsdB
            val now = System.currentTimeMillis()
            if (errorStreak >= 3 && now - lastRmsShowAt > 4000) {
                lastRmsShowAt = now
                OverlayService.update(
                    "君语悦语音字幕：正在听…麦克风音量${maxRms.toInt()}" +
                        "（${errorName(lastError)}，错误码$lastError）")
            }
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun translateAndShow(text: String, detectedLang: String?) {
        io.execute {
            val store = Store(this)
            val from = when {
                store.fromLang != "auto" -> store.fromLang
                !detectedLang.isNullOrBlank() ->
                    detectedLang.substringBefore('-').lowercase()
                else -> "auto"
            }
            val translated = try {
                Translator.translate(text, from, store.toLang, store)
            } catch (e: Exception) {
                "翻译失败：${e.message}"
            }
            val show = if (store.showOriginal) "$text\n$translated" else translated
            OverlayService.update(show)
            VoiceBus.publish(text, translated)
            SubtitleBus.publish(text, translated)
            store.addHistory(
                HistoryItem(text, translated, from, store.toLang, System.currentTimeMillis()))
            if (store.voiceAutoSpeak) {
                tts?.language = Langs.byCode(store.toLang).locale
                tts?.speak(translated, TextToSpeech.QUEUE_FLUSH, null, "junyuyue-voice")
            }
        }
    }

    override fun onDestroy() {
        active = false
        listening = false
        VoiceBus.running = false
        VoiceBus.listener?.invoke()
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.cancel() } catch (_: Exception) {}
        recognizer?.destroy()
        recognizer = null
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }
}

fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    cm.setPrimaryClip(android.content.ClipData.newPlainText("君语悦", text))
}
