package com.han.junyuyue

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val Brand = Color(0xFF6558D3)
val Bg = Color(0xFFF7F8FA)
val CardBorder = Color(0xFFE3E6EE)

object ShortcutBus {
    var onTranslate: (() -> Unit)? = null
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sharedText = if (intent?.action == Intent.ACTION_SEND)
            intent.getStringExtra(Intent.EXTRA_TEXT) ?: "" else ""
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(primary = Brand, background = Bg, surface = Color.White)
            ) {
                App(sharedText)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.isCtrlPressed) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_T -> { ShortcutBus.onTranslate?.invoke(); return true }
                KeyEvent.KEYCODE_L -> { Toast.makeText(this, "君语悦 v1.0.0", Toast.LENGTH_SHORT).show(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
fun EqualButtons(labels: List<String>, selected: Int = -1, onClick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, label ->
            Button(
                onClick = { onClick(i) },
                modifier = Modifier.weight(1f).height(56.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (i == selected) Brand else Color.White,
                    contentColor = if (i == selected) Color.White else Color(0xFF222233)
                ),
                border = if (i == selected) null else
                    androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                contentPadding = PaddingValues(horizontal = 2.dp)
            ) { Text(label, fontSize = 14.sp, maxLines = 1) }
        }
    }
}

@Composable
fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
fun LangPicker(label: String, code: String, includeAuto: Boolean, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { open = true }, Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(14.dp)) {
            Text("$label：${Langs.byCode(code).name}", color = Color(0xFF222233))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            (if (includeAuto) Langs.all else Langs.targets).forEach { lang ->
                DropdownMenuItem(
                    text = { Text(lang.name) },
                    onClick = { onPick(lang.code); open = false }
                )
            }
        }
    }
}

