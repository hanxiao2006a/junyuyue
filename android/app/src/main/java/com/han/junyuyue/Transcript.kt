package com.han.junyuyue

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 全文记录 v1.1.2（Han 要求）：实时字幕/语音翻译从开始到结束自动记录，
 * 一段一段存（时间戳+原文+译文），也能合并成完整全文；全文与分段都支持
 * 一键导出 Word（真 .docx）与 TXT，分享或保存到文件，历史页回看导出。
 * 数据存 App 私有目录 transcripts.json（不占 SharedPreferences 大字符串），
 * 最多保留 100 次会话、单次最多 5000 段，超出删最旧。
 */
data class TranscriptSegment(
    val time: Long, val src: String, val dst: String,
    val from: String, val to: String
)

data class TranscriptSession(
    val id: Long, val kind: String, // 实时字幕 / 语音翻译
    val start: Long, var end: Long, var ended: Boolean,
    val from: String, val to: String,
    val segments: MutableList<TranscriptSegment> = mutableListOf()
) {
    /** 合并全文：原文一段、译文一段（段间空格，中文译文不加空格也通顺）。 */
    fun fullSrc(): String = segments.joinToString(" ") { it.src.trim() }.trim()
    fun fullDst(): String = segments.joinToString(" ") { it.dst.trim() }.trim()
    fun durationSec(): Long = ((end - start).coerceAtLeast(0)) / 1000
}

object TranscriptStore {
    private const val MAX_SESSIONS = 100
    private const val MAX_SEGMENTS = 5000
    @Volatile private var activeId: Long = 0L

    private fun file(ctx: Context) = File(ctx.filesDir, "transcripts.json")

    @Synchronized
    fun list(ctx: Context): MutableList<TranscriptSession> {
        val f = file(ctx)
        if (!f.exists()) return mutableListOf()
        val out = mutableListOf<TranscriptSession>()
        try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val segs = mutableListOf<TranscriptSegment>()
                val sa = o.optJSONArray("segments") ?: JSONArray()
                for (j in 0 until sa.length()) {
                    val s = sa.getJSONObject(j)
                    segs.add(TranscriptSegment(
                        s.optLong("time"), s.optString("src"), s.optString("dst"),
                        s.optString("from"), s.optString("to")))
                }
                out.add(TranscriptSession(
                    o.optLong("id"), o.optString("kind"),
                    o.optLong("start"), o.optLong("end"), o.optBoolean("ended"),
                    o.optString("from"), o.optString("to"), segs))
            }
        } catch (_: Exception) {
        }
        return out
    }

    @Synchronized
    private fun save(ctx: Context, list: List<TranscriptSession>) {
        try {
            val arr = JSONArray()
            list.take(MAX_SESSIONS).forEach { s ->
                val sa = JSONArray()
                s.segments.take(MAX_SEGMENTS).forEach { g ->
                    sa.put(JSONObject().put("time", g.time).put("src", g.src)
                        .put("dst", g.dst).put("from", g.from).put("to", g.to))
                }
                arr.put(JSONObject().put("id", s.id).put("kind", s.kind)
                    .put("start", s.start).put("end", s.end).put("ended", s.ended)
                    .put("from", s.from).put("to", s.to).put("segments", sa))
            }
            val tmp = File(ctx.filesDir, "transcripts.json.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            tmp.renameTo(file(ctx))
        } catch (_: Exception) {
        }
    }

    /** 开始一次记录（点开始实时字幕/语音翻译时调用）。 */
    @Synchronized
    fun start(ctx: Context, kind: String, from: String, to: String): Long {
        finishLocked(ctx) // 上一次没正常结束的先收尾，不串段
        val now = System.currentTimeMillis()
        val list = list(ctx)
        list.add(0, TranscriptSession(now, kind, now, now, false, from, to))
        activeId = now
        save(ctx, list)
        return now
    }

    /** 记一段（每翻完一句调用）；与上一段完全相同不重复记。 */
    @Synchronized
    fun append(ctx: Context, src: String, dst: String, from: String, to: String) {
        val s = src.trim(); val d = dst.trim()
        if (s.isEmpty() || d.isEmpty()) return
        if (d.startsWith("翻译失败")) return
        val list = list(ctx)
        var session = list.firstOrNull { it.id == activeId && !it.ended }
        if (session == null) {
            // 服务重启等异常下没有活动会话：自动开一个，不丢记录
            val now = System.currentTimeMillis()
            session = TranscriptSession(now, "实时翻译", now, now, false, from, to)
            list.add(0, session); activeId = now
        }
        val last = session.segments.lastOrNull()
        if (last != null && last.src == s && last.dst == d) return
        if (session.segments.size >= MAX_SEGMENTS) return
        val now = System.currentTimeMillis()
        session.segments.add(TranscriptSegment(now, s, d, from, to))
        session.end = now
        save(ctx, list)
    }

    @Synchronized
    fun finish(ctx: Context) = finishLocked(ctx)

    private fun finishLocked(ctx: Context) {
        if (activeId == 0L) return
        val list = list(ctx)
        val session = list.firstOrNull { it.id == activeId }
        if (session != null) {
            session.ended = true
            session.end = maxOf(session.end, System.currentTimeMillis())
            // 一段都没记上的空会话不留
            if (session.segments.isEmpty()) list.remove(session)
            save(ctx, list)
        }
        activeId = 0L
    }

    @Synchronized
    fun delete(ctx: Context, id: Long) {
        save(ctx, list(ctx).filterNot { it.id == id })
        if (activeId == id) activeId = 0L
    }

    @Synchronized
    fun clear(ctx: Context) {
        save(ctx, emptyList()); activeId = 0L
    }

    fun isRecording(): Boolean = activeId != 0L
}

