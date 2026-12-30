package com.han.junyuyue

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import android.graphics.Matrix
import android.media.ExifInterface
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

/** 12种按钮颜色（设置→按钮颜色，选一种全App按钮统一变色） */
val ButtonColors: List<Pair<String, Color>> = listOf(
    "蓝紫" to Color(0xFF6558D3), "天蓝" to Color(0xFF1E88E5),
    "青绿" to Color(0xFF00A896), "翠绿" to Color(0xFF2EAB66),
    "金黄" to Color(0xFFF2A900), "橙色" to Color(0xFFF06423),
    "中国红" to Color(0xFFD93A2B), "玫红" to Color(0xFFE91E63),
    "粉色" to Color(0xFFFF7BAC), "紫色" to Color(0xFF8E44AD),
    "深蓝" to Color(0xFF283593), "墨灰" to Color(0xFF455A64)
)

/** 当前按钮颜色编号（全局状态，改了全App立即变色） */
object UiState {
    var buttonColorIndex by mutableStateOf(0)
    val buttonColor: Color get() = ButtonColors[buttonColorIndex.coerceIn(0, 11)].second
}

/** 12种点击音效（程序合成，不占安装包；设置里点选试听） */
object ClickSounds {
    val names = listOf(
        "清脆", "金币", "木鱼", "水滴", "铃铛", "鼓点",
        "电音", "气泡", "叮咚", "风铃", "按键", "成功"
    )
    // 每种音效 = 一串音符（频率Hz, 时长ms）
    private val patterns: List<List<Pair<Double, Int>>> = listOf(
        listOf(1568.0 to 70),                                            // 清脆
        listOf(988.0 to 60, 1319.0 to 140),                              // 金币
        listOf(392.0 to 90),                                             // 木鱼
        listOf(1175.0 to 50, 880.0 to 90),                               // 水滴
        listOf(2093.0 to 180),                                           // 铃铛
        listOf(147.0 to 110),                                            // 鼓点
        listOf(880.0 to 45, 1175.0 to 45, 1568.0 to 80),                 // 电音
        listOf(659.0 to 40, 988.0 to 70),                                // 气泡
        listOf(1047.0 to 90, 784.0 to 130),                              // 叮咚
        listOf(1568.0 to 70, 2093.0 to 70, 2637.0 to 120),               // 风铃
        listOf(740.0 to 35),                                             // 按键
        listOf(784.0 to 70, 988.0 to 70, 1175.0 to 160)                  // 成功
    )

