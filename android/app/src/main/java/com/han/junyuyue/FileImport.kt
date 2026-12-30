package com.han.junyuyue

import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.util.zip.InflaterInputStream
import java.util.zip.ZipInputStream

/**
 * 一键导入文件 v1.1.3（Han：支持导入 TXT/Word/Excel/PDF/Markdown，
 * 一键导入并翻译朗读）。本地真解析，不上传：
 * - txt/md：UTF-8 解码，失败回退 GBK（国内旧文档常见）
 * - docx：zip 解 word/document.xml，逐段取 w:t 文字（真解析）
 * - xlsx：zip 解 sharedStrings + 各 sheet，逐行逐格取文字，制表符分格
 * - pdf：解析内容流（FlateDecode 解压）取 Tj/TJ 文字；
 *   扫描件 PDF 没有文字层，提取为空，界面提示走 OCR 逐页识别
 * 纯 JVM 实现（无 Android 依赖），样例文件可本地真解析验证。
 */
data class ImportedDoc(
    val name: String,
    val format: String,               // txt/md/docx/xlsx/pdf
    val paragraphs: List<String>,     // 分段原文（段落/表格行/PDF段）
    val note: String = ""             // 提示（如扫描件需OCR）
) {
    val fullText: String get() = paragraphs.joinToString("\n")
    val charCount: Int get() = paragraphs.sumOf { it.length }
}

object FileImport {
    val supportedExts = listOf("txt", "md", "docx", "xlsx", "pdf")

    fun extOf(name: String): String =
        name.substringAfterLast('.', "").lowercase()

    /** 解析文件字节。格式不支持/损坏抛 Exception 带具体原因。 */
    fun parse(name: String, bytes: ByteArray): ImportedDoc {
        if (bytes.isEmpty()) throw Exception("文件是空的（0字节），换一个文件")
        return when (val ext = extOf(name)) {
            "txt", "md", "markdown" -> parseText(name, ext, bytes)
            "docx" -> parseDocx(name, bytes)
            "xlsx" -> parseXlsx(name, bytes)
            "pdf" -> parsePdf(name, bytes)
            "doc", "xls" -> throw Exception(
                "旧版 .${ext} 格式不支持，请在电脑上另存为 .${ext}x 后再导入")
            else -> throw Exception(
                "不支持这个格式（.${ext.ifEmpty { "无扩展名" }}），支持 TXT/Markdown/Word(.docx)/Excel(.xlsx)/PDF")
        }
    }

