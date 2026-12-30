package com.han.junyuyue

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.concurrent.Executors
import kotlin.math.sqrt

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
                    try { wm?.updateViewLayout(tv, lp) } catch (_: Exception) {}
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
        // v1.1.1: permission may be revoked / fullscreen transition may reject
        // the window; never crash, report and stop cleanly.
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            SubtitleBus.publish("", "悬浮窗权限没开：设置→应用→君语悦→悬浮窗，允许后重试")
            stopSelf(); return
        }
        try { wm?.addView(tv, lp) } catch (e: Exception) {
            SubtitleBus.publish("", "悬浮窗打开失败：${e.message}，请重开悬浮窗权限后重试")
            stopSelf()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Fullscreen/landscape switch: keep window attached, clamp offset.
        val tv = view ?: return; val lp = params ?: return
        lp.x = 0; if (lp.y < 0) lp.y = 0
        try { wm?.updateViewLayout(tv, lp) } catch (_: Exception) {}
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

    // v1.1.1 whole-screen crash fix. Root causes on targetSdk 35 /
    // Android 14+: (1) createVirtualDisplay throws SecurityException if
    // MediaProjection.Callback was not registered first -- single-app
    // capture can take a different path, whole-screen hits it every
    // time; (2) foreground service (mediaProjection type) must be
    // running before getMediaProjection/createVirtualDisplay;
    // (3) full-resolution ImageReader (e.g. 1440x3200 RGBA) plus a
    // full-size bitmap copy every 2.5s risks OOM in fullscreen video.
    // Fix order: startForeground -> getMediaProjection ->
    // registerCallback -> createVirtualDisplay at capped resolution,
    // everything guarded: report reason in overlay, never crash.
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            SubtitleBus.running = false
            OverlayService.update("君语悦实时字幕：录屏已被系统停止，重新点开始实时字幕并选整个屏幕")
            stopSelf()
        }
    }
    @Volatile private var captureW = 0
    @Volatile private var captureH = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (SubtitleBus.running && projection != null) return START_NOT_STICKY
        val resultCode = intent?.getIntExtra("resultCode", 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra("data", Intent::class.java)
        else intent?.getParcelableExtra("data")
        if (data == null || resultCode == 0) {
            OverlayService.update("君语悦实时字幕：没拿到录屏授权，重新点开始并选整个屏幕")
            stopSelf()
            return START_NOT_STICKY
        }
        return try {
            startForegroundWithNotification()
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("系统没返回录屏会话")
            projection = proj
            proj.registerCallback(projectionCallback, handler)
            val (w, h, dpi) = cappedDisplaySize()
            captureW = w; captureH = h
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            virtualDisplay = proj.createVirtualDisplay(
                "junyuyue", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, handler
            ) ?: throw IllegalStateException("虚拟显示创建失败")
            SubtitleBus.running = true
            // v1.1.2 全文记录：从开始实时字幕起自动记录每一段
            val st0 = Store(this)
            TranscriptStore.start(this, "实时字幕", st0.fromLang, st0.toLang)
            schedule()
            START_NOT_STICKY
        } catch (e: Throwable) {
            SubtitleBus.running = false
            OverlayService.update(
                "君语悦实时字幕启动失败（没闪退）：${e.javaClass.simpleName} ${e.message ?: ""}。" +
                    "请确认选整个屏幕、悬浮窗权限已开，再点开始重试")
            cleanupCapture()
            stopSelf()
            START_NOT_STICKY
        }
    }

    /** Real display size capped to 1600 wide (v1.1.2 OCR accuracy:
     *  1280 made subtitle glyphs too small to read reliably; 1600 is
     *  still far below full-res OOM territory): OCR only needs subtitle
     *  region; full-res RGBA frames in fullscreen video OOM-crash. */
    private fun cappedDisplaySize(): Triple<Int, Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(metrics)
        var w = metrics.widthPixels.coerceAtLeast(2)
        var h = metrics.heightPixels.coerceAtLeast(2)
        val maxSide = 1600
        if (maxOf(w, h) > maxSide) {
            val scale = maxSide.toFloat() / maxOf(w, h)
            w = (w * scale).toInt().coerceAtLeast(2)
            h = (h * scale).toInt().coerceAtLeast(2)
        }
        // VirtualDisplay/ImageReader prefer even dimensions.
        if (w % 2 == 1) w--; if (h % 2 == 1) h--
        return Triple(w, h, metrics.densityDpi.coerceAtLeast(1))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Entering/leaving fullscreen rotates/resizes the display:
        // resize virtual display + swap ImageReader instead of keeping
        // stale portrait dimensions (crash/garbage frames).
        val proj = projection ?: return
        if (!SubtitleBus.running) return
        try {
            val (w, h, dpi) = cappedDisplaySize()
            if (w == captureW && h == captureH) return
            val oldReader = imageReader
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            imageReader = reader; captureW = w; captureH = h
            virtualDisplay?.resize(w, h, dpi)
            virtualDisplay?.surface = reader.surface
            oldReader?.close()
        } catch (e: Throwable) {
            OverlayService.update("君语悦实时字幕：全屏切换适配失败（没闪退）：${e.message}，退出全屏或重新开始字幕")
        }
    }

    private fun cleanupCapture() {
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { projection?.unregisterCallback(projectionCallback) } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        projection = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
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
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else startForeground(1, notif)
        } catch (e: Throwable) {
            // Android 14+ can reject typed FGS if consent state changed;
            // surface it instead of crashing the whole app.
            throw IllegalStateException("前台服务启动被系统拒绝：${e.message}")
        }
    }

    private fun schedule() {
        handler.postDelayed({
            captureOnce()
            if (SubtitleBus.running) schedule()
        }, 1800)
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
                if (image.planes.isEmpty()) { busy = false; return@execute }
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = (rowStride - pixelStride * image.width).coerceAtLeast(0)
                val bmp = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888
                )
                bmp.copyPixelsFromBuffer(buffer)
                val store = Store(this)
                val top = (image.height * store.regionTop.coerceIn(0, 98) / 100)
                val bottom = (image.height * store.regionBottom.coerceIn(1, 100) / 100)
                val cropH = (bottom - top).coerceAtLeast(10)
                val safeTop = top.coerceIn(0, (image.height - 1).coerceAtLeast(0))
                val safeH = cropH.coerceAtMost(image.height - safeTop).coerceAtLeast(1)
                val cropped = Bitmap.createBitmap(bmp, 0, safeTop, image.width, safeH)
                // v1.1.2 OCR accuracy: language-matched recognizer
                // (Latin/Japanese/Chinese, auto votes), upscale +
                // enhanced variants voted by confidence, noise lines
                // filtered, text cleaned -- see OcrEngine.
                val ocr = kotlinx.coroutines.runBlocking {
                    OcrEngine.recognize(cropped, store.fromLang)
                }
                var text = ocr.text.replace("\n", " ").trim()
                // Multi-frame merge: consecutive frames of the same
                // subtitle often differ by a dropped/extra word; when
                // very similar keep the more complete reading instead
                // of flickering to the worse one.
                if (text.length >= 2 && lastText.isNotEmpty() && text != lastText &&
                    OcrEngine.similarity(text, lastText) > 0.75 &&
                    text.count { it.isLetterOrDigit() } <
                    lastText.count { it.isLetterOrDigit() }) {
                    text = lastText
                }
                if (text.length >= 2 && text != lastText) {
                    lastText = text
                    val translated = try {
                        Translator.translate(text, store.fromLang, store.toLang, store, "subtitle")
                    } catch (e: Exception) {
                        "翻译失败：${e.message}"
                    }
                    val show = if (store.showOriginal) "$text\n$translated" else translated
                    OverlayService.update(show)
                    SubtitleBus.publish(text, translated)
                    TranscriptStore.append(this, text, translated,
                        store.fromLang, store.toLang)
                    if (store.autoCopy) copyToClipboard(this, translated)
                }
                busy = false
            } catch (_: Throwable) {
                busy = false
            } finally {
                image.close()
            }
        }
    }

    override fun onDestroy() {
        SubtitleBus.running = false
        TranscriptStore.finish(this)
        handler.removeCallbacksAndMessages(null)
        cleanupCapture()
        try { io.shutdownNow() } catch (_: Throwable) {}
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
 * Continuous voice-subtitle service v1.0.6: multi-route fallback.
 * Error 12 (ERROR_LANGUAGE_NOT_SUPPORTED) means the *current* recognition
 * service cannot use the requested language, so retrying the same service
 * with another tag loops forever (Han's OPPO screenshot). This version:
 *  1) enumerates every RecognitionService on the phone,
 *  2) on API 33+ asks each service checkRecognitionSupport() first and
 *     skips tags the service itself reports unsupported,
 *  3) tries routes in order: each service x primary tag, on-device
 *     recognizer, tag variants (en-US/en_US/en/en-GB), no-language last;
 *     language errors advance to the next route immediately, transient
 *     errors get at most 2 attempts per route, total routes capped at 12,
 *  4) shows the current route/service/language in the overlay and, if all
 *     routes fail, lists every route tried with its error code and stops
 *     instead of looping.
 */
