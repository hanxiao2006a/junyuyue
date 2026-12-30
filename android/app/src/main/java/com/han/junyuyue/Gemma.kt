package com.han.junyuyue

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Gemma 本地小模型（MediaPipe LLM Inference，完全离线推理）。
 * v1.1.0：模型打包进 APK（assets/gemma/，构建时Actions从免Token镜像源
 * 下载校验放入，不进Git仓库），首次使用自动解压到私有目录，开箱即用；
 * 下载（多源自动切换）/导入保留作修复兜底。
 */
object GemmaLocal {
    const val DEFAULT_MODEL_NAME = "Gemma 3 1B IT int4"
    // 默认免Token镜像源（已核对文件存在，约529MB）
    const val DEFAULT_URL =
        "https://huggingface.co/MiCkSoftware/Gemma3-1B-IT-LiteRT/resolve/main/gemma3-1b-it-int4.task"
    // 官方源备选（需同意Gemma条款+Token）
    const val OFFICIAL_URL =
        "https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.task"
    const val APPROX_SIZE = "约529MB"
    const val BUNDLED_ASSET = "gemma/gemma3-1b-it-int4.task"
    // 完整模型大小下限（防登录页/截断文件冒充）
    const val MIN_MODEL_BYTES = 400_000_000L

    private var cached: LlmInference? = null
    private var cachedKey: String = ""

    fun modelDir(ctx: Context): File = File(ctx.filesDir, "models").apply { mkdirs() }

    fun modelFile(ctx: Context): File? =
        modelDir(ctx).listFiles()?.firstOrNull {
            it.isFile && it.length() > 10_000_000 &&
                (it.name.endsWith(".task", true) || it.name.endsWith(".litertlm", true))
        }

    fun hasBundled(ctx: Context): Boolean = try {
        ctx.assets.open(BUNDLED_ASSET).use { it.read() >= 0 }
    } catch (_: Exception) { false }