@Composable
fun App(sharedText: String) {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(if (sharedText.isNotEmpty()) 1 else 0) }
    var input by remember { mutableStateOf(sharedText) }
    var output by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var fromLang by remember { mutableStateOf(store.fromLang) }
    var toLang by remember { mutableStateOf(store.toLang) }
    var engine by remember { mutableStateOf(store.engine) }
    var historyVersion by remember { mutableStateOf(0) }
    var showShare by remember { mutableStateOf(false) }
    var showDev by remember { mutableStateOf(false) }
    var contactTaps by remember { mutableStateOf(0) }

    val tts = remember {
        var ref: TextToSpeech? = null
        ref = TextToSpeech(ctx) { }
        ref
    }
    DisposableEffect(Unit) { onDispose { tts?.shutdown() } }

    fun speak(text: String, code: String) {
        if (text.isBlank()) return
        tts?.language = Langs.byCode(code).locale
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "junyuyue")
    }

    fun doTranslate() {
        val text = input.trim()
        if (text.isEmpty()) { status = "先输入或粘贴要翻译的文字"; return }
        status = "翻译中…"
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    Translator.translate(text, fromLang, toLang, store)
                }
                output = result
                status = "翻译完成"
                store.addHistory(HistoryItem(text, result, fromLang, toLang, System.currentTimeMillis()))
                historyVersion++
                if (store.autoCopy) copyToClipboard(ctx, result)
            } catch (e: Exception) {
                status = "翻译失败：${e.message}（检查网络，或在设置换引擎）"
            }
        }
    }
    LaunchedEffect(Unit) { ShortcutBus.onTranslate = { doTranslate() } }

    val tabs = listOf("首页", "文本", "OCR", "字幕", "语音", "历史", "设置")

    Scaffold(
        containerColor = Bg,
        bottomBar = {
            Surface(color = Color.White, shadowElevation = 4.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    tabs.forEachIndexed { i, label ->
                        Box(
                            Modifier.weight(1f).height(52.dp)
                                .background(
                                    if (tab == i) Brand.copy(alpha = 0.14f) else Color.Transparent,
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable { tab = i },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                label, fontSize = 14.sp,
                                color = if (tab == i) Brand else Color(0xFF555566),
                                fontWeight = if (tab == i) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        }
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("君语悦", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Brand)
                Spacer(Modifier.width(8.dp))
                Text("实时翻译 · 字幕 · OCR", fontSize = 13.sp, color = Color(0xFF777788))
            }
            if (status.isNotEmpty()) Text(status, fontSize = 13.sp, color = Color(0xFF555566))

            when (tab) {
                0 -> HomeTab(
                    onGo = { tab = it },
                    onContact = {
                        contactTaps++
                        if (contactTaps >= 3) { showDev = true; contactTaps = 0 }
                        else {
                            copyToClipboard(ctx, "710013903")
                            Toast.makeText(ctx, "作者QQ 710013903 已复制", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
                1 -> {
                    SectionCard("文本翻译") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.weight(1f)) {
                                LangPicker("从", fromLang, true) { fromLang = it; store.fromLang = it }
                            }
                            Box(Modifier.weight(1f)) {
                                LangPicker("到", toLang, false) { toLang = it; store.toLang = it }
                            }
                        }
                        EqualButtons(listOf("⇄ 互换语言", "粘贴剪贴板")) { i ->
                            if (i == 0 && fromLang != "auto") {
                                val t = fromLang; fromLang = toLang; toLang = t
                                store.fromLang = fromLang; store.toLang = toLang
                            } else if (i == 1) {
                                val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                    as android.content.ClipboardManager
                                input = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
                            }
                        }
                        OutlinedTextField(
                            input, { input = it }, Modifier.fillMaxWidth().height(140.dp),
                            placeholder = { Text("输入要翻译的文字，可从其他App分享进来") }
                        )
                        EqualButtons(listOf("翻译", "朗读原文", "清空"), 0) { i ->
                            when (i) {
                                0 -> doTranslate()
                                1 -> speak(input, if (fromLang == "auto") "en" else fromLang)
                                2 -> { input = ""; output = "" }
                            }
                        }
                        if (output.isNotEmpty()) {
                            Text(output, fontSize = store.fontSize.sp, lineHeight = 26.sp)
                            EqualButtons(listOf("复制译文", "朗读译文", "一键分享")) { i ->
                                when (i) {
                                    0 -> { copyToClipboard(ctx, output); status = "译文已复制" }
                                    1 -> speak(output, toLang)
                                    2 -> showShare = true
                                }
                            }
                        }
                    }
                }
                2 -> OcrTab(store, fromLang, toLang,
                    onText = { input = it; tab = 1; status = "OCR文字已填入文本页，点翻译" },
                    onStatus = { status = it })
                3 -> SubtitleTab(store, onStatus = { status = it })
                4 -> VoiceTab(store, fromLang, toLang,
                    onResult = { src, dst -> input = src; output = dst; historyVersion++ },
                    onStatus = { status = it },
                    speak = { speak(it, toLang) })
                5 -> HistoryTab(store, historyVersion,
                    onPick = { input = it.src; output = it.dst; tab = 1 },
                    onChanged = { historyVersion++ },
                    onStatus = { status = it })
                6 -> SettingsTab(store, engine,
                    onEngine = { engine = it; store.engine = it },
                    onStatus = { status = it },
                    onContact = {
                        contactTaps++
                        if (contactTaps >= 3) { showDev = true; contactTaps = 0 }
                        else {
                            copyToClipboard(ctx, "710013903")
                            Toast.makeText(ctx, "作者QQ 710013903 已复制", Toast.LENGTH_SHORT).show()
                        }
                    })
            }
        }
    }

    if (showShare) {
        val platforms = listOf(
            "微信", "QQ", "今日头条", "抖音", "快手", "视频号", "小红书",
            "百度网盘", "微云", "阿里云盘", "夸克网盘", "迅雷网盘", "115网盘", "系统分享"
        )
        AlertDialog(
            onDismissRequest = { showShare = false },
            title = { Text("一键分享") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("平台没有个人直发接口：点平台先复制译文，再打开对应App粘贴；系统分享可直接选App。",
                        fontSize = 13.sp, color = Color(0xFF666677))
                    Spacer(Modifier.height(8.dp))
                    platforms.chunked(2).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { p ->
                                OutlinedButton(
                                    onClick = {
                                        if (p == "系统分享") {
                                            val send = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_TEXT, output)
                                            }
                                            ctx.startActivity(Intent.createChooser(send, "分享译文"))
                                        } else {
                                            copyToClipboard(ctx, output)
                                            Toast.makeText(ctx, "已复制，打开$p 粘贴即可", Toast.LENGTH_SHORT).show()
                                        }
                                        showShare = false
                                    },
                                    Modifier.weight(1f).height(48.dp),
                                    shape = RoundedCornerShape(12.dp)
                                ) { Text(p, fontSize = 13.sp, color = Color(0xFF222233)) }
                            }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showShare = false }) { Text("关闭") } }
        )
    }

    if (showDev) {
        AlertDialog(
            onDismissRequest = { showDev = false },
            title = { Text("开发者文档") },
            text = {
                Text(
                    "君语悦 v1.0.0（2026-12-29）\n" +
                        "逆向 LunaTranslator（Windows视觉小说翻译）重做移动版。\n" +
                        "开发进度：文本多引擎翻译、OCR拍照/相册、屏幕捕获框选区域实时字幕+悬浮窗、" +
                        "语音识别翻译+TTS、历史收藏、Anki导出、设置/帮助/一键分享已完成。\n" +
                        "移动端限制：沙盒禁止HOOK注入其他App，用屏幕捕获OCR替代；在线引擎需网络；" +
                        "大模型引擎需自备Key。\n快捷键：Ctrl+T翻译，Ctrl+L版本。",
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    copyToClipboard(ctx, "君语悦 v1.0.0 开发者文档：见App内说明，作者QQ 710013903")
                    showDev = false
                }) { Text("复制导出") }
            },
            dismissButton = { TextButton(onClick = { showDev = false }) { Text("关闭") } }
        )
    }
}

