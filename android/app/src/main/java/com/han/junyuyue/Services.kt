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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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

fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    cm.setPrimaryClip(android.content.ClipData.newPlainText("君语悦", text))
}