    /** APK内置模型首次解压到私有目录（MediaPipe需真实文件路径）。 */
    @Synchronized
    fun ensureBundled(ctx: Context, onProgress: (String) -> Unit = {}): File? {
        modelFile(ctx)?.let { return it }
        if (!hasBundled(ctx)) return null
        val tmp = File(modelDir(ctx), "bundled.part")
        ctx.assets.open(BUNDLED_ASSET).use { ins ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(1024 * 1024); var done = 0L
                while (true) {
                    val n = ins.read(buf); if (n <= 0) break
                    out.write(buf, 0, n); done += n
                    if (done % (50L * 1024 * 1024) < buf.size)
                        onProgress("首次解压内置Gemma模型 ${done / 1024 / 1024}MB…")
                }
            }
        }
        if (tmp.length() < MIN_MODEL_BYTES) { tmp.delete(); return null }
        val dest = File(modelDir(ctx), "gemma-model.task")
        tmp.renameTo(dest)
        return dest
    }

    fun statusText(ctx: Context): String {
        val f = modelFile(ctx)
        if (f != null) return "已安装：${f.name}（${f.length() / 1024 / 1024}MB），可断网翻译。"
        if (hasBundled(ctx)) return "模型已内置在App里，首次使用自动解压（约529MB），不用下载、不用Token。"
        return "未安装模型。点「下载Gemma」（免Token镜像源）或「导入模型文件」。"
    }

    private fun checkAbi() {
        val ok = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "x86_64" }
        if (!ok) throw Exception("此手机架构不支持Gemma本地模型（需64位）：${Build.SUPPORTED_ABIS.joinToString()}")
    }

    /** 从文件选择器导入 .task/.litertlm，复制进私有目录。返回文件名。 */
    fun importFromUri(ctx: Context, uri: Uri, onProgress: (String) -> Unit): String {
        var name = "gemma-model.task"
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0) c.getString(i)?.let { name = it }
            }
        }
        if (!name.endsWith(".task", true) && !name.endsWith(".litertlm", true))
            throw Exception("请选择 .task 模型文件（如 gemma3-1b-it-int4.task），当前文件：$name")
        val ext = if (name.endsWith(".litertlm", true)) "litertlm" else "task"
        val tmp = File(modelDir(ctx), "importing.part")
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw Exception("打不开所选文件")
        input.use { ins ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(1024 * 1024)
                var done = 0L
                while (true) {
                    val n = ins.read(buf); if (n <= 0) break
                    out.write(buf, 0, n); done += n
                    if (done % (20L * 1024 * 1024) < buf.size)
                        onProgress("导入中 ${done / 1024 / 1024}MB…")
                }
            }
        }
        if (tmp.length() < 10_000_000) {
            tmp.delete(); throw Exception("模型文件太小（${tmp.length() / 1024}KB），不是完整Gemma模型")
        }
        closeCached()
        modelDir(ctx).listFiles()?.forEach { if (it != tmp) it.delete() }
        val dest = File(modelDir(ctx), "gemma-model.$ext")
        tmp.renameTo(dest)
        return dest.name
    }

    /** 下载修复兜底：多源自动切换。顺序：用户填的地址（默认免Token镜像）
     *  → 免Token镜像源 → 官方源（带Token如填）。进度显示当前源，
     *  下载后校验大小（>=400MB）防截断/登录页。 */
    fun download(ctx: Context, url: String, hfToken: String,
                 onProgress: (String) -> Unit): String {
        checkAbi()
        val sources = LinkedHashMap<String, String>()
        if (url.isNotBlank()) sources[url.trim()] = "自定义/默认源"
        sources[DEFAULT_URL] = "免Token镜像源"
        sources[OFFICIAL_URL] = "官方源"
        val errors = mutableListOf<String>()
        for ((src, label) in sources) {
            try {
                onProgress("正在用${label}下载Gemma…")
                return downloadFrom(ctx, src, label, hfToken, onProgress)
            } catch (e: Exception) {
                errors.add("$label：${e.message}")
                onProgress("${label}失败，自动切换下一个源…")
            }
        }
        throw Exception("全部下载源都失败：${errors.joinToString("；")}。可浏览器下好文件后点「导入模型文件」")
    }

    private fun downloadFrom(ctx: Context, url: String, label: String, hfToken: String,
                             onProgress: (String) -> Unit): String {
        val tmp = File(modelDir(ctx), "downloading.part")
        var conn: HttpURLConnection? = null
        try {
            conn = URL(url.trim()).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 30000; conn.readTimeout = 60000
            conn.setRequestProperty("User-Agent", "Junyuyue/1.1")
            // Token只发给官方源，镜像源不用也不发
            if (hfToken.isNotBlank() && url.contains("litert-community"))
                conn.setRequestProperty("Authorization", "Bearer ${hfToken.trim()}")
            val code = conn.responseCode
            if (code == 401 || code == 403) throw Exception(
                "下载被拒（$code）" + if (url.contains("litert-community"))
                    "：官方源需先同意Gemma条款并生成Token填到下方" else "：该源拒绝访问")
            if (code !in 200..299) throw Exception("服务器返回 $code")
            val total = conn.contentLengthLong
            conn.inputStream.use { ins ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1024 * 1024)
                    var done = 0L; var lastPct = -1
                    while (true) {
                        val n = ins.read(buf); if (n <= 0) break
                        out.write(buf, 0, n); done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(if (pct >= 0) "${label}下载Gemma $pct%（${done / 1024 / 1024}/${total / 1024 / 1024}MB）"
                                       else "${label}下载Gemma ${done / 1024 / 1024}MB…")
                        }
                    }
                }
            }
            if (total > 0 && tmp.length() != total)
                throw Exception("下载不完整（${tmp.length() / 1024 / 1024}/${total / 1024 / 1024}MB）")
        } finally { conn?.disconnect() }
        if (tmp.length() < MIN_MODEL_BYTES) {
            val mb = tmp.length() / 1024 / 1024; tmp.delete()
            throw Exception("下载到的不是完整模型（仅${mb}MB，完整约529MB）")
        }
        closeCached()
        modelDir(ctx).listFiles()?.forEach { if (it != tmp) it.delete() }
        val dest = File(modelDir(ctx), "gemma-model.task")
        tmp.renameTo(dest)
        return dest.name
    }

    fun delete(ctx: Context) {
        closeCached()
        modelDir(ctx).listFiles()?.forEach { it.delete() }
    }

    @Synchronized
    private fun closeCached() {
        try { cached?.close() } catch (_: Exception) {}
        cached = null; cachedKey = ""
    }

    @Synchronized
    private fun inference(ctx: Context): LlmInference {
        checkAbi()
        val f = ensureBundled(ctx) ?: throw Exception(
            "还没装Gemma模型：设置→Gemma本地模型→下载Gemma（$APPROX_SIZE，免Token）或导入模型文件")
        val key = "${f.absolutePath}:${f.length()}:${f.lastModified()}"
        cached?.let { if (cachedKey == key) return it }
        closeCached()
        fun build(backend: LlmInference.Backend): LlmInference {
            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(f.absolutePath)
                .setMaxTokens(1024)
                .setPreferredBackend(backend)
                .build()
            return LlmInference.createFromOptions(ctx, options)
        }
        val llm = try { build(LlmInference.Backend.GPU) }
                  catch (_: Exception) { build(LlmInference.Backend.CPU) }
        cached = llm; cachedKey = key
        return llm
    }

    /** 阻塞调用，放 IO 线程。首次加载模型需数秒，之后常驻内存。 */
    @Synchronized
    fun translate(ctx: Context, text: String, from: String, to: String,
                  context: List<ContextPair> = emptyList()): String {
        val llm = inference(ctx)
        val fromName = Langs.byCode(if (from == "auto") Translator.detectLang(text) else from).name
        val toName = Langs.byCode(to).name
        val prompt = "Translate the following text from $fromName to $toName. " +
            "Output only the translation, no explanation, no quotes." +
            ContextCorrect.promptBlock(context) +
            "\n\n要翻译的本段：\n$text"
        val session = LlmInferenceSession.createFromOptions(
            llm,
            LlmInferenceSession.LlmInferenceSessionOptions.builder()
                .setTopK(40).setTemperature(0.2f).build()
        )
        try {
            session.addQueryChunk(prompt)
            val out = session.generateResponse().trim()
                .removeSurrounding("\"").trim()
            if (out.isEmpty()) throw Exception("Gemma无结果，请重试或换本机离线引擎")
            return out
        } finally {
            try { session.close() } catch (_: Exception) {}
        }
    }
}
