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
    private var lastFinal = ""
    private var errorStreak = 0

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
        recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer?.setRecognitionListener(listener)
        OverlayService.update("君语悦语音字幕：正在听声音…（外放电影声音，拖动移动，长按关闭）")
        handler.post { startListening() }
        return START_NOT_STICKY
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
        if (!active) return
        val store = Store(this)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                if (store.fromLang == "auto") "en-US" else store.fromLang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            if (store.fromLang == "auto" && Build.VERSION.SDK_INT >= 33) {
                // Ask the device recognition service to detect the spoken
                // language itself (supported on some devices only).
                putExtra("android.speech.extra.ENABLE_LANGUAGE_DETECTION", true)
            }
        }
        try {
            recognizer?.startListening(intent)
        } catch (_: Exception) {
            scheduleRestart(1200)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!active) return
        handler.postDelayed({ startListening() }, delayMs)
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            errorStreak = 0
            val text = results?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            val detected = results?.getString("android.speech.extra.DETECTED_LANGUAGE")
            if (text.isNotEmpty() && text != lastFinal) {
                lastFinal = text
                translateAndShow(text, detected)
            }
            scheduleRestart(350)
        }

        override fun onPartialResults(partial: Bundle?) {
            val text = partial?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                VoiceBus.publish(text, VoiceBus.translated)
                OverlayService.update("听到的原文：$text")
            }
        }

        override fun onError(error: Int) {
            // 6=没听清超时 7=没匹配到语音：电影里很常见，自动接着听
            errorStreak++
            val delay = when {
                error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 400L
                errorStreak > 8 -> 4000L
                else -> 1200L
            }
            if (errorStreak == 9) {
                OverlayService.update(
                    "君语悦语音字幕：一直没听清，请把手机靠近音箱、声音外放，或在文本页选对识别语言")
            }
            scheduleRestart(delay)
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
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