    fun play(index: Int) {
        val notes = patterns[index.coerceIn(0, 11)]
        Thread {
            try {
                val rate = 44100
                val totalMs = notes.sumOf { it.second }
                val samples = ShortArray(rate * totalMs / 1000)
                var pos = 0
                for ((freq, ms) in notes) {
                    val n = rate * ms / 1000
                    for (i in 0 until n) {
                        if (pos >= samples.size) break
                        val t = i.toDouble() / rate
                        val env = 1.0 - i.toDouble() / n
                        samples[pos++] =
                            (kotlin.math.sin(2 * Math.PI * freq * t) * env * 0.55 * Short.MAX_VALUE)
                                .toInt().toShort()
                    }
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(samples.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(samples, 0, samples.size)
                track.play()
                Thread.sleep(totalMs + 120L)
                track.release()
            } catch (_: Exception) {
            }
        }.start()
    }
}

object ShortcutBus {
    var onTranslate: (() -> Unit)? = null
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ApiConfig.enabled(this)) ApiConfig.setEnabled(this, true)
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
                KeyEvent.KEYCODE_L -> { Toast.makeText(this, "君语悦 v1.0.8", Toast.LENGTH_SHORT).show(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
fun EqualButtons(labels: List<String>, selected: Int = -1, playSound: Boolean = true,
                 onClick: (Int) -> Unit) {
    val ctx = LocalContext.current
    val btnColor = UiState.buttonColor
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, label ->
            Button(
                onClick = {
                    if (playSound) {
                        val s = Store(ctx)
                        if (s.clickSoundOn) ClickSounds.play(s.clickSoundIndex)
                    }
                    onClick(i)
                },
                modifier = Modifier.weight(1f).height(56.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (i == selected) btnColor else btnColor.copy(alpha = 0.12f),
                    contentColor = if (i == selected) Color.White else Color(0xFF222233)
                ),
                border = if (i == selected) null else
                    androidx.compose.foundation.BorderStroke(1.dp, btnColor.copy(alpha = 0.35f)),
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

/**
 * 语言互换 v1.1.2 修复（Han：点一下没办法互换）：旧版只在文本页、且源语言
 * 是「自动检测」时点了什么都不发生。现三页（文本/字幕/语音）共用一行：
 * 左源语言、中间⇄互换、右目标语言；自动检测时按输入文字识别出的语言
 * （没输入按英语）与目标语言明确交换，结果同步界面与引擎（store）。
 */
fun swappedLangs(from: String, to: String, sampleText: String): Pair<String, String> {
    if (from != "auto") return to to from
    val detected = if (sampleText.isNotBlank()) Translator.detectLang(sampleText) else "en"
    return if (detected == to) {
        // 识别语言与目标相同：目标切到另一种常用语言，避免换完还是同语言
        to to if (to == "zh-CN") "en" else "zh-CN"
    } else to to detected
}

@Composable
fun LangSwapRow(fromLang: String, toLang: String, sampleText: String = "",
                onChange: (String, String) -> Unit, onSwapped: (String) -> Unit = {}) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            LangPicker("从", fromLang, true) { onChange(it, toLang) }
        }
        Button(onClick = {
            val (f, t) = swappedLangs(fromLang, toLang, sampleText)
            onChange(f, t)
            onSwapped("已互换：${Langs.byCode(f).name} → ${Langs.byCode(t).name}")
        }, modifier = Modifier.height(56.dp), shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = UiState.buttonColor),
            contentPadding = PaddingValues(horizontal = 10.dp)) {
            Text("⇄互换", fontSize = 14.sp, maxLines = 1)
        }
        Box(Modifier.weight(1f)) {
            LangPicker("到", toLang, false) { onChange(fromLang, it) }
        }
    }
}

@Composable
fun App(sharedText: String) {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    LaunchedEffect(Unit) { UiState.buttonColorIndex = store.buttonColorIndex }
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

    // v1.0.9：朗读走TtsSpeaker（等初始化、查语言包、失败报具体原因）
    val tts = remember { TtsSpeaker(ctx) }
    DisposableEffect(Unit) { onDispose { tts.shutdown() } }

    fun speak(text: String, code: String) {
        tts.speak(text, code) { ok, msg ->
            status = msg
            if (!ok) Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
        }
    }

    fun doTranslate() {
        val text = input.trim()
        if (text.isEmpty()) { status = "先输入或粘贴要翻译的文字"; return }
        status = "翻译中…"
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    Translator.translate(text, fromLang, toLang, store, "text")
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
                                    if (tab == i) UiState.buttonColor.copy(alpha = 0.16f)
                                    else Color.Transparent,
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable {
                                    if (store.clickSoundOn) ClickSounds.play(store.clickSoundIndex)
                                    tab = i
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                label, fontSize = 14.sp,
                                color = if (tab == i) UiState.buttonColor else Color(0xFF555566),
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
                Text("君语悦", fontSize = 24.sp, fontWeight = FontWeight.Bold,
                    color = UiState.buttonColor)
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
                        LangSwapRow(fromLang, toLang, input,
                            onChange = { f, t ->
                                fromLang = f; toLang = t
                                store.fromLang = f; store.toLang = t
                            },
                            onSwapped = { msg ->
                                // 互换时原文译文也对调，方便反向再翻
                                val tmp = input; input = output; output = tmp
                                status = msg
                            })
                        EqualButtons(listOf("粘贴剪贴板")) {
                            val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                as android.content.ClipboardManager
                            input = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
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
                            ExportButtons("文本翻译", "君语悦文本翻译导出", makeSections = {
                                listOf("原文（${Langs.byCode(fromLang).name}）" to input,
                                    "译文（${Langs.byCode(toLang).name}）" to output)
                            }, onStatus = { status = it })
                        }
                    }
                    FileImportCard(store, fromLang, toLang,
                        speak = { text, code -> speak(text, code) },
                        onStatus = { status = it })
                }
                2 -> OcrTab(store, fromLang, toLang,
                    onText = { input = it; tab = 1; status = "OCR文字已填入文本页，点翻译" },
                    onStatus = { status = it })
                3 -> SubtitleTab(store, fromLang, toLang,
                    onLang = { f, t -> fromLang = f; toLang = t; store.fromLang = f; store.toLang = t },
                    onStatus = { status = it })
                4 -> VoiceTab(store, fromLang, toLang,
                    onLang = { f, t -> fromLang = f; toLang = t; store.fromLang = f; store.toLang = t },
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
                    "君语悦 v1.1.4（2026-12-30）\n" +
                    "更新：结合上下文纠正翻译（默认开，设置→上下文纠正翻译可关/选前2/3/5段/清空记忆）：实时字幕/语音/文本/OCR/文件导入翻译自动带前几段原文+译文，分通道记忆互不串话，换语言自动清空、15分钟过期；Gemma/大模型提示词含前文对照，要求纠正代词指代、人名术语一致、断句补全，只输出本段；免费引擎（本机离线/Google/MyMemory）前文拼接一起翻再截本段，截取失败退回只翻本段；API/MCP的/translate与translate_text可传context数组[{src,dst}]。单句指代不清、术语前后不一、字幕半句的问题靠前文纠正，翻译更准确）；\n" +
                    "更新：一键导入文件翻译朗读（文本页下方：TXT/Markdown/Word(.docx)/Excel(.xlsx)/PDF 本地真解析提取文字不上传，分段翻译带进度、朗读原文/译文、一键导出Word真.docx/TXT分享或保存；扫描件PDF无文字层提示逐页OCR识别后再翻译；旧版.doc/.xls提示另存为新格式）；\n" +
                    "更新：OCR识别准确率提升（旧版所有OCR都只用中文模型读英文/日文字幕、原图直入不放大不增强、识别结果不清理；新版按源语言选模型：英语等拉丁语用拉丁模型、日语用日文模型、中文用中文模型、自动检测双模型投票，原图放大与灰度对比度锐化增强图双变体按置信度投票，低置信噪声行过滤，文字清理去杂符号，实时字幕采集限宽1280→1600、多帧合并选更完整一句、相册照片按EXIF方向摆正再识别）；全文记录（实时字幕/语音翻译从开始到结束自动记录每一段，时间戳+原文+译文；历史→全文记录点开看完整记录，全文/分段切换，全文与分段都可一键导出Word真.docx/TXT，分享或保存到文件）；语言互换修复（文本/字幕/语音三页互换按钮真交换源/目标语言并同步界面引擎，自动检测时按已识别/默认语言明确交换）；四页一键导出（文本页原文+译文、OCR页识别文字+译文、字幕/语音页最近一次记录全文/分段切换，均可分享/保存Word真.docx与TXT）；\n" +
                    "更新：修复录屏选整个屏幕闪退（安卓14+必须先注册录屏回调再建虚拟显示、全屏整屏高清帧内存过大、旋转全屏尺寸不更新；新版顺序改为前台服务→录屏会话→注册回调→限宽1280建虚拟显示，全屏切换自动适配尺寸，失败在悬浮窗报原因不闪退）；\n" +
                    "更新：Gemma模型打包进APK（构建时从免Token镜像源下载校验放入assets，首次使用自动解压，开箱即用不用下载不用Token；APK因此增大约529MB）；下载修复改多源自动切换（默认免Token镜像源→官方源带Token，进度显示当前源，下载后校验完整大小）；\n" +
                    "更新：朗读在线兜底（手机没装TTS引擎/初始化失败状态码-1/缺中英日语言包时自动切在线朗读Google免费语音，中英日测试按钮与原文译文朗读全覆盖，设置→朗读标注当前朗读方式，保留打开系统TTS设置）；线上免费按钮标注Google免费翻译（免Key）/MyMemory免费翻译（免Key）；\n" +
                    "更新：修复朗读译文没声音（旧版TTS初始化回调为空、没查语言包、失败静默；新版等初始化、逐语言查语音包、中英日朗读、长文分句、音频焦点，失败报具体原因，设置→朗读可测试并跳转系统TTS设置装语言包）；线上模型选择器（点「线上模型」弹出：免费引擎Google/MyMemory + 国内大模型DeepSeek/通义Qwen/豆包/文心/混元/GLM智谱/Kimi/MiniMax + 国外OpenAI/Gemini/Claude + 自定义接口，各预置常用模型名+自定义模型名，填Key本地加密存储、测试连接报成功耗时或具体失败原因，没Key不假装可用；这是大模型API，不是Agent智能体）；\n" +
                    "更新：开放API+MCP（设置→API与MCP，默认关，打开后局域网端口18765，REST接口/health、/translate、/ocr、/asr/status、/models，MCP端点/mcp工具translate_text/ocr_image/list_models/health，Token鉴权可复制/重置，限流+10MB上限，不做公网穿透）；英语精准+中文+日文三模型直接集成进APK（assets内置，首次使用自动解压，开箱即用不用下载；构建时Actions从Vosk官方下载校验放入，模型不进Git仓库；下载/导入保留作修复兜底）；新增「本地模型/线上模型」选择（语音页+设置页，默认本地：离线Vosk识别+本机离线翻译，流畅断网可用；线上：系统/在线识别+在线翻译，切换即时生效重启保留）；新增日文离线语音模型（Vosk日文轻量约48MB，文本页「从」选日语自动用日文离线模型识别；日文大模型约1GB为服务器版需大内存，手机选轻量版）；" +
                    "自带离线语音识别模型（Vosk，语音页下载英语精准约125MB/英语轻量40MB/中文42MB/日文48MB，断点续传+SHA-256校验+导入zip+测试+删除，AudioRecord采集本机流式识别断句翻译，不依赖系统识别服务、不再报错误码12，断网可用；系统识别多路线保留兜底）；" +
                    "语音字幕多路线兜底修错误码12死循环（枚举手机全部识别服务逐个试、API33+预查语言支持、换服务不换标签死试、本机离线路线、标签变体有限次、全部失败列清路线和错误码并停止）；修正麦克风音量误报（旧版-10是初始值）；接入Gemma本地小模型（设置→Gemma本地模型，下载/导入后断网翻译）；按钮颜色12种；点击音效12种；语音字幕修复没听清（完整语言码、错误码中文提示）；" +
                        "语音字幕改连续听声服务：没字幕只有外语声音时自动识别、自动翻译中文、悬浮窗显示，一句翻完自动接着听；" +
                        "含v1.0.1本机离线引擎修复。\n" +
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
                    copyToClipboard(ctx, "君语悦 v1.1.3 开发者文档：见App内说明，作者QQ 710013903")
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

/**
 * 一键导入文件 v1.1.3（Han：TXT/Word/Excel/PDF/Markdown 一键导入
 * 并翻译朗读）：本地真解析提取文字→分段翻译→朗读原文/译文→
 * 一键导出 Word/TXT。扫描件 PDF 无文字层时逐页渲染走 OCR。
 */
@Composable
fun FileImportCard(store: Store, fromLang: String, toLang: String,
                   speak: (String, String) -> Unit,
                   onStatus: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var doc by remember { mutableStateOf<ImportedDoc?>(null) }
    var docUri by remember { mutableStateOf<Uri?>(null) }
    var translated by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun fileNameOf(uri: Uri): String {
        var name = "导入文件"
        try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
            }
        } catch (e: Exception) { /* 取不到名字用默认 */ }
        return name
    }

    val pickFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true; translated = ""
        onStatus("导入解析中…")
        scope.launch {
            try {
                val name = fileNameOf(uri)
                val parsed = withContext(Dispatchers.IO) {
                    val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw Exception("打不开这个文件，换一个位置的文件试试")
                    if (bytes.size > 50 * 1024 * 1024)
                        throw Exception("文件太大（${bytes.size / 1024 / 1024}MB），上限50MB")
                    FileImport.parse(name, bytes)
                }
                doc = parsed; docUri = uri
                onStatus(
                    if (parsed.paragraphs.isEmpty()) parsed.note
                    else "已导入 ${parsed.name}：${parsed.paragraphs.size}段，" +
                        "${parsed.charCount}字。点「分段翻译」或「朗读原文」")
            } catch (e: Exception) {
                doc = null
                onStatus("导入失败：${e.message}")
            } finally { busy = false }
        }
    }

    fun translateDoc() {
        val d = doc ?: return
        if (d.paragraphs.isEmpty()) { onStatus(d.note.ifEmpty { "先导入有文字的文件" }); return }
        busy = true
        scope.launch {
            try {
                val chunks = FileImport.chunkParagraphs(d.paragraphs)
                val out = StringBuilder()
                chunks.forEachIndexed { i, chunk ->
                    onStatus("分段翻译中 ${i + 1}/${chunks.size}…")
                    val r = withContext(Dispatchers.IO) {
                        try {
                            Translator.translate(chunk, fromLang, toLang, store, "file")
                        } catch (e: Exception) {
                            "【第${i + 1}段翻译失败：${e.message}】\n$chunk"
                        }
                    }
                    if (out.isNotEmpty()) out.append("\n")
                    out.append(r)
                    translated = out.toString()
                }
                onStatus("文件翻译完成（${chunks.size}段），可朗读译文或一键导出")
                store.addHistory(HistoryItem(
                    d.fullText.take(500), translated.take(500),
                    fromLang, toLang, System.currentTimeMillis()))
            } catch (e: Exception) {
                onStatus("文件翻译失败：${e.message}")
            } finally { busy = false }
        }
    }

    fun ocrScannedPdf() {
        val d = doc ?: return
        val uri = docUri ?: return
        busy = true
        onStatus("扫描件OCR逐页识别中…")
        scope.launch {
            try {
                val paras = withContext(Dispatchers.IO) {
                    val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
                        ?: throw Exception("打不开这个 PDF")
                    val renderer = android.graphics.pdf.PdfRenderer(pfd)
                    val list = mutableListOf<String>()
                    try {
                        val pages = minOf(renderer.pageCount, 50)
                        for (i in 0 until pages) {
                            val page = renderer.openPage(i)
                            val w = 1600
                            val h = (w.toFloat() * page.height / page.width).toInt()
                                .coerceIn(400, 3200)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            page.render(bmp, null, null,
                                android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            page.close()
                            val r = OcrEngine.recognize(bmp, fromLang)
                            bmp.recycle()
                            if (r.text.isNotBlank()) list.addAll(
                                FileImport.splitParagraphs(r.text))
                            withContext(Dispatchers.Main) {
                                onStatus("扫描件OCR识别中 ${i + 1}/$pages 页…")
                            }
                        }
                        if (renderer.pageCount > 50)
                            list.add("（共${renderer.pageCount}页，只识别前50页）")
                    } finally {
                        renderer.close(); pfd.close()
                    }
                    list
                }
                if (paras.isEmpty())
                    onStatus("OCR没识别到文字，扫描太模糊，换清晰版 PDF 试试")
                else {
                    doc = d.copy(paragraphs = paras, note = "")
                    onStatus("OCR完成：${paras.size}段。点「分段翻译」或「朗读原文」")
                }
            } catch (e: Exception) {
                onStatus("扫描件OCR失败：${e.message}")
            } finally { busy = false }
        }
    }

    SectionCard("一键导入文件翻译朗读") {
        Text("支持 TXT / Markdown / Word(.docx) / Excel(.xlsx) / PDF，本地解析不上传。" +
            "导入后分段翻译、朗读原文/译文、一键导出 Word/TXT。" +
            "扫描件 PDF 没文字层会提示逐页 OCR。",
            fontSize = 13.sp, color = Color(0xFF666677), lineHeight = 20.sp)
        EqualButtons(listOf("一键导入文件")) {
            if (!busy) pickFile.launch(arrayOf("*/*"))
        }
        doc?.let { d ->
            Text("${d.name}（${d.format}，${d.paragraphs.size}段，${d.charCount}字）",
                fontSize = 14.sp, fontWeight = FontWeight.Bold)
            if (d.note.isNotEmpty())
                Text(d.note, fontSize = 13.sp, color = Color(0xFFB26A00), lineHeight = 20.sp)
            if (d.paragraphs.isNotEmpty()) {
                Text(d.fullText.take(2000) +
                    if (d.charCount > 2000) "\n…（共${d.charCount}字，只预览前2000字）" else "",
                    fontSize = 14.sp, lineHeight = 22.sp)
                EqualButtons(listOf("分段翻译", "朗读原文"), 0) { i ->
                    if (!busy) {
                        if (i == 0) translateDoc()
                        else speak(d.fullText,
                            if (fromLang == "auto")
                                Translator.detectLang(d.fullText) else fromLang)
                    }
                }
            } else if (d.format == "pdf") {
                EqualButtons(listOf("扫描件OCR识别"), 0) { if (!busy) ocrScannedPdf() }
            }
            if (translated.isNotEmpty()) {
                Text(translated.take(2000) +
                    if (translated.length > 2000) "\n…（译文共${translated.length}字，只预览前2000字）" else "",
                    fontSize = store.fontSize.sp, lineHeight = 24.sp)
                EqualButtons(listOf("朗读译文", "复制译文")) { i ->
                    if (i == 0) speak(translated, toLang)
                    else { copyToClipboard(ctx, translated); onStatus("文件译文已复制") }
                }
                ExportButtons("文件翻译", "君语悦文件翻译导出-${d.name}", makeSections = {
                    listOf("原文（${d.name}）" to d.fullText,
                        "译文（${Langs.byCode(toLang).name}）" to translated)
                }, onStatus = onStatus)
            }
        }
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
        // v1.1.2 OCR accuracy: language-matched model (Latin/Japanese/
        // Chinese, auto votes both), upscale + enhanced variants voted
        // by confidence, noise filtered, text cleaned (OcrEngine).
        onStatus("OCR识别中…")
        scope.launch {
            try {
                val r = withContext(Dispatchers.Default) {
                    OcrEngine.recognize(bmp, fromLang)
                }
                ocrText = r.text
                onStatus(
                    if (r.text.isBlank()) "没识别到文字，换一张清晰图，或把源语言选对再试"
                    else "OCR完成（${r.engine}" +
                        (if (r.confidence > 0f)
                            "，置信度${(r.confidence * 100).toInt()}%" else "") + "）"
                )
            } catch (e: Exception) {
                onStatus("OCR失败：${e.message}")
            }
        }
    }

    val pickImage = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val stream = ctx.contentResolver.openInputStream(uri)
                var bmp = BitmapFactory.decodeStream(stream)
                stream?.close()
                // Honour EXIF orientation: phone photos are often stored
                // sideways; OCR on a rotated image reads garbage.
                try {
                    val exifStream = ctx.contentResolver.openInputStream(uri)
                    val exif = exifStream?.let { ExifInterface(it) }
                    exifStream?.close()
                    val deg = when (exif?.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                    if (bmp != null && deg != 0f) {
                        val m = Matrix().apply { postRotate(deg) }
                        bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    }
                } catch (_: Exception) { }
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
                                Translator.translate(ocrText, fromLang, toLang, store, "ocr")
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
            ExportButtons("OCR翻译", "君语悦OCR翻译导出", makeSections = {
                listOf("识别文字（${Langs.byCode(fromLang).name}）" to ocrText,
                    "译文（${Langs.byCode(toLang).name}）" to translated)
            }, onStatus = onStatus)
        }
    }
}

@Composable
fun SubtitleTab(store: Store, fromLang: String, toLang: String,
                onLang: (String, String) -> Unit, onStatus: (String) -> Unit) {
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
        LangSwapRow(fromLang, toLang, liveOriginal,
            onChange = onLang, onSwapped = { onStatus(it + "（下一次识别起生效）") })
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
        SessionExportButtons("实时字幕", liveOriginal, liveTranslated,
            fromLang, toLang, onStatus)
    }
}

