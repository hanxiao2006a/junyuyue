package com.han.junyuyue

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * 自带离线语音识别模型（Vosk，Apache-2.0，完全在本机跑）。
 *
 * 为什么加这个：Han 的 OPPO 默认识别服务不支持英语，系统路线报
 * 错误码12。离线模型不依赖 OPPO/Google 任何系统识别服务，
 * 下载一次模型后断网也能听英语/中文/日语，不会再报错误码12。
 *
 * 选型（官方口径，alphacephei.com/vosk/models）：
 *  - 英语精准 vosk-model-en-us-0.22-lgraph：下载约125MB（官方标128M），
 *    词错误率 7.82（LibriSpeech）/ 8.20（TEDLIUM），Apache 2.0。
 *  - 英语轻量 vosk-model-small-en-us-0.15：下载约40MB，
 *    词错误率 9.85 / 10.38，内存约300MB，Apache 2.0。
 *  - 中文轻量 vosk-model-small-cn-0.22：下载约42MB，
 *    字错误率口径见官方页（SpeechIO/THCHS），Apache 2.0。
 *  - 日文轻量 vosk-model-small-ja-0.22：下载约48MB，
 *    字错误率 9.52（CSJ）/ 17.07（TED10K），Apache 2.0。
 *    日文大模型 vosk-model-ja-0.22 约1GB、字错误率 8.40/13.91，
 *    但官方注明大模型为服务器用、最高需16GB内存，手机跑不动，
 *    故选轻量版（内存约300MB）。
 * v1.0.8 起英语精准+中文+日文三模型直接集成进 APK（assets/asr-models/，
 * 构建时由 Actions 从官方直链下载校验后放入，模型文件不进 Git 仓库），
 * 首次使用自动解压到内部存储，开箱即用不用下载。应用内下载（断点续传）
 * /导入 zip 保留作模型损坏时的修复兜底。下载/解压后用内置 SHA-256
 * 校验，校验不过自动删掉，不装坏模型。
 */
data class AsrModelSpec(
    val id: String,          // 安装目录名
    val lang: String,        // "en" / "zh-CN" / "ja"
    val label: String,       // 给用户看的名字
    val fileName: String,    // zip 文件名
    val url: String,         // 官方直链，无需注册/Token
    val sizeBytes: Long,     // 官方直链实测字节数
    val sha256: String       // 官方文件实测 SHA-256
)

object VoskModels {
    val EN_PRECISE = AsrModelSpec(
        id = "vosk-model-en-us-0.22-lgraph",
        lang = "en",
        label = "英语精准模型（约125MB）",
        fileName = "vosk-model-en-us-0.22-lgraph.zip",
        url = "https://alphacephei.com/vosk/models/vosk-model-en-us-0.22-lgraph.zip",
        sizeBytes = 130557655L,
        sha256 = "d9838b4aaa82a75c4a17f5aca300eaca129aaab2a7cbf951bafbb500eb9c4334"
    )
    val EN_SMALL = AsrModelSpec(
        id = "vosk-model-small-en-us-0.15",
        lang = "en",
        label = "英语轻量模型（约40MB）",
        fileName = "vosk-model-small-en-us-0.15.zip",
        url = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
        sizeBytes = 41205931L,
        sha256 = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"
    )
    val CN_SMALL = AsrModelSpec(
        id = "vosk-model-small-cn-0.22",
        lang = "zh-CN",
        label = "中文模型（约42MB）",
        fileName = "vosk-model-small-cn-0.22.zip",
        url = "https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip",
        sizeBytes = 43898754L,
        sha256 = "3af8b0e7e0f835ae9d414ce5df580237a3cfb08d586c9fbbb0f7ff29ad5b14ba"
    )
    val JA_SMALL = AsrModelSpec(
        id = "vosk-model-small-ja-0.22",
        lang = "ja",
        label = "日文模型（约48MB）",
        fileName = "vosk-model-small-ja-0.22.zip",
        url = "https://alphacephei.com/vosk/models/vosk-model-small-ja-0.22.zip",
        sizeBytes = 49704573L,
        sha256 = "efa092d280153a77615e9e0c7d7283e93e600de3d19d3bec686c57ef19d52eac"
    )
    val ALL = listOf(EN_PRECISE, EN_SMALL, CN_SMALL, JA_SMALL)