/** 全文记录导出：TXT 纯文本 + Word 真 .docx（Office Open XML zip）。 */
object TranscriptExport {
    private val clockFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
    private val nameFmt = SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA)

    fun relTime(session: TranscriptSession, time: Long): String {
        val sec = ((time - session.start).coerceAtLeast(0)) / 1000
        return "%02d:%02d".format(sec / 60, sec % 60)
    }

    fun title(session: TranscriptSession): String =
        "君语悦全文记录 · ${session.kind} · ${clockFmt.format(Date(session.start))}"

    fun fileName(session: TranscriptSession, mode: String, ext: String): String =
        "君语悦全文记录-${session.kind}-${if (mode == "full") "全文" else "分段"}-" +
            "${nameFmt.format(Date(session.start))}.$ext"

    private fun headerLines(session: TranscriptSession): List<String> = listOf(
        title(session),
        "语言：${Langs.byCode(session.from).name} → ${Langs.byCode(session.to).name}" +
            "　共 ${session.segments.size} 段　时长约 ${session.durationSec()} 秒" +
            if (session.ended) "" else "（记录中）",
        "开始：${clockFmt.format(Date(session.start))}　结束：${clockFmt.format(Date(session.end))}"
    )

    /** mode: full=合并全文 / segments=分段列表 */
    fun buildTxt(session: TranscriptSession, mode: String): String {
        val sb = StringBuilder()
        headerLines(session).forEach { sb.append(it).append("\n") }
        sb.append("\n")
        if (mode == "full") {
            sb.append("【原文全文】\n").append(session.fullSrc()).append("\n\n")
            sb.append("【译文全文】\n").append(session.fullDst()).append("\n")
        } else {
            sb.append("【分段记录】\n")
            session.segments.forEachIndexed { i, g ->
                sb.append("\n[${relTime(session, g.time)}] 第${i + 1}段\n")
                sb.append("原文：").append(g.src).append("\n")
                sb.append("译文：").append(g.dst).append("\n")
            }
        }
        return sb.toString()
    }

    private fun esc(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun para(text: String, bold: Boolean = false, sizeHalfPt: Int = 24): String {
        val runs = text.split("\n").joinToString("") { line ->
            "<w:r><w:rPr>${if (bold) "<w:b/>" else ""}<w:sz w:val=\"$sizeHalfPt\"/>" +
                "<w:rFonts w:ascii=\"Calibri\" w:eastAsia=\"Microsoft YaHei\"/></w:rPr>" +
                "<w:t xml:space=\"preserve\">${esc(line)}</w:t></w:r><w:r><w:br/></w:r>"
        }
        return "<w:p>$runs</w:p>"
    }

    /** 真 .docx：zip 内 [Content_Types].xml + _rels/.rels + word/document.xml，
     *  Word/WPS/手机文档 App 直接打开。 */
    fun buildDocx(session: TranscriptSession, mode: String): ByteArray {
        val body = StringBuilder()
        body.append(para(title(session), bold = true, sizeHalfPt = 36))
        headerLines(session).drop(1).forEach { body.append(para(it, sizeHalfPt = 22)) }
        if (mode == "full") {
            body.append(para("原文全文", bold = true, sizeHalfPt = 30))
            body.append(para(session.fullSrc()))
            body.append(para("译文全文", bold = true, sizeHalfPt = 30))
            body.append(para(session.fullDst()))
        } else {
            body.append(para("分段记录", bold = true, sizeHalfPt = 30))
            session.segments.forEachIndexed { i, g ->
                body.append(para("[${relTime(session, g.time)}] 第${i + 1}段",
                    bold = true, sizeHalfPt = 24))
                body.append(para("原文：${g.src}"))
                body.append(para("译文：${g.dst}"))
            }
        }
        val document = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            "<w:body>$body<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>" +
            "<w:pgMar w:top=\"1134\" w:bottom=\"1134\" w:left=\"1134\" w:right=\"1134\"/>" +
            "</w:sectPr></w:body></w:document>"
        val contentTypes = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Override PartName=\"/word/document.xml\" " +
            "ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>" +
            "</Types>"
        val rels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            "<Relationship Id=\"rId1\" " +
            "Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" " +
            "Target=\"word/document.xml\"/></Relationships>"
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("[Content_Types].xml", contentTypes)
            entry("_rels/.rels", rels)
            entry("word/document.xml", document)
        }
        return out.toByteArray()
    }

    /** 通用一键导出 v1.1.2 补充：文本/OCR页单次结果也导 Word/TXT。
     *  sections = 小标题 to 正文。 */
    fun genericFileName(kind: String, ext: String): String =
        "君语悦${kind}导出-${nameFmt.format(Date())}.$ext"

    fun buildGenericTxt(title: String, sections: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        sb.append(title).append("\n")
        sb.append("导出时间：").append(clockFmt.format(Date())).append("\n")
        sections.forEach { (h, body) ->
            sb.append("\n【").append(h).append("】\n").append(body).append("\n")
        }
        return sb.toString()
    }

    fun buildGenericDocx(title: String, sections: List<Pair<String, String>>): ByteArray {
        val body = StringBuilder()
        body.append(para(title, bold = true, sizeHalfPt = 36))
        body.append(para("导出时间：" + clockFmt.format(Date()), sizeHalfPt = 22))
        sections.forEach { (h, text) ->
            body.append(para(h, bold = true, sizeHalfPt = 30))
            body.append(para(text))
        }
        return docxBytes(body.toString())
    }

    private fun docxBytes(body: String): ByteArray {
        val document = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            "<w:body>$body<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>" +
            "<w:pgMar w:top=\"1134\" w:bottom=\"1134\" w:left=\"1134\" w:right=\"1134\"/>" +
            "</w:sectPr></w:body></w:document>"
        val contentTypes = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Override PartName=\"/word/document.xml\" " +
            "ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>" +
            "</Types>"
        val rels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            "<Relationship Id=\"rId1\" " +
            "Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" " +
            "Target=\"word/document.xml\"/></Relationships>"
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("[Content_Types].xml", contentTypes)
            entry("_rels/.rels", rels)
            entry("word/document.xml", document)
        }
        return out.toByteArray()
    }
}