@Composable
fun VoiceTab(store: Store, fromLang: String, toLang: String,
             onLang: (String, String) -> Unit,
             onResult: (String, String) -> Unit, onStatus: (String) -> Unit,
             speak: (String) -> Unit) {
    val ctx = LocalContext.current
    var heard by remember { mutableStateOf(VoiceBus.heard) }
    var translated by remember { mutableStateOf(VoiceBus.translated) }
    var running by remember { mutableStateOf(VoiceBus.running) }
    var autoSpeak by remember { mutableStateOf(store.voiceAutoSpeak) }
    var modelMode by remember { mutableStateOf(store.modelMode) }
    var modelStatus by remember { mutableStateOf(VoskModels.statusText(ctx)) }
    var modelBusy by remember { mutableStateOf(false) }
    var showOnline by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val pickModel = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && !modelBusy) {
            modelBusy = true; modelStatus = "导入离线语音模型中…"
            scope.launch {
                try {
                    val msg = withContext(Dispatchers.IO) {
                        VoskModels.importFromUri(ctx, uri) { modelStatus = it }
                    }
                    modelStatus = msg + "。" + VoskModels.statusText(ctx)
                    modelMode = "local"; store.modelMode = "local"
                } catch (e: Exception) {
                    modelStatus = "导入失败：${e.message}"
                } finally { modelBusy = false }
            }
        }
    }

    DisposableEffect(Unit) {
        VoiceBus.listener = {
            heard = VoiceBus.heard
            translated = VoiceBus.translated
            running = VoiceBus.running
            if (VoiceBus.heard.isNotEmpty() && VoiceBus.translated.isNotEmpty())
                onResult(VoiceBus.heard, VoiceBus.translated)
        }
        onDispose { VoiceBus.listener = null }
    }

    val micPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (!granted) onStatus("没给麦克风权限，语音字幕用不了") }
    val notifPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    SectionCard("语音字幕翻译（没字幕只有声音时用）") {
        Text(
            "听外国电影/视频的声音，自动识别成文字、自动翻译成中文，译文悬浮窗显示在视频上。" +
                "一句翻完自动接着听下一句，不用反复点。\n" +
                "用法：先开悬浮窗权限→点开始→切到电影，把声音外放（戴耳机手机听不到）。" +
                "识别语言跟随文本页「从」语言；选「自动检测」时手机支持就自动识别语言，不支持按英语听。" +
                "视频本身有字幕时，用「实时字幕」框选字幕识别更准；语音适合没字幕只有声音。\n" +
                "v1.0.8：英语/中文/日文三模型直接内置在App里，开箱即用不用下载；" +
                "默认本地模型（离线识别+本机翻译，流畅断网可用、不报错误码12），" +
                "本地不理想可切线上模型。小窗播放时系统可能压低媒体音量，建议全屏+外放调大。",
            fontSize = 14.sp, color = Color(0xFF666677), lineHeight = 22.sp
        )
        LangSwapRow(fromLang, toLang, heard,
            onChange = onLang,
            onSwapped = { onStatus(it + "（识别语言下次开始生效，译文语言立即生效）") })
        Text("模型选择", fontSize = 15.sp, fontWeight = FontWeight.Bold)
        EqualButtons(listOf("本地模型（默认）", "线上模型（选模型）"),
            if (modelMode == "local") 0 else 1) { i ->
            if (i == 0) {
                modelMode = "local"; store.modelMode = "local"
                modelStatus = VoskModels.statusText(ctx)
                onStatus("已切本地模型，断网也能识别翻译")
            } else {
                // v1.0.9：点线上弹出模型选择器（免费引擎+国内外大模型），选完才切
                showOnline = true
            }
        }
        if (showOnline) OnlineModelDialog(store,
            onDone = { msg -> modelMode = "online"; modelStatus = msg; onStatus(msg); showOnline = false },
            onDismiss = { showOnline = false })
        Text("本地模型：内置英语/中文/日文离线识别+本机翻译，流畅、断网可用。线上模型：在线识别翻译，需联网。下方下载按钮是模型损坏时的修复兜底，正常不用点。",
            fontSize = 13.sp, color = Color(0xFF666677), lineHeight = 20.sp)
        Text(modelStatus, fontSize = 14.sp, color = Color(0xFF333344), lineHeight = 21.sp)
        EqualButtons(listOf("下载英语精准125MB", "下载英语轻量40MB")) { i ->
            if (!modelBusy) {
                val spec = if (i == 0) VoskModels.EN_PRECISE else VoskModels.EN_SMALL
                modelBusy = true; modelStatus = "开始下载${spec.label}（建议WiFi）…"
                scope.launch {
                    try {
                        val msg = withContext(Dispatchers.IO) {
                            VoskModels.download(ctx, spec) { modelStatus = it }
                        }
                        modelStatus = msg + "。已切到离线模型，可断网识别英语。"
                        modelMode = "local"; store.modelMode = "local"
                    } catch (e: Exception) {
                        modelStatus = "下载失败：${e.message}"
                    } finally { modelBusy = false }
                }
            }
        }
        // 模型管理共7个按钮：三行等分两两一组，最后一行删除整行拉长（等分对称规则）
        EqualButtons(listOf("下载中文42MB", "下载日文48MB")) { i ->
            if (!modelBusy) {
                val spec = if (i == 0) VoskModels.CN_SMALL else VoskModels.JA_SMALL
                val langName = if (i == 0) "中文" else "日文"
                modelBusy = true; modelStatus = "开始下载${spec.label}（建议WiFi）…"
                scope.launch {
                    try {
                        val msg = withContext(Dispatchers.IO) {
                            VoskModels.download(ctx, spec) { modelStatus = it }
                        }
                        modelStatus = msg + "。已切到离线模型，可断网识别$langName" +
                            if (i == 1) "（文本页「从」选日语后开始语音字幕）。" else "。"
                        modelMode = "local"; store.modelMode = "local"
                    } catch (e: Exception) {
                        modelStatus = "下载失败：${e.message}"
                    } finally { modelBusy = false }
                }
            }
        }
        EqualButtons(listOf("导入模型zip", "测试识别")) { i ->
            if (!modelBusy) {
                if (i == 0) pickModel.launch(arrayOf("*/*"))
                else {
                    modelBusy = true; modelStatus = "测试离线模型中（加载模型要几秒）…"
                    scope.launch {
                        try {
                            val lang = VoskModels.langFor(fromLang) ?: "en"
                            modelStatus = withContext(Dispatchers.IO) {
                                VoskModels.testLoad(ctx, lang)
                            }
                        } catch (e: Exception) {
                            modelStatus = "测试失败：${e.message}"
                        } finally { modelBusy = false }
                    }
                }
            }
        }
        EqualButtons(listOf("删除模型")) { _ ->
            if (!modelBusy) {
                modelStatus = VoskModels.deleteAll(ctx) + "。" + VoskModels.statusText(ctx)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("译文自动朗读", Modifier.weight(1f))
            Switch(autoSpeak, { autoSpeak = it; store.voiceAutoSpeak = it })
        }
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
            EqualButtons(listOf("开始语音字幕翻译"), 0) {
                val offlineLang = VoskModels.langFor(fromLang)
                when {
                    !Settings.canDrawOverlays(ctx) -> onStatus("先开启悬浮窗权限再开始")
                    modelMode == "local" && offlineLang != null &&
                        VoskModels.installedDir(ctx, offlineLang) == null &&
                        !VoskModels.hasBundled(ctx, offlineLang) -> {
                        modelStatus = VoskModels.statusText(ctx)
                        onStatus("本地模型还没就绪：先点上方下载按钮修复（英语精准125MB/中文42MB/日文48MB），" +
                            "或切到「线上模型」")
                    }
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED ->
                        micPerm.launch(Manifest.permission.RECORD_AUDIO)
                    else -> {
                        if (android.os.Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED
                        ) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                        ctx.startService(Intent(ctx, OverlayService::class.java))
                        ContextCompat.startForegroundService(
                            ctx, Intent(ctx, VoiceSubtitleService::class.java))
                        running = true
                        onStatus("语音字幕已开始，切到电影外放声音看悬浮译文")
                    }
                }
            }
        } else {
            EqualButtons(listOf("停止语音字幕")) {
                ctx.startService(Intent(ctx, VoiceSubtitleService::class.java).apply {
                    action = "STOP"
                })
                ctx.stopService(Intent(ctx, OverlayService::class.java))
                running = false
                onStatus("语音字幕已停止")
            }
        }
        if (heard.isNotEmpty()) Text("听到：$heard", fontSize = 15.sp, lineHeight = 24.sp)
        if (translated.isNotEmpty()) {
            Text(translated, fontSize = store.fontSize.sp, lineHeight = 26.sp)
            EqualButtons(listOf("朗读译文", "复制译文")) { i ->
                if (i == 0) speak(translated) else copyToClipboard(ctx, translated)
            }
        }
        SessionExportButtons("语音翻译", heard, translated,
            fromLang, toLang, onStatus)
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
    // v1.1.2 全文记录：会话列表 + 详情（全文/分段切换 + Word/TXT 导出）
    var transcriptVersion by remember { mutableStateOf(0) }
    val sessions = remember(version, transcriptVersion) { TranscriptStore.list(ctx) }
    var openSessionId by remember { mutableStateOf(0L) }
    val openSession = sessions.firstOrNull { it.id == openSessionId }
    if (openSession != null) {
        TranscriptDetail(openSession,
            onBack = { openSessionId = 0L },
            onDelete = {
                TranscriptStore.delete(ctx, openSession.id)
                openSessionId = 0L; transcriptVersion++
                onStatus("这条全文记录已删除")
            },
            onStatus = onStatus)
        return
    }
    SectionCard("全文记录（${sessions.size}次）") {
        Text("实时字幕/语音翻译从开始到结束自动记录：点一次看完整记录，" +
            "全文和分段都能一键导出 Word / TXT。" +
            if (TranscriptStore.isRecording()) "（正在记录中…）" else "",
            fontSize = 13.sp, color = Color(0xFF666677), lineHeight = 20.sp)
        if (sessions.isEmpty())
            Text("还没有全文记录：开始一次实时字幕或语音翻译，结束后这里就有完整记录。",
                color = Color(0xFF777788), fontSize = 14.sp)
        sessions.take(20).forEach { ses ->
            val fmt2 = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
            Card(Modifier.fillMaxWidth().clickable { openSessionId = ses.id },
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Bg),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${ses.kind} · ${fmt2.format(Date(ses.start))} · ${ses.segments.size}段 · 约${ses.durationSec()}秒" +
                        if (ses.ended) "" else " · 记录中",
                        fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text(ses.fullDst().ifEmpty { ses.fullSrc() }, fontSize = 14.sp,
                        color = Color(0xFF555566), maxLines = 2)
                }
            }
        }
        if (sessions.isNotEmpty()) EqualButtons(listOf("清空全文记录")) {
            TranscriptStore.clear(ctx); transcriptVersion++
            onStatus("全文记录已清空")
        }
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