    // ---------- txt / md ----------
    private fun decodeText(bytes: ByteArray): String {
        // 去 UTF-8 BOM；严格 UTF-8 失败回退 GBK
        val b = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) bytes.copyOfRange(3, bytes.size) else bytes
        return try {
            Charset.forName("UTF-8").newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(b)).toString()
        } catch (e: Exception) {
            String(b, Charset.forName("GBK"))
        }
    }

    private fun parseText(name: String, ext: String, bytes: ByteArray): ImportedDoc {
        val text = decodeText(bytes)
        val paras = splitParagraphs(text)
        if (paras.isEmpty()) throw Exception("文件里没有可读文字")
        return ImportedDoc(name, if (ext == "markdown") "md" else ext, paras)
    }

    /** 按空行/换行分段，去空白段。 */
    fun splitParagraphs(text: String): List<String> =
        text.replace("\r\n", "\n").replace('\r', '\n')
            .split(Regex("\n\\s*\n|\n"))
            .map { it.trim() }.filter { it.isNotEmpty() }

    // ---------- zip 工具（docx/xlsx 共用） ----------
    private fun unzipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var e = zip.nextEntry
            while (e != null) {
                if (!e.isDirectory) map[e.name] = zip.readBytes()
                e = zip.nextEntry
            }
        }
        if (map.isEmpty()) throw Exception("文件损坏：不是有效的 Office 文档（解不开压缩包）")
        return map
    }

    private fun xmlUnescape(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace(Regex("&#x([0-9a-fA-F]+);")) {
            it.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: ""
        }
        .replace(Regex("&#(\\d+);")) {
            it.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: ""
        }
        .replace("&amp;", "&")

    // ---------- docx ----------
    private fun parseDocx(name: String, bytes: ByteArray): ImportedDoc {
        val entries = unzipEntries(bytes)
        val xmlBytes = entries["word/document.xml"]
            ?: throw Exception("文件损坏：Word 文档里没有正文（word/document.xml 缺失）")
        val xml = String(xmlBytes, Charsets.UTF_8)
        val paras = mutableListOf<String>()
        // 逐段 w:p，段内取全部 w:t，w:tab→制表符，w:br→换行
        for (pm in Regex("<w:p[\\s>].*?</w:p>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            val sb = StringBuilder()
            val token = Regex("<w:t[^>]*>(.*?)</w:t>|<w:tab\\s*/>|<w:br\\s*/>",
                RegexOption.DOT_MATCHES_ALL)
            for (tm in token.findAll(pm.value)) {
                when {
                    tm.value.startsWith("<w:tab") -> sb.append('\t')
                    tm.value.startsWith("<w:br") -> sb.append('\n')
                    else -> sb.append(xmlUnescape(tm.groupValues[1]))
                }
            }
            val line = sb.toString().trim()
            if (line.isNotEmpty()) paras.add(line)
        }
        if (paras.isEmpty()) throw Exception("Word 文档里没有提取到文字（可能是纯图片文档）")
        return ImportedDoc(name, "docx", paras)
    }

    // ---------- xlsx ----------
    private fun parseXlsx(name: String, bytes: ByteArray): ImportedDoc {
        val entries = unzipEntries(bytes)
        // 共享字符串表
        val shared = mutableListOf<String>()
        entries["xl/sharedStrings.xml"]?.let { sb ->
            val xml = String(sb, Charsets.UTF_8)
            for (sim in Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
                val t = Regex("<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(sim.groupValues[1])
                    .joinToString("") { xmlUnescape(it.groupValues[1]) }
                shared.add(t)
            }
        }
        val sheetNames = entries.keys
            .filter { it.matches(Regex("xl/worksheets/sheet\\d+\\.xml")) }
            .sortedBy { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        if (sheetNames.isEmpty())
            throw Exception("文件损坏：Excel 里没有工作表（xl/worksheets 缺失）")
        val paras = mutableListOf<String>()
        sheetNames.forEachIndexed { idx, sheet ->
            val xml = String(entries[sheet]!!, Charsets.UTF_8)
            val rows = mutableListOf<String>()
            for (rm in Regex("<row[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
                val cells = mutableListOf<String>()
                for (cm in Regex("<c(?:\\s[^>]*)?>(.*?)</c>|<c(?:\\s[^>]*)?/>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(rm.groupValues[1])) {
                    val attrs = cm.value.substringBefore('>')
                    val inner = cm.groupValues[1]
                    val v = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL)
                        .find(inner)?.groupValues?.get(1)?.let { xmlUnescape(it) }
                    val inline = Regex("<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL)
                        .findAll(inner).joinToString("") { xmlUnescape(it.groupValues[1]) }
                    val cell = when {
                        inline.isNotEmpty() -> inline
                        v == null -> ""
                        attrs.contains("t=\"s\"") ->
                            shared.getOrNull(v.toIntOrNull() ?: -1) ?: ""
                        else -> v
                    }
                    cells.add(cell.trim())
                }
                val line = cells.joinToString("\t").trim()
                if (line.isNotEmpty()) rows.add(line)
            }
            if (rows.isNotEmpty()) {
                if (sheetNames.size > 1) paras.add("【工作表${idx + 1}】")
                paras.addAll(rows)
            }
        }
        if (paras.isEmpty()) throw Exception("Excel 里没有提取到文字（表格是空的）")
        return ImportedDoc(name, "xlsx", paras)
    }

    // ---------- pdf ----------
    /**
     * PDF 文字提取：找全部 stream…endstream，FlateDecode 解压后
     * 取 Tj/TJ/'/" 操作符里的文字（字面量字符串+十六进制字符串）。
     * 扫描件没有文字层→段落为空+note 提示走 OCR，不假装提取成功。
     */
    private fun parsePdf(name: String, bytes: ByteArray): ImportedDoc {
        val head = String(bytes.copyOf(minOf(bytes.size, 1024)), Charsets.ISO_8859_1)
        if (!head.contains("%PDF"))
            throw Exception("文件损坏：不是有效的 PDF（文件头不对）")
        val raw = String(bytes, Charsets.ISO_8859_1)
        val paras = mutableListOf<String>()
        var pos = 0
        while (true) {
            val sIdx = raw.indexOf("stream", pos)
            if (sIdx < 0) break
            // 跳过 endstream 里的 stream
            if (sIdx >= 3 && raw.substring(sIdx - 3, sIdx) == "end") { pos = sIdx + 6; continue }
            var start = sIdx + 6
            if (start < raw.length && raw[start] == '\r') start++
            if (start < raw.length && raw[start] == '\n') start++
            val eIdx = raw.indexOf("endstream", start)
            if (eIdx < 0) break
            val dict = raw.substring(maxOf(0, sIdx - 512), sIdx)
            val data = bytes.copyOfRange(start, eIdx)
            val content: ByteArray? = if (dict.contains("FlateDecode")) {
                try {
                    InflaterInputStream(ByteArrayInputStream(data)).readBytes()
                } catch (e: Exception) { null }
            } else data
            if (content != null) {
                val text = extractPdfText(String(content, Charsets.ISO_8859_1))
                paras.addAll(splitParagraphs(text))
            }
            pos = eIdx + 9
        }
        val cleaned = paras.map { it.trim() }.filter { it.length >= 2 }
        return if (cleaned.isEmpty()) ImportedDoc(
            name, "pdf", emptyList(),
            "这个 PDF 没提取到文字层，可能是扫描件（图片版）。点「扫描件OCR识别」逐页识别后再翻译朗读。")
        else ImportedDoc(name, "pdf", cleaned)
    }

    /** 从 PDF 内容流取文字：(…)Tj、[…]TJ、(…)’、(…)” 与十六进制 <…>Tj。 */
    internal fun extractPdfText(content: String): String {
        val sb = StringBuilder()
        var i = 0
        val n = content.length
        fun readLiteral(from: Int): Pair<String, Int> {
            // from 指向 '('，处理转义与嵌套括号
            val out = StringBuilder()
            var depth = 1
            var j = from + 1
            while (j < n && depth > 0) {
                val c = content[j]
                when {
                    c == '\\' && j + 1 < n -> {
                        when (val e = content[j + 1]) {
                            'n' -> { out.append('\n'); j += 2 }
                            'r' -> { out.append('\r'); j += 2 }
                            't' -> { out.append('\t'); j += 2 }
                            '(', ')', '\\' -> { out.append(e); j += 2 }
                            in '0'..'7' -> {
                                var oct = ""
                                var k = j + 1
                                while (k < n && k < j + 4 && content[k] in '0'..'7') {
                                    oct += content[k]; k++
                                }
                                out.append((oct.toIntOrNull(8) ?: 32).toChar())
                                j = k
                            }
                            else -> { out.append(e); j += 2 }
                        }
                    }
                    c == '(' -> { depth++; out.append(c); j++ }
                    c == ')' -> { depth--; if (depth > 0) out.append(c); j++ }
                    else -> { out.append(c); j++ }
                }
            }
            return out.toString() to j
        }
        fun readHex(from: Int): Pair<String, Int> {
            // from 指向 '<'（非 '<<'）
            val end = content.indexOf('>', from)
            if (end < 0) return "" to n
            val hex = content.substring(from + 1, end).filter { !it.isWhitespace() }
            val bytes = mutableListOf<Byte>()
            var k = 0
            while (k + 1 < hex.length) {
                hex.substring(k, k + 2).toIntOrNull(16)?.let { bytes.add(it.toByte()) }
                k += 2
            }
            // UTF-16BE（带 FEFF 或偶数长且高字节为0）优先，否则按字节直转
            val arr = bytes.toByteArray()
            val text = when {
                arr.size >= 2 && arr[0] == 0xFE.toByte() && arr[1] == 0xFF.toByte() ->
                    String(arr, 2, arr.size - 2, Charsets.UTF_16BE)
                arr.size >= 4 && arr[0] == 0.toByte() && arr[2] == 0.toByte() ->
                    String(arr, Charsets.UTF_16BE)
                else -> String(arr, Charsets.ISO_8859_1)
            }
            return text to end + 1
        }
        while (i < n) {
            val c = content[i]
            when {
                c == '(' -> {
                    val (text, next) = readLiteral(i)
                    // 后面跟 Tj/'/" 或在 TJ 数组里才算文字
                    val tail = content.substring(next, minOf(n, next + 24))
                    if (Regex("^\\s*(Tj|'|\")").containsMatchIn(tail) ||
                        tail.trimStart().startsWith("-") || tail.contains("]"))
                        sb.append(decodePdfBytes(text))
                    i = next
                }
                c == '<' && i + 1 < n && content[i + 1] != '<' -> {
                    val (text, next) = readHex(i)
                    val tail = content.substring(next, minOf(n, next + 24))
                    if (Regex("^\\s*(Tj|'|\")").containsMatchIn(tail) ||
                        tail.trimStart().startsWith("-") || tail.contains("]"))
                        sb.append(text)
                    i = next
                }
                // 换行/定位操作符→段落分隔
                content.startsWith("Td", i) || content.startsWith("TD", i) ||
                    content.startsWith("T*", i) || content.startsWith("ET", i) -> {
                    sb.append('\n'); i += 2
                }
                else -> i++
            }
        }
        return sb.toString()
    }

    /** 字面量字符串按 ISO-8859-1 读入；含 UTF-16BE 特征时转码。 */
    private fun decodePdfBytes(s: String): String {
        val bytes = s.toByteArray(Charsets.ISO_8859_1)
        return when {
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[2] == 0.toByte() ->
                String(bytes, Charsets.UTF_16BE)
            else -> s
        }
    }

    /** 分段翻译的合并块：段落合并到约 maxChars 一块，减少请求次数。 */
    fun chunkParagraphs(paras: List<String>, maxChars: Int = 800): List<String> {
        val chunks = mutableListOf<String>()
        val cur = StringBuilder()
        for (p in paras) {
            if (p.length > maxChars) {
                if (cur.isNotEmpty()) { chunks.add(cur.toString()); cur.clear() }
                var rest = p
                while (rest.length > maxChars) {
                    val cut = rest.lastIndexOfAny(
                        charArrayOf('。', '.', '!', '！', '?', '？', '\n'), maxChars)
                        .takeIf { it > maxChars / 3 } ?: maxChars
                    chunks.add(rest.substring(0, cut + 1).trim())
                    rest = rest.substring(cut + 1)
                }
                if (rest.isNotBlank()) cur.append(rest.trim())
            } else if (cur.length + p.length + 1 > maxChars && cur.isNotEmpty()) {
                chunks.add(cur.toString()); cur.clear(); cur.append(p)
            } else {
                if (cur.isNotEmpty()) cur.append('\n')
                cur.append(p)
            }
        }
        if (cur.isNotEmpty()) chunks.add(cur.toString())
        return chunks.filter { it.isNotBlank() }
    }
}
