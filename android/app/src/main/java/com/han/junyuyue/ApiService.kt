package com.han.junyuyue

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * 开放 API + MCP 服务（v1.0.8，Han 要求方便别的软件调用）。
 *
 * 本地 HTTP 服务，端口固定 18765，局域网可访问（不做公网穿透）。
 * 全部接口要 Token 鉴权（Authorization: Bearer <Token> 或 X-API-Key），
 * Token 首次自动随机生成，设置页可看/复制/重置，不裸奔局域网。
 * 默认关闭（安全优先），设置页「API与MCP」打开开关即启动前台服务保活。
 *
 * REST：GET /health、POST /translate、POST /ocr、GET /asr/status、GET /models
 * MCP：POST /mcp，Streamable HTTP 无状态模式，JSON-RPC 2.0，
 *      支持 initialize / ping / tools/list / tools/call /
 *      notifications/initialized（通知回 202 无正文），
 *      工具 translate_text / ocr_image / list_models / health。
 *      协议版本 2025-03-26（MCP 规范）。
 * 安全：请求体上限 10MB、每 IP 每分钟 120 次限流、Token 不写日志。
 */
object ApiConfig {
    const val PORT = 18765
    const val MAX_BODY = 10 * 1024 * 1024
    const val RATE_PER_MIN = 120

    fun token(ctx: Context): String {
        val prefs = ctx.getSharedPreferences("junyuyue", Context.MODE_PRIVATE)
        var t = prefs.getString("apiToken", "") ?: ""
        if (t.isEmpty()) {
            t = newToken()
            prefs.edit().putString("apiToken", t).apply()
        }
        return t
    }

    fun resetToken(ctx: Context): String {
        val t = newToken()
        ctx.getSharedPreferences("junyuyue", Context.MODE_PRIVATE)
            .edit().putString("apiToken", t).apply()
        return t
    }

    private fun newToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("junyuyue", Context.MODE_PRIVATE)
            .getBoolean("apiEnabled", false)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("junyuyue", Context.MODE_PRIVATE)
            .edit().putBoolean("apiEnabled", on).apply()
        val intent = Intent(ctx, ApiService::class.java)
        if (on) {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
            else ctx.startService(intent)
        } else ctx.stopService(intent)
    }

    /** 局域网 IPv4（给别的软件填地址用），找不到回 127.0.0.1。 */
    fun lanIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress)
                        return a.hostAddress ?: "127.0.0.1"
                }
            }
        } catch (_: Exception) { }
        return "127.0.0.1"
    }

    fun baseUrl(): String = "http://${lanIp()}:$PORT"
}