/**
 * 一键导出按钮组 v1.1.2 补充（Han 要求文本/OCR/字幕/语音都支持）：
 * 分享Word/分享TXT/保存Word/保存TXT 四等分按钮。
 * makeSections 在点击时取当前内容，空内容不导出并提示。
 */
@Composable
fun ExportButtons(kind: String, title: String,
                  makeSections: () -> List<Pair<String, String>>,
                  onStatus: (String) -> Unit) {
    val ctx = LocalContext.current
    var pendingSave by remember { mutableStateOf<String?>(null) }
    fun sectionsOrNull(): List<Pair<String, String>>? {
        val sec = makeSections().filter { it.second.isNotBlank() }
        if (sec.isEmpty()) { onStatus("还没有可导出的内容，先翻译/识别出结果"); return null }
        return sec
    }
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val ext = pendingSave; pendingSave = null
        if (uri != null && ext != null) {
            val sec = sectionsOrNull() ?: return@rememberLauncherForActivityResult
            try {
                val bytes = if (ext == "docx") TranscriptExport.buildGenericDocx(title, sec)
                    else TranscriptExport.buildGenericTxt(title, sec).toByteArray(Charsets.UTF_8)
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                onStatus("已保存${kind} " + if (ext == "docx") "Word 文档" else "TXT 文档")
            } catch (e: Exception) { onStatus("保存失败：${e.message}") }
        }
    }
    fun shareExport(ext: String) {
        val sec = sectionsOrNull() ?: return
        try {
            val name = TranscriptExport.genericFileName(kind, ext)
            val file = File(ctx.cacheDir, name)
            if (ext == "docx") file.writeBytes(TranscriptExport.buildGenericDocx(title, sec))
            else file.writeText(TranscriptExport.buildGenericTxt(title, sec), Charsets.UTF_8)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                ctx, "${ctx.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = if (ext == "docx")
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                    else "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(send, "导出$kind"))
        } catch (e: Exception) { onStatus("导出失败：${e.message}") }
    }
    Text("一键导出（Word 真 .docx / TXT，分享或保存到文件）",
        fontSize = 13.sp, color = Color(0xFF666677))
    EqualButtons(listOf("分享Word文档", "分享TXT文档"), 0) { i ->
        shareExport(if (i == 0) "docx" else "txt")
    }
    EqualButtons(listOf("保存Word到文件", "保存TXT到文件")) { i ->
        val ext = if (i == 0) "docx" else "txt"
        if (sectionsOrNull() != null) {
            pendingSave = ext
            saveLauncher.launch(TranscriptExport.genericFileName(kind, ext))
        }
    }
}