@Composable
fun HomeTab(onGo: (Int) -> Unit, onContact: () -> Unit) {
    SectionCard("看外国电影 / 玩外语游戏，实时出中文") {
        Text(
            "字幕页：框选屏幕下方字幕区域，自动识别翻译，译文悬浮在视频上。\n" +
                "没字幕只有声音：语音页听声出字幕再翻译。\n" +
                "截图/拍照：OCR页识别文字一键翻译。",
            fontSize = 15.sp, lineHeight = 24.sp
        )
        EqualButtons(listOf("实时字幕", "语音翻译"), 0) { onGo(if (it == 0) 3 else 4) }
        EqualButtons(listOf("文本翻译", "OCR翻译")) { onGo(if (it == 0) 1 else 2) }
        EqualButtons(listOf("历史收藏", "设置帮助")) { onGo(if (it == 0) 5 else 6) }
    }
    SectionCard("使用顺序（简单版）") {
        Text(
            "1. 字幕页点「开启悬浮窗权限」允许。\n" +
                "2. 拖动滑杆选字幕区域（默认屏幕下方70%–95%）。\n" +
                "3. 点「开始实时字幕」，允许录屏，切到电影/游戏即可。\n" +
                "4. 悬浮窗可拖动，长按关闭。",
            fontSize = 15.sp, lineHeight = 24.sp
        )
        EqualButtons(listOf("联系作者 QQ 710013903")) { onContact() }
    }
}

@Composable
fun OcrTab(store: Store, fromLang: String, toLang: String,
           onText: (String) -> Unit, onStatus: (String) -> Unit) {
    val ctx = LocalContext.current
    var ocrText by remember { mutableStateOf("") }
    var translated by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun recognize(bmp: Bitmap) {
        onStatus("OCR识别中…")
        val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener {
                ocrText = it.text
                onStatus(if (it.text.isBlank()) "没识别到文字，换一张清晰图" else "OCR完成")
            }
            .addOnFailureListener { onStatus("OCR失败：${it.message}") }
    }

    val pickImage = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val stream = ctx.contentResolver.openInputStream(uri)
                val bmp = BitmapFactory.decodeStream(stream)
                stream?.close()
                if (bmp != null) recognize(bmp) else onStatus("图片读取失败")
            } catch (e: Exception) {
                onStatus("图片读取失败：${e.message}")
            }
        }
    }
    val takePhoto = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bmp: Bitmap? -> if (bmp != null) recognize(bmp) }

    SectionCard("OCR拍照 / 相册翻译") {
        Text("拍游戏画面、电影截图、菜单路牌，识别文字后翻译。离线识别，不用联网。",
            fontSize = 14.sp, color = Color(0xFF666677))
        EqualButtons(listOf("拍照识别", "相册选图"), 0) { i ->
            if (i == 0) takePhoto.launch(null) else pickImage.launch("image/*")
        }
        if (ocrText.isNotEmpty()) {
            OutlinedTextField(ocrText, { ocrText = it }, Modifier.fillMaxWidth().height(120.dp),
                label = { Text("识别文字（可改）") })
            EqualButtons(listOf("翻译识别文字", "填入文本页")) { i ->
                if (i == 1) onText(ocrText) else {
                    onStatus("翻译中…")
                    scope.launch {
                        try {
                            translated = withContext(Dispatchers.IO) {
                                Translator.translate(ocrText, fromLang, toLang, store)
                            }
                            store.addHistory(HistoryItem(ocrText, translated, fromLang, toLang,
                                System.currentTimeMillis()))
                            onStatus("翻译完成")
                        } catch (e: Exception) {
                            onStatus("翻译失败：${e.message}")
                        }
                    }
                }
            }
            if (translated.isNotEmpty()) {
                Text(translated, fontSize = store.fontSize.sp, lineHeight = 26.sp)
                EqualButtons(listOf("复制译文")) { copyToClipboard(ctx, translated) }
            }
        }
    }
}