class ApiService : Service() {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    private val rate = mutableMapOf<String, MutableList<Long>>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotification()
        if (!running) {
            running = true
            Thread({ serve() }, "junyuyue-api").start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) { }
        pool.shutdownNow()
        super.onDestroy()
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("api", "API与MCP服务", NotificationManager.IMPORTANCE_LOW))
        }
        val notif = Notification.Builder(this, "api")
            .setContentTitle("君语悦 API/MCP 服务运行中")
            .setContentText("端口 ${ApiConfig.PORT}，局域网 Token 鉴权")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(3, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(3, notif)
    }

    private fun serve() {
        try {
            serverSocket = ServerSocket(ApiConfig.PORT)
            while (running) {
                val client = serverSocket?.accept() ?: break
                pool.execute { handle(client) }
            }
        } catch (_: Exception) {
            // 端口被占等：停服务，设置页开关状态由用户重试
            running = false
            stopSelf()
        }
    }

    private fun rateOk(ip: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(rate) {
            val list = rate.getOrPut(ip) { mutableListOf() }
            list.removeAll { now - it > 60_000 }
            if (list.size >= ApiConfig.RATE_PER_MIN) return false
            list.add(now)
            return true
        }
    }

    private fun handle(client: Socket) {
        client.use { sock ->
            try {
                sock.soTimeout = 30_000
                val ip = sock.inetAddress?.hostAddress ?: "?"
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), "UTF-8"))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return respond(sock, 400, err("坏请求"))
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore("?")
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    if (i > 0) headers[line.substring(0, i).trim().lowercase()] =
                        line.substring(i + 1).trim()
                }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                if (len > ApiConfig.MAX_BODY)
                    return respond(sock, 413, err("请求体超过10MB上限"))
                val body = if (len > 0) {
                    val buf = CharArray(len)
                    var read = 0
                    while (read < len) {
                        val n = reader.read(buf, read, len - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(buf, 0, read)
                } else ""
                if (!rateOk(ip)) return respond(sock, 429, err("请求太频繁，每分钟上限120次"))
                if (!authorized(headers))
                    return respond(sock, 401, err("Token不对或没带Token（Authorization: Bearer <Token>）"))
                route(sock, method, path, body)
            } catch (e: Exception) {
                try { respond(sock, 500, err("服务器错误：${e.message}")) } catch (_: Exception) { }
            }
        }
    }

    private fun authorized(headers: Map<String, String>): Boolean {
        val expected = ApiConfig.token(this)
        val got = headers["authorization"]?.removePrefix("Bearer ")?.trim()
            ?: headers["x-api-key"]?.trim() ?: return false
        return MessageDigest.isEqual(
            got.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    private fun err(msg: String): JSONObject = JSONObject().put("error", msg)

    private fun respond(sock: Socket, code: Int, json: JSONObject?) {
        val body = json?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val head = "HTTP/1.1 $code ${reason(code)}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        val out = sock.getOutputStream()
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"; 202 -> "Accepted"; 400 -> "Bad Request"
        401 -> "Unauthorized"; 404 -> "Not Found"; 413 -> "Payload Too Large"
        429 -> "Too Many Requests"; else -> "Internal Server Error"
    }

    /** v1.1.4 API 可选 context 数组 [{src,dst}]：结合上下文纠正翻译。 */
    private fun parseContext(req: JSONObject): List<ContextPair>? {
        val arr = req.optJSONArray("context") ?: return null
        val out = mutableListOf<ContextPair>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val src = o.optString("src"); val dst = o.optString("dst")
            if (src.isNotBlank()) out.add(ContextPair(src, dst))
        }
        return out.ifEmpty { null }
    }

    private fun route(sock: Socket, method: String, path: String, body: String) {
        when {
            method == "GET" && path == "/health" ->
                respond(sock, 200, healthJson())
            method == "POST" && path == "/translate" -> {
                val req = JSONObject(body)
                val text = req.optString("text")
                if (text.isBlank()) return respond(sock, 400, err("缺参数 text"))
                val from = req.optString("from", "auto")
                val to = req.optString("to", "zh-CN")
                val engine = req.optString("engine", "")
                val out = Translator.translateMode(
                    text, from, to, Store(this),
                    if (engine == "online") "online" else if (engine == "local") "local" else null,
                    "api", parseContext(req))
                respond(sock, 200, JSONObject()
                    .put("text", text).put("translated", out)
                    .put("from", from).put("to", to)
                    .put("engine", if (engine.isEmpty()) Store(this).modelMode else engine))
            }
            method == "POST" && path == "/ocr" -> {
                val req = JSONObject(body)
                val b64 = req.optString("image_base64")
                if (b64.isBlank()) return respond(sock, 400, err("缺参数 image_base64"))
                val text = ocrBase64(b64, req.optString("from", "auto"))
                val result = JSONObject().put("text", text)
                if (req.optBoolean("translate", false) && text.isNotBlank()) {
                    val from = req.optString("from", "auto")
                    val to = req.optString("to", "zh-CN")
                    val engine = req.optString("engine", "")
                    result.put("translated", Translator.translateMode(
                        text, from, to, Store(this),
                        if (engine == "online") "online" else if (engine == "local") "local" else null,
                        "api", parseContext(req)))
                }
                respond(sock, 200, result)
            }
            method == "GET" && path == "/asr/status" ->
                respond(sock, 200, asrStatusJson())
            method == "GET" && path == "/models" ->
                respond(sock, 200, modelsJson())
            method == "POST" && path == "/mcp" -> handleMcp(sock, body)
            else -> respond(sock, 404, err("没有这个接口：$method $path"))
        }
    }

    private fun healthJson(): JSONObject = JSONObject()
        .put("ok", true).put("app", "君语悦").put("version", "1.1.4")
        .put("port", ApiConfig.PORT)
        .put("modelMode", Store(this).modelMode)

    private fun asrStatusJson(): JSONObject {
        val o = JSONObject()
        for (lang in listOf("en", "zh-CN", "ja")) {
            o.put(lang, JSONObject()
                .put("installed", VoskModels.installedDir(this, lang) != null)
                .put("bundled", VoskModels.hasBundled(this, lang))
                .put("label", VoskModels.installedLabel(this, lang) ?: ""))
        }
        return o.put("status", VoskModels.statusText(this))
    }

    private fun modelsJson(): JSONObject {
        val arr = JSONArray()
        for (spec in VoskModels.ALL) {
            arr.put(JSONObject()
                .put("id", spec.id).put("lang", spec.lang)
                .put("label", spec.label).put("sizeBytes", spec.sizeBytes)
                .put("installed", VoskModels.installedDir(this, spec.lang)?.name == spec.id)
                .put("bundled", VoskModels.bundledSpec(spec.lang)?.id == spec.id &&
                    VoskModels.hasBundled(this, spec.lang)))
        }
        return JSONObject().put("models", arr)
    }

    private fun ocrBase64(b64: String, lang: String = "auto"): String {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw Exception("图片解码失败，不是有效图片")
        // v1.1.2 OCR accuracy: same OcrEngine as UI (language-matched
        // model, upscale/enhance voting, cleanup), lang from caller.
        return kotlinx.coroutines.runBlocking {
            OcrEngine.recognize(bmp, lang.ifBlank { "auto" }).text
        }
    }

    // ---- MCP over HTTP（Streamable HTTP 无状态，JSON-RPC 2.0） ----
    private fun handleMcp(sock: Socket, body: String) {
        val req = try { JSONObject(body) } catch (_: Exception) {
            return respond(sock, 400, rpcError(null, -32700, "JSON解析失败"))
        }
        val id = if (req.has("id")) req.get("id") else null
        val method = req.optString("method")
        val params = req.optJSONObject("params") ?: JSONObject()
        when (method) {
            "initialize" -> respond(sock, 200, rpcResult(id, JSONObject()
                .put("protocolVersion", "2025-03-26")
                .put("capabilities", JSONObject().put("tools",
                    JSONObject().put("listChanged", false)))
                .put("serverInfo", JSONObject()
                    .put("name", "junyuyue").put("version", "1.1.4"))))
            "notifications/initialized" -> respond(sock, 202, null)
            "ping" -> respond(sock, 200, rpcResult(id, JSONObject()))
            "tools/list" -> respond(sock, 200, rpcResult(id,
                JSONObject().put("tools", toolsList())))
            "tools/call" -> {
                val name = params.optString("name")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                try {
                    val out = callTool(name, args)
                    respond(sock, 200, rpcResult(id, JSONObject()
                        .put("content", JSONArray().put(JSONObject()
                            .put("type", "text").put("text", out.toString())))
                        .put("structuredContent", out)
                        .put("isError", false)))
                } catch (e: Exception) {
                    respond(sock, 200, rpcResult(id, JSONObject()
                        .put("content", JSONArray().put(JSONObject()
                            .put("type", "text").put("text", "工具出错：${e.message}")))
                        .put("isError", true)))
                }
            }
            else -> respond(sock, 200, rpcError(id, -32601, "不支持的方法：$method"))
        }
    }

    private fun rpcResult(id: Any?, result: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)

    private fun rpcError(id: Any?, code: Int, msg: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
        .put("error", JSONObject().put("code", code).put("message", msg))

    private fun toolSchema(props: JSONObject, required: JSONArray): JSONObject =
        JSONObject().put("type", "object").put("properties", props)
            .put("required", required)

    private fun strProp(desc: String): JSONObject =
        JSONObject().put("type", "string").put("description", desc)

    private fun toolsList(): JSONArray = JSONArray()
        .put(JSONObject().put("name", "translate_text")
            .put("description", "翻译文本。engine=local本地离线（默认）/online线上")
            .put("inputSchema", toolSchema(JSONObject()
                .put("text", strProp("要翻译的文本"))
                .put("from", strProp("源语言代码，如 en/ja/zh-CN/auto"))
                .put("to", strProp("目标语言代码，如 zh-CN"))
                .put("engine", strProp("local 或 online，可空")),
                JSONArray().put("text"))))
        .put(JSONObject().put("name", "ocr_image")
            .put("description", "OCR识别图片文字，可选顺带翻译")
            .put("inputSchema", toolSchema(JSONObject()
                .put("image_base64", strProp("图片的base64"))
                .put("translate", JSONObject().put("type", "boolean")
                    .put("description", "是否顺带翻译"))
                .put("from", strProp("源语言代码"))
                .put("to", strProp("目标语言代码"))
                .put("engine", strProp("local 或 online，可空")),
                JSONArray().put("image_base64"))))
        .put(JSONObject().put("name", "list_models")
            .put("description", "列出离线语音模型及安装/内置状态")
            .put("inputSchema", toolSchema(JSONObject(), JSONArray())))
        .put(JSONObject().put("name", "health")
            .put("description", "健康检查：版本、端口、当前模型模式")
            .put("inputSchema", toolSchema(JSONObject(), JSONArray())))

    private fun callTool(name: String, args: JSONObject): JSONObject = when (name) {
        "translate_text" -> {
            val text = args.optString("text")
            if (text.isBlank()) throw Exception("缺参数 text")
            val engine = args.optString("engine", "")
            JSONObject().put("translated", Translator.translateMode(
                text, args.optString("from", "auto"), args.optString("to", "zh-CN"),
                Store(this),
                if (engine == "online") "online" else if (engine == "local") "local" else null,
                "api", parseContext(args)))
        }
        "ocr_image" -> {
            val b64 = args.optString("image_base64")
            if (b64.isBlank()) throw Exception("缺参数 image_base64")
            val text = ocrBase64(b64, args.optString("from", "auto"))
            val o = JSONObject().put("text", text)
            if (args.optBoolean("translate", false) && text.isNotBlank()) {
                val engine = args.optString("engine", "")
                o.put("translated", Translator.translateMode(
                    text, args.optString("from", "auto"), args.optString("to", "zh-CN"),
                    Store(this),
                    if (engine == "online") "online" else if (engine == "local") "local" else null,
                    "api", parseContext(args)))
            }
            o
        }
        "list_models" -> modelsJson()
        "health" -> healthJson()
        else -> throw Exception("没有这个工具：$name")
    }
}
