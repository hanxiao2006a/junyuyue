package com.han.junyuyue

/**
 * v1.1.4 结合上下文纠正翻译（Han：增加结合上下文纠正翻译，让翻译更准确）。
 *
 * 原理：单句翻译最容易错在指代（他/她/它指谁）、术语前后不一致、
 * 字幕断句半句没头没尾。把前几段「原文+译文」一起给引擎，
 * 引擎就能按前文纠正指代、统一人名术语、补全断句意思。
 *
 * 分通道记忆：字幕/语音/文本/OCR/文件/API 各记各的，互不串话；
 * 语言对变了自动清空（换语言前文没用）；15分钟没新段自动过期
 * （换了部电影旧上下文不该带进来）；设置可关、段数可调、可手动清空。
 *
 * 两种用法：
 * 1. Gemma/大模型：前文写进提示词，明确要求纠正指代/术语一致/断句，
 *    只输出本段译文（见 promptBlock）。
 * 2. 免费引擎（本机离线/Google/MyMemory）：没有提示词能力，
 *    用「前文拼接」策略——前几段原文+分隔标记+本段一起送翻，
 *    引擎看到完整语境翻得更准，再把本段译文截出来（见 joinInput/
 *    extractCurrent）；截取失败自动退回只翻本段，绝不把前文译文
 *    当本段结果显示。术语一致靠同一批输入里引擎对同名同译的自然一致。
 */
data class ContextPair(val src: String, val dst: String)

object ContextMemory {
    private class Channel(
        var langKey: String,
        val pairs: ArrayDeque<ContextPair> = ArrayDeque(),
        var lastAt: Long = System.currentTimeMillis()
    )

    private val channels = HashMap<String, Channel>()
    private const val EXPIRE_MS = 15 * 60 * 1000L
    private const val MAX_KEEP = 8

    /** 取某通道前文（最近 count 段，旧→新）。语言对变/过期自动清空。 */
    @Synchronized
    fun get(channel: String, from: String, to: String, count: Int): List<ContextPair> {
        val ch = channels[channel] ?: return emptyList()
        val key = "$from>$to"
        if (ch.langKey != key ||
            System.currentTimeMillis() - ch.lastAt > EXPIRE_MS) {
            channels.remove(channel)
            return emptyList()
        }
        return ch.pairs.takeLast(count.coerceIn(1, 5))
    }

    /** 翻完一段记一段；重复段、失败段不记。 */
    @Synchronized
    fun record(channel: String, from: String, to: String, src: String, dst: String) {
        val s = src.trim(); val d = dst.trim()
        if (s.isEmpty() || d.isEmpty()) return
        if (d.startsWith("翻译失败")) return
        val key = "$from>$to"
        var ch = channels[channel]
        if (ch == null || ch.langKey != key ||
            System.currentTimeMillis() - ch.lastAt > EXPIRE_MS) {
            ch = Channel(key)
            channels[channel] = ch
        }
        if (ch.pairs.lastOrNull()?.src == s) { ch.lastAt = System.currentTimeMillis(); return }
        ch.pairs.addLast(ContextPair(s, d))
        while (ch.pairs.size > MAX_KEEP) ch.pairs.removeFirst()
        ch.lastAt = System.currentTimeMillis()
    }

    @Synchronized
    fun clearAll() = channels.clear()

    @Synchronized
    fun summary(): String {
        if (channels.isEmpty()) return "暂无上下文记忆"
        return channels.entries.joinToString("；") { (name, ch) ->
            val label = when (name) {
                "subtitle" -> "字幕"; "voice" -> "语音"; "text" -> "文本"
                "ocr" -> "OCR"; "file" -> "文件"; "api" -> "API"; else -> name
            }
            "$label${ch.pairs.size}段"
        }
    }
}

object ContextCorrect {
    /** 分隔标记：免费引擎拼接时隔开前文与本段，截取时按它切。 */
    const val MARKER = "@@@"

    /**
     * Gemma/大模型提示词里的上下文块：给前文对照，要求纠正指代、
     * 术语人名一致、断句补全，只输出本段译文。
     */
    fun promptBlock(pairs: List<ContextPair>): String {
        if (pairs.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("\n\n以下是前文对照（只作理解上下文用，不要重复翻译、不要输出前文）：\n")
        pairs.forEachIndexed { i, p ->
            sb.append("前文${i + 1}原文：${p.src}\n前文${i + 1}译文：${p.dst}\n")
        }
        sb.append("结合前文纠正本段：代词（他/她/它/他们）按前文确定指代对象；" +
            "人名、地名、术语与前文译法保持一致；本段若是断句/半句，按前文补全意思自然翻译。" +
            "只输出本段译文。")
        return sb.toString()
    }

    /**
     * 免费引擎拼接输入：前几段原文（压成一行）+标记+本段。
     * 前文总长超限或本段太长时返回 null（直接翻本段，不硬拼）。
     */
    fun joinInput(pairs: List<ContextPair>, text: String): String? {
        if (pairs.isEmpty()) return null
        if (text.length > 500) return null
        val prev = pairs.map { it.src.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() }
        if (prev.isEmpty()) return null
        val joinedPrev = prev.joinToString("\n")
        if (joinedPrev.length > 800) return null
        return joinedPrev + "\n" + MARKER + "\n" + text
    }

    /**
     * 从拼接译文里截本段：先按标记切（取标记后全部），
     * 标记被引擎吞掉时按行数切（前文几段就去掉前几行）。
     * 截不出/截出空返回 null，调用方退回只翻本段。
     */
    fun extractCurrent(translatedJoined: String, prevCount: Int): String? {
        val out = translatedJoined.trim()
        if (out.isEmpty()) return null
        val idx = out.lastIndexOf(MARKER)
        if (idx >= 0) {
            val cur = out.substring(idx + MARKER.length).trim()
            if (cur.isNotEmpty()) return cur
        }
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size > prevCount) {
            val cur = lines.drop(prevCount).joinToString("\n").trim()
            if (cur.isNotEmpty()) return cur
        }
        return null
    }

    /** 前文里的人名/术语候选（大写词、引号内词），供提示词强调一致。 */
    fun terms(pairs: List<ContextPair>): List<String> {
        val found = LinkedHashSet<String>()
        val cap = Regex("\\b[A-Z][a-zA-Z]{2,}(?:\\s[A-Z][a-zA-Z]{2,})*\\b")
        val quoted = Regex("[「『\"“]([^」』\"”]{2,20})[」』\"”]")
        for (p in pairs) {
            cap.findAll(p.src).forEach { found.add(it.value) }
            quoted.findAll(p.src).forEach { found.add(it.groupValues[1]) }
        }
        return found.take(12)
    }
}