/**
 * 字幕/语音页导出 v1.1.2 补充：导最近一次全文记录，全文/分段切换；
 * 还没记录时导当前一句。Word+TXT，分享+保存。
 */
@Composable
fun SessionExportButtons(kind: String, liveSrc: String, liveDst: String,
                         fromLang: String, toLang: String,
                         onStatus: (String) -> Unit) {
    val ctx = LocalContext.current
    var mode by remember { mutableStateOf("full") }
    EqualButtons(listOf("导出全文", "导出分段"),
        if (mode == "full") 0 else 1) { mode = if (it == 0) "full" else "segments" }
    ExportButtons(kind, "君语悦${kind}记录导出", makeSections = {
        val session = TranscriptStore.list(ctx).firstOrNull { it.kind == kind }
            ?: if (liveSrc.isNotBlank() || liveDst.isNotBlank()) {
                val now = System.currentTimeMillis()
                TranscriptSession(now, kind, now, now, true, fromLang, toLang,
                    mutableListOf(TranscriptSegment(now, liveSrc, liveDst, fromLang, toLang)))
            } else null
        if (session == null || session.segments.isEmpty()) emptyList()
        else if (mode == "full") listOf(
            "原文全文（${session.segments.size}段）" to session.fullSrc(),
            "译文全文" to session.fullDst())
        else listOf("分段记录（${session.segments.size}段）" to
            session.segments.mapIndexed { i, g ->
                "[${TranscriptExport.relTime(session, g.time)}] 第${i + 1}段\n原文：${g.src}\n译文：${g.dst}"
            }.joinToString("\n\n"))
    }, onStatus = onStatus)
}

/**
 * 全文记录详情 v1.1.2：全文/分段切换查看，导出 Word(.docx真格式)/TXT，
 * 分享（系统分享选App）或保存到文件（系统文件选择器选位置）。
 */