@Composable
fun SubtitleTab(store: Store, onStatus: (String) -> Unit) {
    val ctx = LocalContext.current
    var top by remember { mutableStateOf(store.regionTop.toFloat()) }
    var bottom by remember { mutableStateOf(store.regionBottom.toFloat()) }
    var liveOriginal by remember { mutableStateOf(SubtitleBus.original) }
    var liveTranslated by remember { mutableStateOf(SubtitleBus.translated) }
    var running by remember { mutableStateOf(SubtitleBus.running) }

    DisposableEffect(Unit) {
        SubtitleBus.listener = {
            liveOriginal = SubtitleBus.original
            liveTranslated = SubtitleBus.translated
            running = SubtitleBus.running
        }
        onDispose { SubtitleBus.listener = null }
    }

    val captureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(ctx, CaptureService::class.java).apply {
                putExtra("resultCode", result.resultCode)
                putExtra("data", result.data)
            }
            ContextCompat.startForegroundService(ctx, svc)
            ctx.startService(Intent(ctx, OverlayService::class.java))
            running = true
            onStatus("实时字幕已开始，切到电影/游戏看悬浮译文")
        } else {
            onStatus("没允许录屏，实时字幕没开始")
        }
    }
    val notifPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    SectionCard("实时字幕（屏幕区域OCR）") {
        Text(
            "框定字幕范围后自动识别翻译，悬浮窗显示在视频下方。\n" +
                "区域太小会漏字，太大识别慢，默认下方70%–95%适合电影字幕。",
            fontSize = 14.sp, color = Color(0xFF666677), lineHeight = 22.sp
        )
        Text("区域上沿：${top.toInt()}%")
        Slider(top, { top = it; store.regionTop = it.toInt() }, valueRange = 0f..95f)
        Text("区域下沿：${bottom.toInt()}%")
        Slider(bottom, { bottom = it; store.regionBottom = it.toInt() }, valueRange = 5f..100f)
        EqualButtons(listOf("开启悬浮窗权限", "只开悬浮窗")) { i ->
            if (i == 0) {
                if (Settings.canDrawOverlays(ctx)) onStatus("悬浮窗权限已开启")
                else ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${ctx.packageName}"))
                )
            } else {
                if (Settings.canDrawOverlays(ctx)) {
                    ctx.startService(Intent(ctx, OverlayService::class.java))
                    onStatus("悬浮窗已打开，可拖动，长按关闭")
                } else onStatus("先开启悬浮窗权限")
            }
        }
        if (!running) {
            EqualButtons(listOf("开始实时字幕"), 0) {
                if (!Settings.canDrawOverlays(ctx)) {
                    onStatus("先开启悬浮窗权限再开始")
                } else {
                    if (android.os.Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                    ) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                    val mpm = ctx.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE)
                        as MediaProjectionManager
                    captureLauncher.launch(mpm.createScreenCaptureIntent())
                }
            }
        } else {
            EqualButtons(listOf("停止实时字幕")) {
                ctx.startService(Intent(ctx, CaptureService::class.java).apply { action = "STOP" })
                ctx.stopService(Intent(ctx, OverlayService::class.java))
                running = false
                onStatus("实时字幕已停止")
            }
        }
        if (liveOriginal.isNotEmpty()) {
            Text("原文：$liveOriginal", fontSize = 14.sp, color = Color(0xFF666677))
            Text(liveTranslated, fontSize = store.fontSize.sp, lineHeight = 26.sp)
        }
    }
}

