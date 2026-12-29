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
 * 模型文件不打包进 APK（约555MB）：用户在 设置→Gemma本地模型 里
 * 一键下载，或导入自己下载好的 .task 文件到 App 私有目录。
 */
object GemmaLocal {
    const val DEFAULT_MODEL_NAME = "Gemma 3 1B IT int4"
    const val DEFAULT_URL =
        "https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.task"
    const val APPROX_SIZE = "约555MB"

    private var cached: LlmInference? = null
    private var cachedKey: String = ""

    fun modelDir(ctx: Context): File = File(ctx.filesDir, "models").apply { mkdirs() }

    fun modelFile(ctx: Context): File? =
        modelDir(ctx).listFiles()?.firstOrNull {
            it.isFile && it.length() > 10_000_000 &&
                (it.name.endsWith(".task", true) || it.name.endsWith(".litertlm", true))
        }

    fun statusText(ctx: Context): String {
        val f = modelFile(ctx) ?: return "未安装模型。点「下载Gemma」或「导入模型文件」。"
        return "已安装：${f.name}（${f.length() / 1024 / 1024}MB），可断网翻译。"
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

    /** 一键下载默认 Gemma 3 1B int4。HF 上该仓需先同意 Gemma 条款，
     *  若返回401/403，填 Hugging Face Token，或改用导入文件。 */
    fun download(ctx: Context, url: String, hfToken: String,
                 onProgress: (String) -> Unit): String {
        checkAbi()
        val tmp = File(modelDir(ctx), "downloading.part")
        var conn: HttpURLConnection? = null
        try {
            conn = URL(url.trim()).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 30000; conn.readTimeout = 60000
            conn.setRequestProperty("User-Agent", "Junyuyue/1.0")
            if (hfToken.isNotBlank())
                conn.setRequestProperty("Authorization", "Bearer ${hfToken.trim()}")
            val code = conn.responseCode
            if (code == 401 || code == 403) throw Exception(
                "下载被拒（$code）：Hugging Face需先登录同意Gemma条款并生成Token填到下方，或浏览器下载模型文件后点「导入模型文件」")
            if (code !in 200..299) throw Exception("下载失败，服务器返回 $code")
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
                            onProgress(if (pct >= 0) "下载Gemma $pct%（${done / 1024 / 1024}/${total / 1024 / 1024}MB）"
                                       else "下载Gemma ${done / 1024 / 1024}MB…")
                        }
                    }
                }
            }
        } finally { conn?.disconnect() }
        if (tmp.length() < 10_000_000) {
            val kb = tmp.length() / 1024; tmp.delete()
            throw Exception("下载到的不是模型文件（仅${kb}KB，可能是登录页），请填HF Token或导入文件")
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
        val f = modelFile(ctx) ?: throw Exception(
            "还没装Gemma模型：设置→Gemma本地模型→下载Gemma（$APPROX_SIZE）或导入模型文件")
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
    fun translate(ctx: Context, text: String, from: String, to: String): String {
        val llm = inference(ctx)
        val fromName = Langs.byCode(if (from == "auto") Translator.detectLang(text) else from).name
        val toName = Langs.byCode(to).name
        val prompt = "Translate the following text from $fromName to $toName. " +
            "Output only the translation, no explanation, no quotes.\n\n$text"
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