@Composable
fun TranscriptDetail(session: TranscriptSession, onBack: () -> Unit,
                     onDelete: () -> Unit, onStatus: (String) -> Unit) {
    val ctx = LocalContext.current
    var mode by remember { mutableStateOf("full") } // full 全文 / segments 分段
    var pendingSave by remember { mutableStateOf<Pair<String, String>?>(null) } // mode to ext
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val req = pendingSave; pendingSave = null
        if (uri != null && req != null) {
            try {
                val bytes = if (req.second == "docx") TranscriptExport.buildDocx(session, req.first)
                    else TranscriptExport.buildTxt(session, req.first).toByteArray(Charsets.UTF_8)
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                onStatus("已保存${if (req.first == "full") "全文" else "分段"} " +
                    if (req.second == "docx") "Word 文档" else "TXT 文档")
            } catch (e: Exception) {
                onStatus("保存失败：${e.message}")
            }
        }
    }
    fun shareExport(m: String, ext: String) {
        try {
            val name = TranscriptExport.fileName(session, m, ext)
            val file = File(ctx.cacheDir, name)
            if (ext == "docx") file.writeBytes(TranscriptExport.buildDocx(session, m))
            else file.writeText(TranscriptExport.buildTxt(session, m), Charsets.UTF_8)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                ctx, "${ctx.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = if (ext == "docx")
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                    else "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, TranscriptExport.title(session))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(send, "导出全文记录"))
        } catch (e: Exception) {
            onStatus("导出失败：${e.message}")
        }
    }
    SectionCard(TranscriptExport.title(session)) {
        Text("${Langs.byCode(session.from).name} → ${Langs.byCode(session.to).name} · " +
            "${session.segments.size}段 · 约${session.durationSec()}秒" +
            if (session.ended) "" else " · 记录中（停止后更完整）",
            fontSize = 13.sp, color = Color(0xFF666677))
        EqualButtons(listOf("完整记录（全文）", "分段记录"),
            if (mode == "full") 0 else 1) { mode = if (it == 0) "full" else "segments" }
        val preview = if (mode == "full")
            "【原文全文】\n${session.fullSrc()}\n\n【译文全文】\n${session.fullDst()}"
        else session.segments.mapIndexed { i, g ->
            "[${TranscriptExport.relTime(session, g.time)}] 第${i + 1}段\n原文：${g.src}\n译文：${g.dst}"
        }.joinToString("\n\n").ifEmpty { "还没有记录到内容" }
        Text(preview, fontSize = 15.sp, lineHeight = 24.sp)
        Text("一键导出（当前看的是${if (mode == "full") "全文" else "分段"}，导出的就是这一份；" +
            "Word 是真 .docx，Word/WPS 直接打开）",
            fontSize = 13.sp, color = Color(0xFF666677), lineHeight = 20.sp)
        EqualButtons(listOf("分享Word文档", "分享TXT文档"), 0) { i ->
            shareExport(mode, if (i == 0) "docx" else "txt")
        }
        EqualButtons(listOf("保存Word到文件", "保存TXT到文件")) { i ->
            val ext = if (i == 0) "docx" else "txt"
            pendingSave = mode to ext
            saveLauncher.launch(TranscriptExport.fileName(session, mode, ext))
        }
        EqualButtons(listOf("返回记录列表", "删除这条记录")) { i ->
            if (i == 0) onBack() else onDelete()
        }
    }
}