class VoiceSubtitleService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var recognizer: SpeechRecognizer? = null
    private var tts: TtsSpeaker? = null
    @Volatile private var active = false
    @Volatile private var listening = false
    private var lastFinal = ""
    private var sessionStartedAt = 0L

    // ---- route state ----
    private data class SvcInfo(
        val component: ComponentName?,
        val label: String,
        var supportedTags: List<String> = emptyList(),
        var unsupportedPrimary: Boolean = false,
        var supportNote: String = "未查询"
    )
    private data class Route(
        val label: String,
        val component: ComponentName?,
        val onDevice: Boolean,
        val tag: String? // null = don't send language extra (system default)
    )
    private var services: List<SvcInfo> = emptyList()
    private var routes: List<Route> = emptyList()
    private var routeIndex = 0
    private var routeAttempts = 0
    private var routeLocked = false
    private val routeFailures = mutableListOf<String>()
    private var probeCycles = 0
    private var downloadTriggered = false

    // ---- microphone level: rmsdB typical scale is about -2 (silence
    // floor) .. +10 (loud), 0 = ambient noise floor. v1.0.5 initialised
    // maxRms=-10 and reported it as "almost no sound" even when the
    // service never called onRmsChanged at all -- that was a false alarm.
    private var maxRms: Float? = null
    private var lastError = 0
    private var lastRmsShowAt = 0L

    // ---- 离线模型路线（v1.0.7 起默认，v1.0.8 加日文）：AudioRecord 采集 → Vosk 本机识别
    // → 断句出原文 → 现有翻译引擎 → 悬浮窗。不依赖系统识别服务，
    // OPPO 默认服务不支持英语报错误码12的问题在这条路线不存在。
    @Volatile private var voskRunning = false
    private var voskThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var voskModel: Model? = null
    private var voskRecognizer: Recognizer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY
        active = true
        VoiceBus.running = true
        // v1.1.2 全文记录：从开始语音翻译起自动记录每一段
        val st1 = Store(this)
        TranscriptStore.start(this, "语音翻译", st1.fromLang, st1.toLang)
        startForegroundWithNotification()
        tts = TtsSpeaker(this)
        // 离线模型路线优先（默认）：模型已下载且语言有模型就走本机识别，
        // 不碰系统识别服务；没模型/其他语言才落回系统多路线兜底。
        val store0 = Store(this)
        val offlineLang = VoskModels.langFor(store0.fromLang)
        if (store0.modelMode == "local" && offlineLang != null &&
            (VoskModels.installedDir(this, offlineLang) != null ||
                VoskModels.hasBundled(this, offlineLang))) {
            OverlayService.update(
                "君语悦语音字幕：离线模型加载中（${VoskModels.installedLabel(this, offlineLang)}），" +
                    "不依赖系统识别服务，声音外放调大…")
            startVosk(offlineLang)
            return START_NOT_STICKY
        }
        if (store0.modelMode == "local" && offlineLang != null) {
            OverlayService.update(
                "君语悦语音字幕：本地模型还没就绪，先用线上识别顶着。" +
                    "回君语悦语音页点对应语言下载按钮修复（英语/中文/日文），之后断网也能识别、不报错误码12。")
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            OverlayService.update("君语悦：这台手机没有语音识别服务，语音字幕用不了")
            stopSelf()
            return START_NOT_STICKY
        }
        OverlayService.update("君语悦语音字幕：正在查这台手机有哪些识别服务、支持哪些语言…")
        handler.post { probeAndStart() }
        handler.postDelayed(watchdog, 20000)
        return START_NOT_STICKY
    }

    /**
     * 离线识别主循环（后台线程）：16kHz 单声道采集，Vosk 流式解码，
     * 中间结果实时上悬浮窗，断句（静音端点）出整句原文后翻译，
     * 自动接着听下一句。音量用真实 PCM 计算，不误报。
     */
    private fun startVosk(lang: String) {
        voskRunning = true
        voskThread = Thread {
            try {
                val dir = VoskModels.ensureInstalled(this, lang) { msg ->
                    OverlayService.update("君语悦语音字幕：$msg")
                } ?: throw Exception("离线模型不见了，回语音页重新下载")
                val model = Model(dir.absolutePath)
                voskModel = model
                val rec = Recognizer(model, 16000f)
                voskRecognizer = rec
                val minBuf = AudioRecord.getMinBufferSize(
                    16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) throw Exception("麦克风初始化失败（缓冲区大小$minBuf）")
                @Suppress("MissingPermission")
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 16000 * 2))
                if (recorder.state != AudioRecord.STATE_INITIALIZED)
                    throw Exception("麦克风打不开：可能被其他App占用，或没给君语悦麦克风权限")
                audioRecord = recorder
                recorder.startRecording()
                OverlayService.update(
                    "君语悦语音字幕：离线模型正在听（${VoskModels.installedLabel(this, lang)}），" +
                        "${mediaVolumeText()}，声音外放（戴耳机听不到）")
                val buffer = ShortArray(4000) // 0.25秒一块
                var lastPartial = ""
                var lastPartialAt = 0L
                var lastLevelAt = 0L
                var heardAnySound = false
                val startedAt = System.currentTimeMillis()
                while (voskRunning && active) {
                    val n = recorder.read(buffer, 0, buffer.size)
                    if (n < 0) throw Exception("麦克风读取失败（错误码$n），可能被系统拦截")
                    if (n == 0) continue
                    // 真实音量：PCM 均方根，0=静音，越大越响
                    var sum = 0.0
                    for (i in 0 until n) sum += buffer[i].toDouble() * buffer[i]
                    val rms = sqrt(sum / n)
                    if (rms > 300) heardAnySound = true
                    val now = System.currentTimeMillis()
                    if (!heardAnySound && now - startedAt > 15000 &&
                        now - lastLevelAt > 10000) {
                        lastLevelAt = now
                        OverlayService.update(
                            "君语悦语音字幕：离线模型在听，但麦克风几乎没收到声音。" +
                                "${mediaVolumeText()}，把外放调大、手机靠近音箱；" +
                                "小窗播放系统可能压低音量，建议全屏。戴耳机听不到。")
                    }
                    val endpoint = rec.acceptWaveForm(buffer, n)
                    if (endpoint) {
                        val text = try {
                            JSONObject(rec.result).optString("text").trim()
                        } catch (_: Exception) { "" }
                        lastPartial = ""
                        if (text.isNotEmpty() && text != lastFinal) {
                            lastFinal = text
                            translateAndShow(text, lang)
                        }
                    } else if (now - lastPartialAt > 500) {
                        lastPartialAt = now
                        val partial = try {
                            JSONObject(rec.partialResult).optString("partial").trim()
                        } catch (_: Exception) { "" }
                        if (partial.isNotEmpty() && partial != lastPartial) {
                            lastPartial = partial
                            VoiceBus.publish(partial, VoiceBus.translated)
                            OverlayService.update("听到的原文：$partial")
                        }
                    }
                }
                // 停止时把最后一句残留结果也翻出来，不丢句
                try {
                    val tail = JSONObject(rec.finalResult).optString("text").trim()
                    if (tail.isNotEmpty() && tail != lastFinal) {
                        lastFinal = tail
                        translateAndShow(tail, lang)
                    }
                } catch (_: Exception) {}
            } catch (e: Exception) {
                if (voskRunning && active) {
                    OverlayService.update(
                        "君语悦语音字幕：离线模型出错已停止——${e.message}。" +
                            "可回语音页点「测试识别」检查模型，或切到「系统识别」再试。")
                    VoiceBus.publish("", "离线模型出错：${e.message}")
                    handler.postDelayed({ stopSelf() }, 1500)
                }
            } finally {
                stopVoskResources()
            }
        }.apply { name = "junyuyue-vosk"; start() }
    }

    private fun stopVoskResources() {
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { voskRecognizer?.close() } catch (_: Exception) {}
        voskRecognizer = null
        try { voskModel?.close() } catch (_: Exception) {}
        voskModel = null
    }

    /** 识别语言标签变体：完整标签、underscore 写法、短码依次试，每种有限次。 */
    private fun langTags(fromLang: String): List<String> = when (fromLang) {
        "auto", "en" -> listOf("en-US", "en_US", "en", "en-GB")
        "zh-CN" -> listOf("zh-CN", "zh_CN", "zh")
        "ja" -> listOf("ja-JP", "ja_JP", "ja")
        "ko" -> listOf("ko-KR", "ko_KR", "ko")
        "fr" -> listOf("fr-FR", "fr_FR", "fr")
        "de" -> listOf("de-DE", "de_DE", "de")
        "es" -> listOf("es-ES", "es_ES", "es")
        "ru" -> listOf("ru-RU", "ru_RU", "ru")
        "it" -> listOf("it-IT", "it_IT", "it")
        "pt" -> listOf("pt-PT", "pt-BR", "pt")
        "ar" -> listOf("ar-SA", "ar")
        "th" -> listOf("th-TH", "th")
        "vi" -> listOf("vi-VN", "vi")
        else -> listOf(fromLang)
    }

    private fun errorName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "网络超时"
        SpeechRecognizer.ERROR_NETWORK -> "网络错误"
        SpeechRecognizer.ERROR_AUDIO -> "录音失败（麦克风被占用或被系统拦截）"
        SpeechRecognizer.ERROR_SERVER -> "识别服务器错误"
        SpeechRecognizer.ERROR_CLIENT -> "识别服务异常"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没听到说话声"
        SpeechRecognizer.ERROR_NO_MATCH -> "听到了声音但没识别出文字"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别服务忙"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "麦克风权限不足"
        12 -> "该识别服务不支持这个语言"
        13 -> "语言支持但识别包还没下载"
        14 -> "该服务不允许查询语言支持"
        -1 -> "识别服务卡死无回调"
        else -> "识别错误"
    }

    private fun enumerateServices(): List<SvcInfo> {
        val pm = packageManager
        val intent = Intent("android.speech.RecognitionService")
        val resolved = try {
            if (Build.VERSION.SDK_INT >= 33)
                pm.queryIntentServices(intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            else @Suppress("DEPRECATION") pm.queryIntentServices(intent, PackageManager.MATCH_ALL)
        } catch (_: Exception) { emptyList() }
        val list = resolved.mapNotNull { ri ->
            val si = ri.serviceInfo ?: return@mapNotNull null
            SvcInfo(
                ComponentName(si.packageName, si.name),
                try { si.loadLabel(pm).toString() } catch (_: Exception) { si.packageName }
            )
        }.distinctBy { it.component }
        // 默认服务排前面：Settings.Secure 里的 voice_recognition_service
        val def = try {
            Settings.Secure.getString(contentResolver, "voice_recognition_service")
                ?.let { ComponentName.unflattenFromString(it) }
        } catch (_: Exception) { null }
        val sorted = if (def != null) list.sortedByDescending { it.component == def } else list
        return if (sorted.isEmpty())
            listOf(SvcInfo(null, "系统默认识别服务")) else sorted
    }

    private fun buildIntent(tag: String?, preferOffline: Boolean): Intent {
        val store = Store(this)
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (tag != null) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
            }
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 8000L)
            if (preferOffline) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            if (store.fromLang == "auto" && Build.VERSION.SDK_INT >= 33) {
                putExtra("android.speech.extra.ENABLE_LANGUAGE_DETECTION", true)
            }
        }
    }

    /**
     * API 33+ 先逐个服务查语言支持（每个最多等3秒），查到不支持就不再
     * 拿那个标签死试；查不了（错误14等）就保留路线、真试一次为准。
     */
    private fun probeAndStart() {
        if (!active) return
        services = enumerateServices()
        val store = Store(this)
        val primary = langTags(store.fromLang).first()
        val langPrefix = primary.substringBefore('-').lowercase()
        if (Build.VERSION.SDK_INT < 33) {
            services.forEach { it.supportNote = "系统版本低，未能预查" }
            buildRoutesAndStart()
            return
        }
        var idx = 0
        fun next() {
            if (!active) return
            if (idx >= services.size) { buildRoutesAndStart(); return }
            val svc = services[idx++]
            OverlayService.update(
                "君语悦语音字幕：查识别服务 $idx/${services.size}「${svc.label}」支持哪些语言…")
            val rec = try {
                if (svc.component != null)
                    SpeechRecognizer.createSpeechRecognizer(this, svc.component)
                else SpeechRecognizer.createSpeechRecognizer(this)
            } catch (_: Exception) { null }
            if (rec == null) {
                svc.supportNote = "创建失败"
                next(); return
            }
            var done = false
            fun finish() {
                if (done) return
                done = true
                try { rec.destroy() } catch (_: Exception) {}
                next()
            }
            handler.postDelayed({ if (!done) { svc.supportNote = "预查超时，真试为准"; finish() } }, 3000)
            try {
                rec.checkRecognitionSupport(
                    buildIntent(primary, false),
                    java.util.concurrent.Executor { r -> handler.post(r) },
                    object : RecognitionSupportCallback {
                        override fun onSupportResult(support: RecognitionSupport) {
                            // RecognitionSupport 的语言表本身就是 BCP-47 字符串标签
                            val all = (support.installedOnDeviceLanguages +
                                support.supportedOnDeviceLanguages +
                                support.pendingOnDeviceLanguages +
                                support.onlineLanguages)
                            svc.supportedTags = all.filter {
                                it.substringBefore('-').equals(langPrefix, true)
                            }
                            svc.unsupportedPrimary =
                                svc.supportedTags.isEmpty() && all.isNotEmpty()
                            svc.supportNote = when {
                                svc.supportedTags.isNotEmpty() ->
                                    "支持 ${svc.supportedTags.take(4).joinToString("/")}"
                                all.isNotEmpty() -> "不支持$langPrefix（共${all.size}种语言）"
                                else -> "未报告语言表，真试为准"
                            }
                            finish()
                        }
                        override fun onError(error: Int) {
                            svc.supportNote = "预查失败（错误码$error），真试为准"
                            finish()
                        }
                    })
            } catch (_: Exception) {
                svc.supportNote = "预查异常，真试为准"
                finish()
            }
        }
        next()
    }

    private fun buildRoutesAndStart() {
        if (!active) return
        val store = Store(this)
        val tags = langTags(store.fromLang)
        val primary = tags.first()
        val built = mutableListOf<Route>()
        fun add(label: String, comp: ComponentName?, onDevice: Boolean, tag: String?) {
            val r = Route(label, comp, onDevice, tag)
            if (built.none { it.component == comp && it.onDevice == onDevice && it.tag == tag })
                built.add(r)
        }
        // 路线1组：每个识别服务 × 主标签（预查明确不支持的跳过；
        // 预查报了具体支持标签就用它报的那个）
        for (svc in services.take(4)) {
            if (svc.unsupportedPrimary) continue
            add(svc.label, svc.component, false,
                svc.supportedTags.firstOrNull() ?: primary)
        }
        // 路线2：本机离线识别器（API31+ 且手机提供）
        if (Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            add("本机离线识别", null, true, primary)
        }
        // 路线3组：默认服务换标签变体 en_US / en / en-GB
        val defSvc = services.firstOrNull()
        for (tag in tags.drop(1)) {
            add(defSvc?.label ?: "系统默认识别服务", defSvc?.component, false, tag)
        }
        // 路线4组：其他服务换短码再试一次
        for (svc in services.drop(1).take(3)) {
            if (!svc.unsupportedPrimary) add(svc.label, svc.component, false, tags.last())
        }
        // 路线5：不指定语言，用系统默认语言听（最后兜底/诊断）
        add(defSvc?.label ?: "系统默认识别服务", defSvc?.component, false, null)
        // 预查全说不支持时也至少真试默认服务主标签一次，防止预查误报
        if (built.isEmpty()) add(defSvc?.label ?: "系统默认识别服务",
            defSvc?.component, false, primary)
        routes = built.take(12)
        routeIndex = 0
        routeAttempts = 0
        routeLocked = false
        routeFailures.clear()
        val svcSummary = services.joinToString("；") { "${it.label}：${it.supportNote}" }
        OverlayService.update(
            "君语悦语音字幕：找到${services.size}个识别服务（$svcSummary）。" +
                "共${routes.size}条路线逐条试，声音外放调大…")
        handler.postDelayed({ startListening() }, 900)
    }

    private fun currentRoute(): Route? = routes.getOrNull(routeIndex)

    private fun routeDesc(r: Route): String =
        "${r.label}·${r.tag ?: "系统默认语言"}${if (r.onDevice) "·离线" else ""}"

    private fun mediaVolumeText(): String = try {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max > 0) "媒体音量${cur * 100 / max}%" else ""
    } catch (_: Exception) { "" }

    private fun volumeText(): String {
        val rms = maxRms ?: return "识别服务没报告麦克风音量（不能据此判断没声音）"
        return when {
            rms > 0f -> "麦克风有声音（音量${rms.toInt()}）"
            rms > -1.5f -> "麦克风声音很弱（音量${rms.toInt()}），外放调大、手机靠近音箱"
            else -> "麦克风几乎没声音（音量${rms.toInt()}），外放调大；小窗播放时系统可能压低媒体音量，建议全屏播放"
        }
    }

    private fun createRecognizerFor(route: Route) {
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = when {
            route.onDevice && Build.VERSION.SDK_INT >= 31 ->
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            route.component != null ->
                SpeechRecognizer.createSpeechRecognizer(this, route.component)
            else -> SpeechRecognizer.createSpeechRecognizer(this)
        }
        recognizer?.setRecognitionListener(listener)
        listening = false
    }

    private fun startListening() {
        if (!active || listening) return
        val route = currentRoute() ?: return
        createRecognizerFor(route)
        if (!routeLocked) {
            OverlayService.update(
                "君语悦语音字幕：路线${routeIndex + 1}/${routes.size}「${routeDesc(route)}」正在听…" +
                    "${mediaVolumeText()}，声音外放（戴耳机听不到）")
        }
        try {
            maxRms = null
            sessionStartedAt = System.currentTimeMillis()
            recognizer?.startListening(buildIntent(route.tag, route.onDevice))
            listening = true
            routeAttempts++
        } catch (e: Exception) {
            listening = false
            onRouteFailure(-2, "启动失败：${e.message}")
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!active) return
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, delayMs)
    }

    private val restartRunnable = Runnable { startListening() }

    /** 看门狗：一条路线25秒无任何回调就判卡死，换下一条，不假装在听。 */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!active) return
            if (listening && System.currentTimeMillis() - sessionStartedAt > 25000) {
                listening = false
                if (routeLocked) {
                    createRecognizerFor(currentRoute() ?: return)
                    startListening()
                } else {
                    onRouteFailure(-1, errorName(-1))
                }
            }
            handler.postDelayed(this, 20000)
        }
    }

    private fun onRouteFailure(error: Int, note: String) {
        if (!active) return
        val route = currentRoute() ?: return
        routeFailures.add("路线${routeIndex + 1}「${routeDesc(route)}」错误码$error $note")
        // 语言类错误：这条路线再试没用，立刻换下一条（修死循环核心）
        // 其他错误：同一路线最多试2次
        val languageError = error == 12 || error == 13
        if (!languageError && routeAttempts < 2 && !routeLocked) {
            OverlayService.update(
                "君语悦语音字幕：路线${routeIndex + 1}/${routes.size}「${routeDesc(route)}」" +
                    "${errorName(error)}（错误码$error），同路线再试1次…${volumeText()}")
            scheduleRestart(1200)
            return
        }
        routeIndex++
        routeAttempts = 0
        if (routeIndex < routes.size) {
            val nextRoute = routes[routeIndex]
            OverlayService.update(
                "君语悦语音字幕：${errorName(error)}（错误码$error），换路线" +
                    "${routeIndex + 1}/${routes.size}「${routeDesc(nextRoute)}」…")
            scheduleRestart(700)
            return
        }
        allRoutesFailed(error)
    }

    private fun allRoutesFailed(lastErrorCode: Int) {
        val allLanguage = routeFailures.all {
            it.contains("错误码12") || it.contains("错误码13")
        }
        val detail = routeFailures.joinToString("\n")
        if (!allLanguage && probeCycles < 2) {
            // 网络类全失败可能是临时问题：等20秒重新预查一轮，最多2轮
            probeCycles++
            OverlayService.update(
                "君语悦语音字幕：${routes.size}条路线都失败，20秒后重新查一轮（第${probeCycles + 1}轮）…\n$detail")
            handler.postDelayed({ if (active) probeAndStart() }, 20000)
            return
        }
        // 全部路线失败：列清试过什么、各自错误码，停下来不再死循环
        OverlayService.update(
            "君语悦语音字幕：试了${routes.size}条路线都不行，已停止（不死循环）。\n$detail\n" +
                "${volumeText()}；${mediaVolumeText()}。\n" +
                "若全是错误码12，说明这台手机的识别服务不支持所选语言；" +
                "有字幕的视频请用「实时字幕」框选字幕。截图发作者可定位。")
        VoiceBus.publish("", "语音路线全部失败：试了${routes.size}条")
        handler.postDelayed({ stopSelf() }, 1500)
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

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            listening = false
            routeLocked = true
            routeAttempts = 0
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
                routeLocked = true
                VoiceBus.publish(text, VoiceBus.translated)
                OverlayService.update("听到的原文：$text")
            }
        }

        override fun onError(error: Int) {
            listening = false
            lastError = error
            when (error) {
                // 听到了/在听，只是没出文字：这条路线是通的，锁定继续
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    routeLocked = true
                    routeAttempts = 0
                    scheduleRestart(500)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    OverlayService.update(
                        "君语悦语音字幕：麦克风权限不足，已停止。到系统设置给君语悦开麦克风权限再试")
                    handler.postDelayed({ stopSelf() }, 1200)
                }
                13 -> {
                    // 语言支持但包没下：API34+ 触发系统下载，同时换路线不等
                    if (!downloadTriggered && Build.VERSION.SDK_INT >= 34) {
                        downloadTriggered = true
                        try {
                            recognizer?.triggerModelDownload(
                                buildIntent(currentRoute()?.tag, false))
                        } catch (_: Exception) {}
                    }
                    if (routeLocked) scheduleRestart(3000)
                    else onRouteFailure(error, errorName(error))
                }
                else -> {
                    if (routeLocked) {
                        // 已锁定路线偶发错误：重建后继续同一条，不乱换
                        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_CLIENT) {
                            currentRoute()?.let { createRecognizerFor(it) }
                        }
                        scheduleRestart(
                            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1800 else 1000)
                    } else {
                        onRouteFailure(error, errorName(error))
                    }
                }
            }
        }

        override fun onReadyForSpeech(params: Bundle?) {
            sessionStartedAt = System.currentTimeMillis()
        }
        override fun onBeginningOfSpeech() {
            sessionStartedAt = System.currentTimeMillis()
            routeLocked = true
        }
        override fun onRmsChanged(rmsdB: Float) {
            if (maxRms == null || rmsdB > maxRms!!) maxRms = rmsdB
            val now = System.currentTimeMillis()
            if (!routeLocked && now - lastRmsShowAt > 5000) {
                lastRmsShowAt = now
                val route = currentRoute()
                if (route != null) OverlayService.update(
                    "君语悦语音字幕：路线${routeIndex + 1}/${routes.size}「${routeDesc(route)}」" +
                        "正在听…${volumeText()}")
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
                detectedLang == "zh-CN" || detectedLang == "en" -> detectedLang
                !detectedLang.isNullOrBlank() ->
                    detectedLang.substringBefore('-').lowercase()
                else -> "auto"
            }
            val translated = try {
                Translator.translate(text, from, store.toLang, store, "voice")
            } catch (e: Exception) {
                "翻译失败：${e.message}"
            }
            val show = if (store.showOriginal) "$text\n$translated" else translated
            OverlayService.update(show)
            VoiceBus.publish(text, translated)
            SubtitleBus.publish(text, translated)
            store.addHistory(
                HistoryItem(text, translated, from, store.toLang, System.currentTimeMillis()))
            TranscriptStore.append(this, text, translated, from, store.toLang)
            if (store.voiceAutoSpeak) {
                // v1.0.9：走TtsSpeaker，失败原因显示到悬浮窗，不再静默无声
                tts?.speak(translated, store.toLang) { ok, msg ->
                    if (!ok) OverlayService.update("朗读失败：$msg")
                }
            }
        }
    }

    override fun onDestroy() {
        active = false
        listening = false
        voskRunning = false
        TranscriptStore.finish(this)
        // 先停录音让识别线程退出循环，线程 finally 里释放模型
        try { audioRecord?.stop() } catch (_: Exception) {}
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