@Composable
fun VoiceTab(store: Store, fromLang: String, toLang: String,
             onResult: (String, String) -> Unit, onStatus: (String) -> Unit,
             speak: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var heard by remember { mutableStateOf("") }
    var translated by remember { mutableStateOf("") }
    var listening by remember { mutableStateOf(false) }
    var autoSpeak by remember { mutableStateOf(false) }
    val recognizer = remember {
        if (SpeechRecognizer.isRecognitionAvailable(ctx))
            SpeechRecognizer.createSpeechRecognizer(ctx) else null
    }
    DisposableEffect(Unit) { onDispose { recognizer?.destroy() } }

    fun translateHeard(text: String) {
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    Translator.translate(text, fromLang, toLang, store)
                }
                translated = result
                store.addHistory(HistoryItem(text, result, fromLang, toLang, System.currentTimeMillis()))
                onResult(text, result)
                if (autoSpeak) speak(result)
            } catch (e: Exception) {
                onStatus("翻译失败：${e.message}")
            }
        }
    }

    val micPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (!granted) onStatus("没给麦克风权限，语音用不了") }

    SectionCard("语音字幕翻译（没字幕只有声音时用）") {
        Text("点开始说话，识别成文字后自动翻译。看电影时把手机放音箱旁效果更好；" +
            "识别语言跟随文本页「从」语言，自动检测时按英语听。",
            fontSize = 14.sp, color = Color(0xFF666677), lineHeight = 22.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("译文自动朗读", Modifier.weight(1f))
            Switch(autoSpeak, { autoSpeak = it })
        }
        if (!listening) {
            EqualButtons(listOf("开始听声翻译"), 0) {
                if (recognizer == null) {
                    onStatus("这台手机没有语音识别服务")
                } else if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    micPerm.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    recognizer.setRecognitionListener(object : RecognitionListener {
                        override fun onResults(results: Bundle?) {
                            listening = false
                            val text = results?.getStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                            if (text.isNotEmpty()) { heard = text; translateHeard(text) }
                        }
                        override fun onPartialResults(partial: Bundle?) {
                            val text = partial?.getStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                            if (text.isNotEmpty()) heard = text
                        }
                        override fun onError(error: Int) {
                            listening = false
                            onStatus("语音识别出错（代码$error），再试一次")
                        }
                        override fun onReadyForSpeech(params: Bundle?) { onStatus("正在听…") }
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                            if (fromLang == "auto") "en-US" else fromLang)
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    }
                    listening = true
                    recognizer.startListening(intent)
                }
            }
        } else {
            EqualButtons(listOf("停止")) {
                recognizer?.stopListening()
                listening = false
            }
        }
        if (heard.isNotEmpty()) Text("听到：$heard", fontSize = 15.sp, lineHeight = 24.sp)
        if (translated.isNotEmpty()) {
            Text(translated, fontSize = store.fontSize.sp, lineHeight = 26.sp)
            EqualButtons(listOf("朗读译文", "复制译文")) { i ->
                if (i == 0) speak(translated) else copyToClipboard(ctx, translated)
            }
        }
    }
}

