package com.han.junyuyue

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 线上大模型（大模型API，不是Agent智能体）供应商目录 v1.0.9。
 * 国内8家 + 国外3家 + 自定义OpenAI兼容；除Claude走原生Messages接口外，
 * 其余全部走OpenAI兼容 /chat/completions（Gemini用其官方OpenAI兼容端点）。
 * Key用AndroidKeyStore AES-GCM加密存本地，绝不明文落盘、绝不写日志。
 */
data class LlmProvider(
    val id: String, val name: String, val region: String, // 国内/国外/自定义
    val defaultBase: String, val models: List<String>,
    val keyHint: String, val nativeClaude: Boolean = false
)

object LlmProviders {
    val all: List<LlmProvider> = listOf(
        // ---- 国内 ----
        LlmProvider("deepseek", "DeepSeek", "国内",
            "https://api.deepseek.com/v1",
            listOf("deepseek-chat", "deepseek-reasoner"),
            "platform.deepseek.com 申请"),
        LlmProvider("qwen", "通义Qwen", "国内",
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            listOf("qwen-plus", "qwen-max", "qwen-turbo", "qwen-long"),
            "阿里云百炼控制台申请"),
        LlmProvider("doubao", "豆包", "国内",
            "https://ark.cn-beijing.volces.com/api/v3",
            listOf("doubao-1-5-pro-32k-250115", "doubao-1-5-lite-32k-250115",
                "doubao-seed-1-6-250615"),
            "火山方舟控制台申请；模型名也可填你的推理接入点ID"),
        LlmProvider("wenxin", "文心一言", "国内",
            "https://qianfan.baidubce.com/v2",
            listOf("ernie-4.0-8k", "ernie-3.5-8k", "ernie-speed-128k"),
            "百度智能云千帆控制台申请"),
        LlmProvider("hunyuan", "腾讯混元", "国内",
            "https://api.hunyuan.cloud.tencent.com/v1",
            listOf("hunyuan-turbo", "hunyuan-large", "hunyuan-standard"),
            "腾讯云混元控制台申请"),
        LlmProvider("glm", "GLM智谱", "国内",
            "https://open.bigmodel.cn/api/paas/v4",
            listOf("glm-4-plus", "glm-4-air", "glm-4-flash"),
            "open.bigmodel.cn 申请"),
        LlmProvider("kimi", "Kimi月之暗面", "国内",
            "https://api.moonshot.cn/v1",
            listOf("moonshot-v1-8k", "moonshot-v1-32k", "moonshot-v1-128k"),
            "platform.moonshot.cn 申请"),
        LlmProvider("minimax", "MiniMax", "国内",
            "https://api.minimax.chat/v1",
            listOf("MiniMax-Text-01", "abab6.5s-chat"),
            "platform.minimaxi.com 申请"),
        // ---- 国外 ----
        LlmProvider("openai", "OpenAI", "国外",
            "https://api.openai.com/v1",
            listOf("gpt-4o-mini", "gpt-4o", "gpt-4.1-mini"),
            "platform.openai.com 申请，需能访问国外网络"),
        LlmProvider("gemini", "Google Gemini", "国外",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            listOf("gemini-2.0-flash", "gemini-2.5-flash", "gemini-1.5-pro"),
            "aistudio.google.com 申请，需能访问国外网络"),
        LlmProvider("claude", "Claude", "国外",
            "https://api.anthropic.com/v1",
            listOf("claude-3-5-sonnet-latest", "claude-3-5-haiku-latest",
                "claude-3-opus-latest"),
            "console.anthropic.com 申请，需能访问国外网络", nativeClaude = true),
        // ---- 自定义 ----
        LlmProvider("custom", "自定义接口", "自定义",
            "https://api.deepseek.com/v1",
            listOf("deepseek-chat"),
            "任何OpenAI兼容接口：自己填地址和模型名")
    )
    fun byId(id: String): LlmProvider = all.firstOrNull { it.id == id } ?: all[0]
}