@Composable
fun SettingsTab(store: Store, engine: String, onEngine: (String) -> Unit,
                onStatus: (String) -> Unit, onContact: () -> Unit) {
    var showOnline by remember { mutableStateOf(false) }
    var onlineLabel by remember { mutableStateOf(onlineSelectionLabel(store)) }
    var fontSize by remember { mutableStateOf(store.fontSize.toFloat()) }
    var alpha by remember { mutableStateOf(store.overlayAlpha.toFloat()) }
    var autoCopy by remember { mutableStateOf(store.autoCopy) }
    var showOriginal by remember { mutableStateOf(store.showOriginal) }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var gemmaStatus by remember { mutableStateOf(GemmaLocal.statusText(ctx)) }
    var gemmaUrl by remember { mutableStateOf(store.gemmaUrl) }
    var gemmaToken by remember { mutableStateOf(store.gemmaHfToken) }
    var gemmaBusy by remember { mutableStateOf(false) }
    val pickGemma = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && !gemmaBusy) {
            gemmaBusy = true; gemmaStatus = "导入Gemma模型中…"
            scope.launch {
                try {
                    val name = withContext(Dispatchers.IO) {
                        GemmaLocal.importFromUri(ctx, uri) { gemmaStatus = it }
                    }
                    gemmaStatus = "导入完成：$name。已切到Gemma本地引擎。"
                    onEngine("gemma")
                } catch (e: Exception) {
                    gemmaStatus = "导入失败：${e.message}"
                } finally { gemmaBusy = false }
            }
        }
    }
    var modelMode by remember { mutableStateOf(store.modelMode) }
    var apiOn by remember { mutableStateOf(ApiConfig.enabled(ctx)) }
    var apiToken by remember { mutableStateOf(ApiConfig.token(ctx)) }
    var colorIndex by remember { mutableStateOf(store.buttonColorIndex) }
    var soundIndex by remember { mutableStateOf(store.clickSoundIndex) }
    var soundOn by remember { mutableStateOf(store.clickSoundOn) }
    var ctxOn by remember { mutableStateOf(store.contextCorrect) }
    var ctxCount by remember { mutableStateOf(store.contextCount) }
    var ctxSummary by remember { mutableStateOf(ContextMemory.summary()) }

    SectionCard("API与MCP（给别的软件调用）") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("开放API/MCP服务（默认关，打开才对外）", Modifier.weight(1f))
            Switch(apiOn, {
                apiOn = it; ApiConfig.setEnabled(ctx, it)
                onStatus(if (it) "API/MCP已开启：${ApiConfig.baseUrl()}" else "API/MCP已关闭")
            })
        }
        Text("地址：${ApiConfig.baseUrl()}（局域网，端口18765）\n" +
            "MCP地址：${ApiConfig.baseUrl()}/mcp\n" +
            "Token：$apiToken\n" +
            "接口：GET /health、POST /translate、POST /ocr、GET /asr/status、GET /models、POST /mcp。" +
            "全部要带 Token：Authorization: Bearer <Token>。只在局域网，不做公网穿透。",
            fontSize = 13.sp, color = Color(0xFF333344), lineHeight = 20.sp)
        EqualButtons(listOf("复制MCP配置", "复制Token")) { i ->
            if (i == 0) {
                copyToClipboard(ctx, "{\"mcpServers\":{\"junyuyue\":{\"url\":\"${ApiConfig.baseUrl()}/mcp\"," +
                    "\"headers\":{\"Authorization\":\"Bearer $apiToken\"}}}}")
                onStatus("MCP配置已复制，粘到别的软件/Agent的MCP设置里")
            } else {
                copyToClipboard(ctx, apiToken); onStatus("Token已复制")
            }
        }
        EqualButtons(listOf("复制调用示例", "重置Token")) { i ->
            if (i == 0) {
                copyToClipboard(ctx, "curl -X POST ${ApiConfig.baseUrl()}/translate " +
                    "-H \"Authorization: Bearer $apiToken\" -H \"Content-Type: application/json\" " +
                    "-d '{\"text\":\"hello\",\"from\":\"en\",\"to\":\"zh-CN\",\"engine\":\"local\"}'")
                onStatus("调用示例已复制")
            } else {
                apiToken = ApiConfig.resetToken(ctx)
                onStatus("Token已重置，旧Token立即失效，别的软件要换新Token")
            }
        }
    }
    SectionCard("模型选择") {
        EqualButtons(listOf("本地模型（默认）", "线上模型（选模型）"),
            if (modelMode == "local") 0 else 1) { i ->
            if (i == 0) {
                modelMode = "local"; store.modelMode = "local"
                onStatus("已切本地模型，断网也能识别翻译")
            } else showOnline = true
        }
        Text("当前线上选择：$onlineLabel", fontSize = 14.sp, color = Color(0xFF333344))
        if (showOnline) OnlineModelDialog(store,
            onDone = { msg ->
                modelMode = "online"; onlineLabel = onlineSelectionLabel(store)
                onEngine(store.engine); onStatus(msg); showOnline = false
            },
            onDismiss = { showOnline = false })
        Text("本地模型：英语/中文/日文三模型内置在App里，离线识别+本机翻译，流畅、断网可用、不报错误码12。线上模型：在线识别+在线翻译（下方引擎），需联网，本地不理想时切。切换即时生效，重启保留。",
            fontSize = 13.sp, color = Color(0xFF666677), lineHeight = 20.sp)
    }
    SectionCard("翻译引擎") {
        EqualButtons(listOf("本机离线", "Google免费翻译（免Key）", "MyMemory免费翻译（免Key）"),
            listOf("mlkit", "google", "mymemory").indexOf(engine)) { i ->
            onEngine(listOf("mlkit", "google", "mymemory")[i])
        }
        EqualButtons(listOf("Gemma本地", "线上大模型（选）"),
            listOf("gemma", "llm").indexOf(engine)) { i ->
            if (i == 0) { onEngine("gemma"); gemmaStatus = GemmaLocal.statusText(ctx) }
            else showOnline = true
        }
        Text("本机离线：首次用每种语言下载约30MB模型（需联网一次），之后断网也能翻、无额度。Gemma本地：模型已打包进App，首次使用自动解压，断网翻译、无额度、不用Token。Google/MyMemory免费需联网且可能被限流。线上大模型：点「线上模型」选国内DeepSeek/通义Qwen/豆包/文心/混元/GLM智谱/Kimi/MiniMax或国外OpenAI/Gemini/Claude，填自己的Key（本地加密存），选模型名可测试连接；没Key用不了，不假装可用。",
            fontSize = 13.sp, color = Color(0xFF666677), lineHeight = 20.sp)
        Text("当前线上选择：$onlineLabel", fontSize = 14.sp, color = Color(0xFF333344))
        EqualButtons(listOf("选择线上模型（填Key/选模型/测试）")) { showOnline = true }
    }
    SectionCard("Gemma本地模型") {
        Text(gemmaStatus, fontSize = 14.sp, color = Color(0xFF333344))
        Text("模型已打包进App：选「Gemma本地」引擎直接用，首次自动解压（约529MB，等几十秒），不用下载、不用Token、断网也能翻。「下载Gemma」是模型损坏时的修复：默认免Token镜像源，失败自动切官方源（官方需同意条款+Token填下方），进度显示当前源。也可以「导入模型文件」选 gemma3-1b-it-int4.task。",
            fontSize = 13.sp, color = Color(0xFF666677), lineHeight = 20.sp)
        EqualButtons(listOf("下载Gemma", "导入模型文件")) { i ->
            if (!gemmaBusy) {
                if (i == 1) pickGemma.launch(arrayOf("*/*"))
                else {
                    gemmaBusy = true; gemmaStatus = "开始下载Gemma（${GemmaLocal.APPROX_SIZE}，免Token镜像源优先）…"
                    scope.launch {
                        try {
                            val name = withContext(Dispatchers.IO) {
                                GemmaLocal.download(ctx, gemmaUrl, gemmaToken) { gemmaStatus = it }
                            }
                            gemmaStatus = "下载完成：$name。已切到Gemma本地引擎，可断网翻译。"
                            onEngine("gemma")
                        } catch (e: Exception) {
                            gemmaStatus = "下载失败：${e.message}"
                        } finally { gemmaBusy = false }
                    }
                }
            }
        }
        EqualButtons(listOf("测试Gemma", "删除模型")) { i ->
            if (!gemmaBusy) {
                if (i == 1) {
                    GemmaLocal.delete(ctx)
                    gemmaStatus = "模型已删除。" + GemmaLocal.statusText(ctx)
                } else {
                    gemmaBusy = true; gemmaStatus = "Gemma测试中（首次加载模型较慢）…"
                    scope.launch {
                        try {
                            val out = withContext(Dispatchers.IO) {
                                GemmaLocal.translate(ctx, "Hello, how are you today?", "en", "zh-CN")
                            }
                            gemmaStatus = "Gemma测试成功：Hello, how are you today? → $out"
                            onEngine("gemma")
                        } catch (e: Exception) {
                            gemmaStatus = "Gemma测试失败：${e.message}"
                        } finally { gemmaBusy = false }
                    }
                }
            }
        }
        OutlinedTextField(gemmaUrl, { gemmaUrl = it; store.gemmaUrl = it },
            Modifier.fillMaxWidth(), label = { Text("Gemma模型下载地址") }, singleLine = true)
        OutlinedTextField(gemmaToken, { gemmaToken = it; store.gemmaHfToken = it },
            Modifier.fillMaxWidth(), label = { Text("Hugging Face Token（仅官方源需要，可不填）") }, singleLine = true)
    }
    SectionCard("按钮颜色（12种）") {
        Text("点一种，全App按钮立即统一变色。当前：${ButtonColors[colorIndex].first}",
            fontSize = 13.sp, color = Color(0xFF666677))
        ButtonColors.chunked(4).forEachIndexed { row, chunk ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                chunk.forEachIndexed { col, (name, color) ->
                    val idx = row * 4 + col
                    Button(
                        onClick = {
                            colorIndex = idx
                            store.buttonColorIndex = idx
                            UiState.buttonColorIndex = idx
                            if (soundOn) ClickSounds.play(soundIndex)
                        },
                        modifier = Modifier.weight(1f).height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = color, contentColor = Color.White
                        ),
                        border = if (idx == colorIndex)
                            androidx.compose.foundation.BorderStroke(3.dp, Color(0xFF222233))
                        else null,
                        contentPadding = PaddingValues(horizontal = 2.dp)
                    ) {
                        Text(if (idx == colorIndex) "✓$name" else name,
                            fontSize = 13.sp, maxLines = 1)
                    }
                }
            }
        }
    }
    SectionCard("点击音效（12种）") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("按钮点击音效", Modifier.weight(1f))
            Switch(soundOn, { soundOn = it; store.clickSoundOn = it })
        }
        Text("点一种立即试听，之后所有按钮都是这个声音。当前：${ClickSounds.names[soundIndex]}",
            fontSize = 13.sp, color = Color(0xFF666677))
        ClickSounds.names.chunked(4).forEachIndexed { row, chunk ->
            EqualButtons(chunk, if (soundIndex / 4 == row) soundIndex % 4 else -1,
                playSound = false) { col ->
                soundIndex = row * 4 + col
                store.clickSoundIndex = soundIndex
                ClickSounds.play(soundIndex)
            }
        }
    }
    SectionCard("上下文纠正翻译（更准确）") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("结合上下文纠正翻译（默认开）", Modifier.weight(1f))
            Switch(ctxOn, { ctxOn = it; store.contextCorrect = it
                if (!it) { ContextMemory.clearAll(); ctxSummary = ContextMemory.summary() } })
        }
        Text("翻译时带上前几段原文+译文：代词指代按前文确定、人名术语前后一致、" +
            "字幕断句补全意思。字幕/语音/文本/OCR/文件各记各的，换语言自动清空，" +
            "15分钟没新内容自动过期。Gemma/大模型把前文写进提示词；免费引擎把前文" +
            "拼接一起翻再截本段。当前记忆：$ctxSummary",
            fontSize = 13.sp, color = Color(0xFF666677), lineHeight = 20.sp)
        Text("带前几段上下文：")
        EqualButtons(listOf("前2段", "前3段（推荐）", "前5段"),
            listOf(2, 3, 5).indexOf(ctxCount)) { i ->
            ctxCount = listOf(2, 3, 5)[i]; store.contextCount = ctxCount
        }
        EqualButtons(listOf("清空上下文记忆")) {
            ContextMemory.clearAll(); ctxSummary = ContextMemory.summary()
            onStatus("上下文记忆已清空，下一段从零开始")
        }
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
    SectionCard("朗读（TTS）") {
        Text("当前朗读方式：" + TtsSpeaker.lastMode + "。系统语音没装/缺语言包时自动切在线朗读（Google免费语音，中英日，需联网）。点下面测试中/英/日朗读。",
            fontSize = 13.sp, color = Color(0xFF666677), lineHeight = 20.sp)
        EqualButtons(listOf("测试中文朗读", "测试英文朗读", "测试日文朗读")) { i ->
            val (txt, code) = when (i) {
                0 -> "你好，这是君语悦中文朗读测试。" to "zh-CN"
                1 -> "Hello, this is Junyuyue English speech test." to "en"
                else -> "こんにちは、君語悦の日本語テストです。" to "ja"
            }
            TtsSpeaker(ctx).speak(txt, code) { ok, msg ->
                onStatus(msg)
                if (!ok) Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
        EqualButtons(listOf("打开系统TTS设置（装语言包）")) {
            if (!TtsSpeaker.openSystemTtsSettings(ctx))
                onStatus("打不开系统TTS设置：请手动到手机 设置→系统→语言→文字转语音")
            else onStatus("已打开系统TTS设置：在引擎里下载中文/英文/日文语音包")
        }
    }
    SectionCard("帮助说明") {
        Text(
            "文本：输入/粘贴/分享进来，点翻译。\n" +
                "文件导入：文本页下方「一键导入文件」选 TXT/Markdown/Word(.docx)/Excel(.xlsx)/PDF，本地解析提取文字→分段翻译→朗读原文/译文→一键导出Word/TXT。扫描件PDF没文字层点「扫描件OCR识别」逐页识别。\n" +
                "OCR：拍照或选图识别文字再翻译。源语言选对识别更准（英语选英语、日语选日语）；自动检测会双模型投票。实时字幕框选区域贴紧字幕行、区域别太大，识别更准。\n" +
                "字幕：选区域→开悬浮窗权限→开始实时字幕→录屏选整个屏幕→切到电影，全屏横屏自动适配。\n" +
                "语音：没字幕只有声音时，英语/中文/日文模型已内置App开箱即用（听日语先在文本页「从」选日语）→开悬浮窗权限→开始语音字幕翻译→切到电影外放，自动识别翻译悬浮显示，断网也能用、不报错误码12。模型选择：本地模型（默认，离线识别+本机翻译）/线上模型（在线识别翻译），语音页和设置页都能切。下载/导入zip是模型损坏时的修复兜底，可测试、删除。\n" +
                "Gemma本地：模型已打包进App，选Gemma本地引擎直接用（首次自动解压），不用下载不用Token，断网翻译；下载/导入是修复兜底。\n" +
                "朗读：文本页朗读原文/朗读译文、语音页朗读译文，中英日都可读；系统语音不可用自动切在线朗读（需联网），设置→朗读可测中英日、看当前方式、打开系统TTS设置装引擎。\n" +
                "线上模型：点「线上模型」选免费引擎或国内外大模型（DeepSeek/通义/豆包/文心/混元/GLM/Kimi/MiniMax/OpenAI/Gemini/Claude），填Key、选模型、测试连接，保存后线上翻译就用它。\n" +
                "API与MCP：设置→API与MCP打开开关（默认关），别的软件用局域网地址+Token调用翻译/OCR/模型清单，MCP配置可一键复制。\n" +
                "按钮颜色/点击音效：设置里各12种，点选立即生效，音效可关。\n" +
                "历史：点记录回填，星标收藏，可导出Anki。全文记录：实时字幕/语音翻译自动记完整过程，历史→全文记录看全文/分段，一键导出Word/TXT分享或保存。四页一键导出：文本页（原文+译文）、OCR页（识别文字+译文）、字幕/语音页（最近一次记录，导出全文/导出分段切换）都有分享Word/分享TXT/保存Word/保存TXT四按钮。\n" +
                "快捷键（外接键盘）：Ctrl+T翻译，Ctrl+L版本。\n" +
                "说明：手机沙盒不能像电脑版那样注入游戏取字，君语悦用屏幕识别替代，效果一样看译文。",
            fontSize = 14.sp, lineHeight = 23.sp
        )
        EqualButtons(listOf("联系作者 QQ 710013903", "检查更新")) { i ->
            if (i == 0) onContact() else onStatus("当前 v1.1.4，已是最新（发布页有新版时会提示）")
        }
    }
}

/** 当前线上选择一句话（设置页显示）。 */
fun onlineSelectionLabel(store: Store): String = when (store.engine) {
    "google" -> "免费引擎 Google（免Key，可能限流）"
    "mymemory" -> "免费引擎 MyMemory（免Key，有额度）"
    "llm" -> {
        val p = LlmProviders.byId(store.onlineProvider)
        "${p.name} / ${store.llmModel(p.id)}" +
            if (store.llmKey(p.id).isBlank()) "（还没填Key，用不了）" else "（Key已填）"
    }
    else -> "未选（点「线上模型」选）"
}

/**
 * 线上模型选择器 v1.0.9：点「线上模型」弹出。
 * 免费引擎2 + 国内大模型8 + 国外大模型3 + 自定义1；选供应商→选/填模型名
 * →填Key（本地加密）→测试连接→保存并使用。等分按钮网格。
 */
@Composable
fun OnlineModelDialog(store: Store, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var sel by remember { mutableStateOf(
        when (store.engine) { "google", "mymemory" -> store.engine; else -> store.onlineProvider }) }
    var model by remember { mutableStateOf(store.llmModel(store.onlineProvider)) }
    var key by remember { mutableStateOf(store.llmKey(store.onlineProvider)) }
    var base by remember { mutableStateOf(store.llmBase(store.onlineProvider)) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val isFree = sel == "google" || sel == "mymemory"
    val provider = LlmProviders.byId(sel)

    fun pickProvider(id: String) {
        sel = id
        if (id != "google" && id != "mymemory") {
            model = store.llmModel(id); key = store.llmKey(id); base = store.llmBase(id)
            status = if (key.isBlank())
                "${LlmProviders.byId(id).name}：填Key后点测试连接（${LlmProviders.byId(id).keyHint}）"
            else "${LlmProviders.byId(id).name}：Key已保存，可测试连接或直接保存使用"
        } else {
            status = if (id == "google") "Google免费引擎：免Key，需联网，可能被限流/验证码"
                     else "MyMemory免费引擎：免Key，需联网，有免费额度"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择线上模型") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("免费引擎（免Key）", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                EqualButtons(listOf("Google免费翻译（免Key）", "MyMemory免费翻译（免Key）"),
                    listOf("google", "mymemory").indexOf(sel)) { i ->
                    pickProvider(listOf("google", "mymemory")[i])
                }
                Text("国内大模型（填自己的Key）", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                LlmProviders.all.filter { it.region == "国内" }.chunked(2).forEach { row ->
                    EqualButtons(row.map { it.name },
                        row.indexOfFirst { it.id == sel }) { i -> pickProvider(row[i].id) }
                }
                Text("国外大模型（填Key，需国外网络）", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                val foreign = LlmProviders.all.filter { it.region != "国内" }
                foreign.chunked(2).forEach { row ->
                    EqualButtons(row.map { it.name },
                        row.indexOfFirst { it.id == sel }) { i -> pickProvider(row[i].id) }
                }
                if (!isFree) {
                    Text("${provider.name} 模型名（点选或自己改）",
                        fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    provider.models.chunked(2).forEach { row ->
                        EqualButtons(row, row.indexOf(model)) { i -> model = row[i] }
                    }
                    OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(),
                        label = { Text("模型名 Model（可自定义）") }, singleLine = true)
                    OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(),
                        label = { Text("${provider.name} API Key（本地加密存）") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(base, { base = it }, Modifier.fillMaxWidth(),
                        label = { Text("接口地址 Base URL") }, singleLine = true)
                    Text("Key只存在你手机里并加密，不上传、不写日志。没Key这个模型用不了，不会假装可用。",
                        fontSize = 12.sp, color = Color(0xFF666677), lineHeight = 18.sp)
                }
                if (status.isNotEmpty())
                    Text(status, fontSize = 14.sp, color = Color(0xFF333344), lineHeight = 21.sp)
                EqualButtons(listOf(if (busy) "测试中…" else "测试连接", "保存并使用"), 1) { i ->
                    if (busy) return@EqualButtons
                    if (isFree) {
                        if (i == 0) {
                            busy = true; status = "测试免费引擎中…"
                            scope.launch {
                                try {
                                    val prev = store.engine; store.engine = sel
                                    val out = withContext(Dispatchers.IO) {
                                        Translator.translateMode("hello", "en", "zh-CN", store, "online", "test")
                                    }
                                    status = "连接成功：${if (sel == "google") "Google" else "MyMemory"} hello→$out"
                                    store.engine = prev
                                } catch (e: Exception) {
                                    status = "测试失败：${e.message}"
                                } finally { busy = false }
                            }
                        } else {
                            store.engine = sel; store.modelMode = "online"
                            onDone("已切线上模型：${if (sel == "google") "Google免费引擎" else "MyMemory免费引擎"}，需联网")
                        }
                    } else {
                        // 先落盘当前填写，测试/保存都用这份
                        store.setOnlineProvider(sel)
                        store.setLlmModel(sel, model.trim())
                        store.setLlmKey(sel, key)
                        store.setLlmBase(sel, base.trim())
                        if (i == 0) {
                            if (key.isBlank()) {
                                status = "还没填Key：${provider.name}的Key在${provider.keyHint}，填了再测"
                            } else {
                                busy = true; status = "测试${provider.name}连接中…"
                                scope.launch {
                                    try {
                                        status = withContext(Dispatchers.IO) {
                                            LlmClient.testConnection(store, sel)
                                        }
                                    } catch (e: Exception) {
                                        status = "测试失败：${e.message}"
                                    } finally { busy = false }
                                }
                            }
                        } else {
                            if (key.isBlank()) {
                                status = "还没填Key，不能保存使用：填${provider.name}的Key，或选上方免费引擎"
                            } else {
                                store.engine = "llm"; store.modelMode = "online"
                                onDone("已切线上模型：${provider.name} / ${model.trim()}，线上翻译用它")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}