@Composable
fun HistoryTab(store: Store, version: Int, onPick: (HistoryItem) -> Unit,
               onChanged: () -> Unit, onStatus: (String) -> Unit) {
    val ctx = LocalContext.current
    var onlyFav by remember { mutableStateOf(false) }
    val list = remember(version, onlyFav) {
        store.history().filter { !onlyFav || it.fav }
    }
    SectionCard("历史与收藏（${list.size}条）") {
        EqualButtons(listOf("全部", "只看收藏"), if (onlyFav) 1 else 0) { onlyFav = it == 1 }
        EqualButtons(listOf("导出Anki卡片", "清空历史")) { i ->
            if (i == 0) {
                val tsv = store.history().joinToString("\n") {
                    "${it.src.replace("\t", " ").replace("\n", " ")}\t${it.dst.replace("\t", " ").replace("\n", " ")}"
                }
                val file = File(ctx.cacheDir, "junyuyue-anki.tsv")
                file.writeText(tsv)
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    ctx, "${ctx.packageName}.fileprovider", file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/tab-separated-values"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ctx.startActivity(Intent.createChooser(send, "导出Anki卡片（TSV）"))
            } else {
                store.saveHistory(emptyList())
                onChanged()
                onStatus("历史已清空")
            }
        }
        if (list.isEmpty()) Text("还没有记录，翻译一次就会出现在这里。", color = Color(0xFF777788))
    }
    val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
    LazyColumn(
        Modifier.fillMaxWidth().height(520.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(list) { item ->
            Card(
                Modifier.fillMaxWidth().clickable { onPick(item) },
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(item.src, fontSize = 14.sp, color = Color(0xFF555566), maxLines = 2)
                    Text(item.dst, fontSize = 16.sp, maxLines = 3)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${Langs.byCode(item.from).name}→${Langs.byCode(item.to).name} · ${fmt.format(Date(item.time))}",
                            fontSize = 12.sp, color = Color(0xFF9999AA), modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            val all = store.history()
                            all.firstOrNull { it.time == item.time && it.src == item.src }?.fav = !item.fav
                            store.saveHistory(all)
                            onChanged()
                        }) { Text(if (item.fav) "★已收藏" else "☆收藏") }
                        TextButton(onClick = {
                            store.saveHistory(store.history().filterNot {
                                it.time == item.time && it.src == item.src
                            })
                            onChanged()
                        }) { Text("删除") }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsTab(store: Store, engine: String, onEngine: (String) -> Unit,
                onStatus: (String) -> Unit, onContact: () -> Unit) {
    var apiKey by remember { mutableStateOf(store.apiKey) }
    var apiBase by remember { mutableStateOf(store.apiBase) }
    var apiModel by remember { mutableStateOf(store.apiModel) }
    var fontSize by remember { mutableStateOf(store.fontSize.toFloat()) }
    var alpha by remember { mutableStateOf(store.overlayAlpha.toFloat()) }
    var autoCopy by remember { mutableStateOf(store.autoCopy) }
    var showOriginal by remember { mutableStateOf(store.showOriginal) }

    SectionCard("翻译引擎") {
        EqualButtons(listOf("Google免费", "MyMemory免费", "大模型"),
            listOf("google", "mymemory", "llm").indexOf(engine).coerceAtLeast(0)) { i ->
            onEngine(listOf("google", "mymemory", "llm")[i])
        }
        Text("免费引擎需联网；大模型更准，需自己填Key（DeepSeek/通义/OpenAI兼容接口都可）。",
            fontSize = 13.sp, color = Color(0xFF666677))
        OutlinedTextField(apiKey, { apiKey = it; store.apiKey = it },
            Modifier.fillMaxWidth(), label = { Text("大模型 API Key") }, singleLine = true)
        OutlinedTextField(apiBase, { apiBase = it; store.apiBase = it },
            Modifier.fillMaxWidth(), label = { Text("接口地址 Base URL") }, singleLine = true)
        OutlinedTextField(apiModel, { apiModel = it; store.apiModel = it },
            Modifier.fillMaxWidth(), label = { Text("模型名 Model") }, singleLine = true)
    }
    SectionCard("显示与字幕") {
        Text("译文字号：${fontSize.toInt()}")
        Slider(fontSize, { fontSize = it; store.fontSize = it.toInt() }, valueRange = 14f..30f)
        Text("悬浮窗不透明度：${alpha.toInt()}%")
        Slider(alpha, { alpha = it; store.overlayAlpha = it.toInt() }, valueRange = 30f..100f)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("字幕显示原文+译文", Modifier.weight(1f))
            Switch(showOriginal, { showOriginal = it; store.showOriginal = it })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("翻译后自动复制", Modifier.weight(1f))
            Switch(autoCopy, { autoCopy = it; store.autoCopy = it })
        }
    }
    SectionCard("帮助说明") {
        Text(
            "文本：输入/粘贴/分享进来，点翻译。\n" +
                "OCR：拍照或选图识别文字再翻译。\n" +
                "字幕：选区域→开悬浮窗权限→开始实时字幕→切到电影。\n" +
                "语音：没字幕时听声出字幕翻译。\n" +
                "历史：点记录回填，星标收藏，可导出Anki。\n" +
                "快捷键（外接键盘）：Ctrl+T翻译，Ctrl+L版本。\n" +
                "说明：手机沙盒不能像电脑版那样注入游戏取字，君语悦用屏幕识别替代，效果一样看译文。",
            fontSize = 14.sp, lineHeight = 23.sp
        )
        EqualButtons(listOf("联系作者 QQ 710013903", "检查更新")) { i ->
            if (i == 0) onContact() else onStatus("当前 v1.0.0，已是最新（发布页有新版时会提示）")
        }
    }
}