/** Key加密存储：AndroidKeyStore AES-256-GCM，密文Base64存SharedPreferences。 */
object KeyVault {
    private const val ALIAS = "junyuyue_llm_key"

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(data, Base64.NO_WRAP)
    }

    fun decrypt(stored: String): String {
        if (stored.isEmpty() || !stored.contains(":")) return ""
        return try {
            val (ivB64, dataB64) = stored.split(":", limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(dataB64, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) { "" } // 密钥失效（如恢复出厂）当没填，不崩
    }
}

/** Store扩展：线上供应商/模型/Key（加密）/地址，按供应商分别记。 */
val Store.onlineProvider: String
    get() = prefs.getString("onlineProvider", "deepseek") ?: "deepseek"
fun Store.setOnlineProvider(id: String) =
    prefs.edit().putString("onlineProvider", id).apply()

fun Store.llmModel(providerId: String): String =
    prefs.getString("llmModel_$providerId", null)
        ?: LlmProviders.byId(providerId).models.first()
fun Store.setLlmModel(providerId: String, model: String) =
    prefs.edit().putString("llmModel_$providerId", model).apply()

fun Store.llmBase(providerId: String): String =
    prefs.getString("llmBase_$providerId", null)
        ?: LlmProviders.byId(providerId).defaultBase
fun Store.setLlmBase(providerId: String, base: String) =
    prefs.edit().putString("llmBase_$providerId", base).apply()

fun Store.llmKey(providerId: String): String {
    val enc = prefs.getString("llmKeyEnc_$providerId", "") ?: ""
    if (enc.isNotEmpty()) return KeyVault.decrypt(enc)
    // 旧版单Key迁移：v1.0.8以前的明文apiKey迁到DeepSeek并加密后删明文
    if (providerId == "deepseek") {
        val legacy = prefs.getString("apiKey", "") ?: ""
        if (legacy.isNotBlank()) {
            setLlmKey(providerId, legacy)
            prefs.edit().remove("apiKey").apply()
            return legacy
        }
    }
    return ""
}
fun Store.setLlmKey(providerId: String, key: String) =
    prefs.edit().putString("llmKeyEnc_$providerId", KeyVault.encrypt(key.trim())).apply()

object LlmClient {
    private fun postJson(urlStr: String, headers: Map<String, String>, body: JSONObject): String {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 60000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        try {
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.let {
                BufferedReader(InputStreamReader(it, "UTF-8")).readText()
            } ?: ""
            if (code !in 200..299) throw Exception(friendlyError(code, resp))
            return resp
        } catch (e: java.net.UnknownHostException) {
            throw Exception("连不上服务器（DNS失败）：检查网络，国外模型需能访问国外网络")
        } catch (e: java.net.SocketTimeoutException) {
            throw Exception("连接超时：网络慢或被墙，换网络/VPN再试")
        } finally {
            conn.disconnect()
        }
    }

    private fun friendlyError(code: Int, resp: String): String {
        val detail = try {
            val o = JSONObject(resp)
            o.optJSONObject("error")?.optString("message")
                ?: o.optString("message").ifEmpty { resp.take(140) }
        } catch (_: Exception) { resp.take(140) }
        return when (code) {
            401, 403 -> "Key不对或没权限（$code）：$detail"
            404 -> "模型名或接口地址不对（404）：$detail"
            429 -> "太频繁或额度用完（429）：$detail"
            in 500..599 -> "对方服务器出错（$code）：$detail"
            else -> "请求失败（$code）：$detail"
        }
    }

    /** 用指定供应商翻译；没Key直接报具体原因，不假装可用。 */
    fun translate(store: Store, providerId: String, text: String,
                  from: String, to: String,
                  context: List<ContextPair> = emptyList()): String {
        val p = LlmProviders.byId(providerId)
        val key = store.llmKey(providerId)
        if (key.isBlank())
            throw Exception("${p.name}还没填Key：点「线上模型」选${p.name}填Key（${p.keyHint}），" +
                "或先用免费引擎Google/MyMemory")
        val model = store.llmModel(providerId).trim()
        if (model.isEmpty()) throw Exception("${p.name}没选模型名：点「线上模型」选一个模型")
        val base = store.llmBase(providerId).trim().trimEnd('/')
        val fromName = Langs.byCode(from).name
        val toName = Langs.byCode(to).name
        val terms = ContextCorrect.terms(context)
        val sys = "你是专业翻译。把用户文本从${fromName}翻译成${toName}，只输出译文，不要解释，不要加引号。" +
            ContextCorrect.promptBlock(context) +
            if (terms.isEmpty()) "" else
                "\n前文出现的人名/术语（译法与前文保持一致）：${terms.joinToString("、")}"
        return if (p.nativeClaude) {
            val body = JSONObject().put("model", model).put("max_tokens", 2048)
                .put("system", sys)
                .put("messages", JSONArray().put(
                    JSONObject().put("role", "user").put("content", text)))
            val resp = postJson("$base/messages",
                mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01"), body)
            val arr = JSONObject(resp).optJSONArray("content")
            val sb = StringBuilder()
            if (arr != null) for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                if (o?.optString("type") == "text") sb.append(o.optString("text"))
            }
            sb.toString().trim().ifEmpty { throw Exception("Claude返回为空") }
        } else {
            val body = JSONObject().put("model", model)
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", sys))
                    .put(JSONObject().put("role", "user").put("content", text)))
                .put("temperature", 0.2)
            val resp = postJson("$base/chat/completions",
                mapOf("Authorization" to "Bearer $key"), body)
            JSONObject(resp).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content").trim()
                .ifEmpty { throw Exception("${p.name}返回为空") }
        }
    }

    /** 测试连接：真发一句小翻译，成功报模型+耗时，失败报具体原因。 */
    fun testConnection(store: Store, providerId: String): String {
        val p = LlmProviders.byId(providerId)
        val t0 = System.currentTimeMillis()
        val out = translate(store, providerId, "hello", "en", "zh-CN")
        val ms = System.currentTimeMillis() - t0
        return "连接成功：${p.name} / ${store.llmModel(providerId)}，hello→$out，耗时${ms}毫秒"
    }
}