    /** fromLang 映射到离线模型语言；auto 按英语听（与旧版一致）。 */
    fun langFor(fromLang: String): String? = when (fromLang) {
        "auto", "en" -> "en"
        "zh-CN" -> "zh-CN"
        "ja" -> "ja"
        else -> null // 其他语言暂无离线模型，走系统识别兜底
    }

    fun rootDir(ctx: Context): File = File(ctx.filesDir, "asr-models").apply { mkdirs() }

    private fun isValidModelDir(dir: File): Boolean =
        dir.isDirectory &&
            File(dir, "am/final.mdl").let { it.isFile && it.length() > 1_000_000 } &&
            File(dir, "conf/model.conf").isFile &&
            File(dir, "graph").isDirectory

    /** 某语言已安装的模型目录（英语优先精准版，其次轻量/导入版）。 */
    fun installedDir(ctx: Context, lang: String): File? {
        val root = rootDir(ctx)
        val candidates = when (lang) {
            "en" -> listOf(EN_PRECISE.id, EN_SMALL.id, "imported-en")
            "zh-CN" -> listOf(CN_SMALL.id, "imported-zh-CN")
            "ja" -> listOf(JA_SMALL.id, "imported-ja")
            else -> emptyList()
        }
        return candidates.map { File(root, it) }.firstOrNull { isValidModelDir(it) }
    }

    /** APK 内置模型规格（assets/asr-models/<zip>）：英语精准/中文/日文。 */
    fun bundledSpec(lang: String): AsrModelSpec? = when (lang) {
        "en" -> EN_PRECISE; "zh-CN" -> CN_SMALL; "ja" -> JA_SMALL; else -> null
    }

    fun hasBundled(ctx: Context, lang: String): Boolean {
        val spec = bundledSpec(lang) ?: return false
        return try {
            ctx.assets.list("asr-models")?.contains(spec.fileName) == true
        } catch (_: Exception) { false }
    }

    /**
     * 确保模型可用：已安装直接返回；没装但 APK 内置了就从 assets 解压
     * （校验 SHA-256 后安装，首次约几十秒）；都没有返回 null。
     * 阻塞调用，放后台线程。
     */
    fun ensureInstalled(ctx: Context, lang: String,
                        onProgress: (String) -> Unit = {}): File? {
        installedDir(ctx, lang)?.let { return it }
        val spec = bundledSpec(lang) ?: return null
        if (!hasBundled(ctx, lang)) return null
        onProgress("首次使用，正在解压内置${langName(lang)}模型（${spec.label}）…")
        val tmp = File(rootDir(ctx), "bundled-${spec.fileName}")
        ctx.assets.open("asr-models/${spec.fileName}").use { ins ->
            tmp.outputStream().use { out -> ins.copyTo(out, 1024 * 256) }
        }
        if (tmp.length() != spec.sizeBytes || sha256(tmp) != spec.sha256) {
            tmp.delete()
            throw Exception("内置${langName(lang)}模型校验没通过，请在语音页点下载按钮修复")
        }
        val dest = installFromZip(ctx, tmp, spec.id, onProgress)
        tmp.delete()
        return dest
    }

    fun installedLabel(ctx: Context, lang: String): String? {
        val dir = installedDir(ctx, lang) ?: return null
        return ALL.firstOrNull { it.id == dir.name }?.label
            ?: "导入的${langName(lang)}模型"
    }

    private fun dirSizeMb(dir: File): Long =
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } / 1024 / 1024

    fun langName(lang: String): String = when (lang) {
        "en" -> "英语"; "zh-CN" -> "中文"; "ja" -> "日文"; else -> lang
    }

    fun statusText(ctx: Context): String {
        val parts = mutableListOf<String>()
        for (lang in listOf("en", "zh-CN", "ja")) {
            val dir = installedDir(ctx, lang) ?: continue
            parts.add("${langName(lang)}：${installedLabel(ctx, lang)}，占${dirSizeMb(dir)}MB")
        }
        val bundled = listOf("en", "zh-CN", "ja").filter { hasBundled(ctx, it) }
        return when {
            parts.isNotEmpty() ->
                "已安装离线语音模型——" + parts.joinToString("；") + "。断网也能识别。"
            bundled.isNotEmpty() ->
                "英语/中文/日文模型已内置在App里，首次使用自动解压，不用下载，断网也能识别。"
            else ->
                "还没下载离线语音模型。看英语视频点「下载英语精准」一次（约125MB，建议WiFi），之后断网也能识别，不再报错误码12。"
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = ins.read(buf); if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 解压 zip 到 destDir（防路径穿越），返回模型根目录。 */
    private fun unzipTo(zipFile: File, destDir: File): File {
        if (destDir.exists()) destDir.deleteRecursively()
        destDir.mkdirs()
        val canonicalDest = destDir.canonicalPath
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            var count = 0
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalDest))
                    throw Exception("模型包里有非法路径：${entry.name}，已拒绝解压")
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { out -> zis.copyTo(out, 1024 * 256) }
                    count++
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
            if (count == 0) throw Exception("模型包是空的，不是完整的Vosk模型zip")
        }
        // zip 里通常有一层同名目录，模型根目录可能是 destDir 本身或其子目录
        if (isValidModelDir(destDir)) return destDir
        val sub = destDir.listFiles()?.firstOrNull { isValidModelDir(it) }
            ?: throw Exception("解压后没找到模型文件（am/final.mdl），这个zip不是Vosk语音模型")
        return sub
    }

    private fun installFromZip(ctx: Context, zipFile: File, targetId: String,
                               onProgress: (String) -> Unit): File {
        onProgress("解压模型中…")
        val tmpDir = File(rootDir(ctx), "installing-$targetId")
        val modelRoot = unzipTo(zipFile, tmpDir)
        val dest = File(rootDir(ctx), targetId)
        if (dest.exists()) dest.deleteRecursively()
        val ok = if (modelRoot == tmpDir) tmpDir.renameTo(dest)
                 else modelRoot.renameTo(dest)
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        if (!ok || !isValidModelDir(dest))
            throw Exception("模型安装失败：文件移动或校验没通过，请重试下载")
        return dest
    }

    /**
     * 下载模型（断点续传）：.part 文件保留，失败后再次点下载从断点接着下。
     * 下完校验 SHA-256 和大小，校验不过删掉坏文件并说清原因。
     */
    fun download(ctx: Context, spec: AsrModelSpec,
                 onProgress: (String) -> Unit): String {
        val part = File(rootDir(ctx), spec.fileName + ".part")
        var existing = if (part.isFile) part.length() else 0L
        if (existing >= spec.sizeBytes) { part.delete(); existing = 0 }
        var conn: HttpURLConnection? = null
        try {
            conn = URL(spec.url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 30000
            conn.readTimeout = 60000
            conn.setRequestProperty("User-Agent", "Junyuyue/1.0.8")
            if (existing > 0) conn.setRequestProperty("Range", "bytes=$existing-")
            val code = conn.responseCode
            val append = code == 206 && existing > 0
            if (code == 416) { // 断点已失效，从头下
                part.delete(); existing = 0
                return download(ctx, spec, onProgress)
            }
            if (code !in 200..299) throw Exception(
                "下载被服务器拒绝（HTTP $code）。模型源：alphacephei.com 官方直链，" +
                    "请检查网络/VPN后点重试，已下的${existing / 1024 / 1024}MB会保留续传")
            if (!append) existing = 0
            var done = existing
            var lastPct = -1
            val startedAt = System.currentTimeMillis()
            val startDone = done
            conn.inputStream.use { ins ->
                java.io.FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = ins.read(buf); if (n <= 0) break
                        out.write(buf, 0, n); done += n
                        val pct = (done * 100 / spec.sizeBytes).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            val secs = ((System.currentTimeMillis() - startedAt) / 1000)
                                .coerceAtLeast(1)
                            val speed = (done - startDone) / 1024 / secs
                            onProgress("下载${spec.label} $pct%（${done / 1024 / 1024}/" +
                                "${spec.sizeBytes / 1024 / 1024}MB，约${speed}KB/s）…")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (e.message?.contains("HTTP") == true) throw e
            throw Exception("下载中断：${e.javaClass.simpleName} ${e.message}。" +
                "已下${part.length() / 1024 / 1024}MB保留，再点下载从断点续传")
        } finally {
            conn?.disconnect()
        }
        if (part.length() != spec.sizeBytes) {
            throw Exception("下载不完整：应${spec.sizeBytes / 1024 / 1024}MB，" +
                "实到${part.length() / 1024 / 1024}MB。再点下载从断点续传")
        }
        onProgress("校验模型文件（SHA-256）…")
        val actual = sha256(part)
        if (actual != spec.sha256) {
            part.delete()
            throw Exception("模型校验没通过（文件损坏或被替换），坏文件已删，请重新下载")
        }
        val dest = installFromZip(ctx, part, spec.id, onProgress)
        part.delete()
        return "${spec.label}已安装，占${dirSizeMb(dest)}MB"
    }

    /** 导入用户自己下载的 Vosk 模型 zip（英语/中文/日文自动按文件名判断）。 */
    fun importFromUri(ctx: Context, uri: Uri, onProgress: (String) -> Unit): String {
        var name = "vosk-model.zip"
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0) c.getString(i)?.let { name = it }
            }
        }
        if (!name.endsWith(".zip", true))
            throw Exception("请选择Vosk模型zip文件（如 vosk-model-en-us-0.22-lgraph.zip），当前文件：$name")
        val lang = when {
            name.contains("-ja-", true) || name.contains("ja-0", true) -> "ja"
            name.contains("cn", true) || name.contains("zh", true) -> "zh-CN"
            name.contains("en", true) -> "en"
            else -> throw Exception(
                "看不出这是哪种语言的模型（文件名要带 en、cn 或 ja）：$name。" +
                    "官方模型在 alphacephei.com/vosk/models 下载")
        }
        val tmp = File(rootDir(ctx), "importing.zip")
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw Exception("打不开所选文件")
        input.use { ins ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(1024 * 1024)
                var done = 0L
                while (true) {
                    val n = ins.read(buf); if (n <= 0) break
                    out.write(buf, 0, n); done += n
                    onProgress("导入模型中 ${done / 1024 / 1024}MB…")
                }
            }
        }
        if (tmp.length() < 5_000_000) {
            val kb = tmp.length() / 1024; tmp.delete()
            throw Exception("模型文件太小（${kb}KB），不是完整Vosk模型")
        }
        // 官方四个模型顺带校验哈希，导入的官方包损坏也能发现
        ALL.firstOrNull { it.fileName == name }?.let { spec ->
            if (sha256(tmp) != spec.sha256) {
                tmp.delete()
                throw Exception("导入的官方模型校验没通过（文件损坏），请重新下载再导入")
            }
        }
        val dest = installFromZip(ctx, tmp, "imported-$lang", onProgress)
        tmp.delete()
        return "导入完成：${langName(lang)}模型已安装，占${dirSizeMb(dest)}MB"
    }

    fun deleteAll(ctx: Context): String {
        val root = rootDir(ctx)
        val mb = if (root.exists()) dirSizeMb(root) else 0
        root.listFiles()?.forEach { it.deleteRecursively() }
        return "离线语音模型已删除，释放约${mb}MB"
    }

    /**
     * 真测试：加载模型 + 建识别器 + 喂0.5秒静音跑一遍解码。
     * 能加载能解码才算成功，报耗时；识别不出文字是正常的（喂的是静音）。
     */
    fun testLoad(ctx: Context, lang: String): String {
        val dir = ensureInstalled(ctx, lang)
            ?: throw Exception("还没下载${langName(lang)}离线模型，先点下载按钮")
        val t0 = System.currentTimeMillis()
        val model = Model(dir.absolutePath)
        try {
            val rec = Recognizer(model, 16000f)
            try {
                val silence = ShortArray(8000) // 0.5秒静音
                rec.acceptWaveForm(silence, silence.size)
                val json = rec.finalResult
                val text = try { JSONObject(json).optString("text") } catch (_: Exception) { "" }
                val ms = System.currentTimeMillis() - t0
                return "测试成功：${installedLabel(ctx, lang)}加载+解码正常（耗时${ms}毫秒）。" +
                    "喂静音识别结果为空是正常的，开始语音字幕后对着外放声音就能出字。"
            } finally {
                rec.close()
            }
        } finally {
            model.close()
        }
    }
}
