package com.han.junyuyue

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * OCR accuracy upgrade v1.1.2 (Han: OCR识别准确率还是有点低).
 *
 * Old code problems found by audit:
 *  1) Every OCR path (photo/gallery, subtitle capture, API /ocr) used
 *     ONLY the Chinese recognizer, even for English/Japanese subtitles.
 *     ML Kit's Chinese model reads Latin as a side script and Japanese
 *     kana badly; the dedicated Latin/Japanese models are far better.
 *  2) Raw bitmaps went straight in: small subtitle crops (capture was
 *     capped to 1280 wide, then cropped) and low-contrast photos were
 *     never upscaled/enhanced, so glyphs were tiny and washed out.
 *  3) result.text was used as-is: block order, noise lines from video
 *     background, stray symbols and broken spacing all went to the
 *     translator.
 *
 * Fixes, all on-device/offline:
 *  - Recognizer chosen by source language (en/fr/de/... -> Latin model,
 *    ja -> Japanese model, zh -> Chinese model). "auto" runs Latin +
 *    Chinese and votes by confidence/length/script match.
 *  - Two image variants per recognize (upscaled original + grayscale
 *    contrast-stretched sharpened) and vote: whichever ML Kit reads
 *    with higher confidence wins. Enhancement helps washed-out photos
 *    but can hurt clean screenshots, so never force only one variant.
 *  - Lines sorted by position, low-confidence noise lines dropped,
 *    text cleaned (fullwidth -> halfwidth, spacing, hyphen joins,
 *    common symbol confusions) before translation.
 */
object OcrEngine {

    data class Result(val text: String, val confidence: Float, val engine: String)

    private fun recognizerFor(lang: String): Pair<TextRecognizer, String> = when {
        lang.startsWith("ja") ->
            TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) to "日文模型"
        lang.startsWith("zh") ->
            TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) to "中文模型"
        else ->
            TextRecognition.getClient(TextRecognizerOptions.Builder().build()) to "拉丁模型"
    }

    /** Languages the dedicated models cover; others fall back to Latin. */
    private fun enginesFor(lang: String): List<String> = when {
        lang == "auto" -> listOf("en", "zh-CN")
        lang.startsWith("ja") -> listOf("ja")
        lang.startsWith("zh") -> listOf("zh-CN")
        else -> listOf(lang)
    }

    /**
     * Recognize [bitmap] for source language [lang] ("auto" votes
     * Latin vs Chinese). Returns cleaned text; empty text = nothing
     * readable found. Never throws: failures return empty + engine tag.
     */
    suspend fun recognize(bitmap: Bitmap, lang: String): Result {
        val variants = listOf(
            upscale(bitmap) to "原图放大",
            enhance(bitmap) to "增强图"
        )
        var best: Result? = null
        var bestScore = -1.0
        for (engineLang in enginesFor(lang)) {
            for ((variant, _) in variants) {
                val r = runOnce(variant, engineLang) ?: continue
                if (r.text.isBlank()) continue
                val score = score(r, lang)
                if (score > bestScore) {
                    bestScore = score
                    best = r
                }
            }
        }
        // Free variant bitmaps we created (never the caller's original).
        for ((variant, _) in variants) {
            if (variant !== bitmap && !variant.isRecycled) variant.recycle()
        }
        return best ?: Result("", 0f, "无结果")
    }

    private suspend fun runOnce(bitmap: Bitmap, engineLang: String): Result? {
        val (recognizer, engineName) = recognizerFor(engineLang)
        return try {
            val text = suspendCancellableCoroutine<Text?> { cont ->
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            } ?: return null
            val (cleaned, conf) = extract(text, engineLang)
            Result(cleaned, conf, engineName)
        } catch (_: Throwable) {
            null
        } finally {
            try { recognizer.close() } catch (_: Throwable) {}
        }
    }

    /** Vote score: confidence weighted by amount of real text found,
     *  plus a bonus when the script matches the requested language. */
    private fun score(r: Result, lang: String): Double {
        val letters = r.text.count { it.isLetterOrDigit() }
        if (letters == 0) return -1.0
        val conf = if (r.confidence > 0f) r.confidence.toDouble() else 0.5
        var s = conf * sqrt(letters.toDouble())
        val cjk = r.text.count { it in '一'..'鿿' || it in '぀'..'ヿ' }
        val latin = r.text.count { it in 'a'..'z' || it in 'A'..'Z' }
        when {
            lang.startsWith("zh") || lang.startsWith("ja") ->
                if (cjk > latin) s *= 1.25
            lang != "auto" -> if (latin > cjk) s *= 1.25
        }
        return s
    }

    /**
     * Position-sorted line extraction with confidence filtering.
     * Drops lines ML Kit itself is unsure about when they also look
     * like background noise (few letters, mostly symbols) -- those are
     * the garbage fragments video backgrounds produce. Real subtitle
     * lines (several letters) are kept even at modest confidence.
     */
    internal fun extract(result: Text, lang: String): Pair<String, Float> {
        val lines = mutableListOf<Triple<Int, Int, Pair<String, Float>>>()
        for (block in result.textBlocks) {
            for (line in block.lines) {
                val conf = line.confidence
                val raw = line.text.trim()
                if (raw.isEmpty()) continue
                val letters = raw.count { it.isLetterOrDigit() }
                if (letters == 0) continue
                // Noise filter: unsure + mostly symbols = background junk.
                if (conf in 0.01f..0.30f && letters * 2 < raw.length) continue
                val box = line.boundingBox
                lines.add(Triple(box?.top ?: 0, box?.left ?: 0, raw to conf))
            }
        }
        if (lines.isEmpty()) return "" to 0f
        // Reading order: group by vertical band, then left to right.
        lines.sortWith(compareBy({ it.first / 24 }, { it.second }))
        val cjk = lang.startsWith("zh") || lang.startsWith("ja")
        val joined = StringBuilder()
        var confSum = 0f
        var confCount = 0
        for ((_, _, pair) in lines) {
            val (raw, conf) = pair
            if (conf > 0f) { confSum += conf; confCount++ }
            if (joined.isNotEmpty()) {
                // Hyphenated line break in Latin text: join without space.
                if (joined.endsWith("-") && !cjk) joined.deleteCharAt(joined.length - 1)
                else if (!cjk) joined.append(' ')
            }
            joined.append(raw)
        }
        val avgConf = if (confCount > 0) confSum / confCount else 0f
        return cleanText(joined.toString(), lang) to avgConf
    }

    /** Light, safe cleanup: never invents words, only normalizes. */
    internal fun cleanText(raw: String, lang: String): String {
        var t = raw
        // Fullwidth ASCII -> halfwidth (common in CJK-model Latin output).
        t = buildString(t.length) {
            for (ch in t) append(
                when (ch) {
                    in '！'..'～' -> (ch.code - 0xFEE0).toChar()
                    '　' -> ' '
                    '“', '”' -> '"'
                    '‘', '’' -> '\''
                    else -> ch
                }
            )
        }
        // Stray vertical bars are almost always misread I/l in Latin text.
        if (!lang.startsWith("zh") && !lang.startsWith("ja")) {
            t = t.replace(Regex("(?<=[A-Za-z])\\|(?=[A-Za-z])"), "l")
                .replace(Regex("^\\|\\s+(?=[a-z])"), "I ")
        }
        // Collapse repeated spaces; drop space before punctuation (Latin).
        t = t.replace(Regex("\\s+"), " ").trim()
        if (!lang.startsWith("zh") && !lang.startsWith("ja")) {
            t = t.replace(Regex(" +([,.!?;:%])"), "$1")
        }
        // Trim leading/trailing symbol junk, keep real punctuation inside.
        t = t.trim { it in "|_~^`\\/<>{}[]*=+#@" }
        return t.trim()
    }

    /**
     * Upscale small images so glyphs reach a size ML Kit reads well
     * (subtitle crops are often only ~100px tall). Cap output width
     * to bound memory/time; already-large images pass through.
     */
    internal fun upscale(src: Bitmap): Bitmap {
        val targetW = 1600
        if (src.width >= targetW) return src
        val scale = min(2.5f, targetW.toFloat() / max(1, src.width))
        if (scale <= 1.05f) return src
        return try {
            Bitmap.createScaledBitmap(
                src,
                (src.width * scale).toInt().coerceAtLeast(1),
                (src.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } catch (_: Throwable) {
            src
        }
    }

    /**
     * Grayscale + contrast stretch + mild sharpen. Helps washed-out
     * photos and light-on-light subtitles. Voted against the plain
     * upscaled variant, so it can only win when it truly reads better.
     */
    internal fun enhance(src: Bitmap): Bitmap {
        val base = upscale(src)
        return try {
            val out = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            // Saturation 0 (grayscale) then contrast 1.35 around mid-gray.
            val gray = ColorMatrix().apply { setSaturation(0f) }
            val contrast = 1.35f
            val translate = (-0.5f * contrast + 0.5f) * 255f
            val cm = ColorMatrix(
                floatArrayOf(
                    contrast, 0f, 0f, 0f, translate,
                    0f, contrast, 0f, 0f, translate,
                    0f, 0f, contrast, 0f, translate,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            cm.preConcat(gray)
            paint.colorFilter = ColorMatrixColorFilter(cm)
            canvas.drawBitmap(base, 0f, 0f, paint)
            if (base !== src && base !== out) base.recycle()
            sharpen(out)
        } catch (_: Throwable) {
            base
        }
    }

    /** 3x3 sharpen convolution; skipped for very large bitmaps. */
    private fun sharpen(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3 || w.toLong() * h > 4_000_000L) return src
        return try {
            val pixels = IntArray(w * h)
            src.getPixels(pixels, 0, w, 0, 0, w, h)
            val out = pixels.copyOf()
            // Kernel: center 5, neighbours -1 (classic sharpen).
            for (y in 1 until h - 1) {
                var idx = y * w + 1
                for (x in 1 until w - 1) {
                    val c = pixels[idx]
                    val up = pixels[idx - w]
                    val down = pixels[idx + w]
                    val left = pixels[idx - 1]
                    val right = pixels[idx + 1]
                    var r = 5 * ((c shr 16) and 0xFF) -
                        ((up shr 16) and 0xFF) - ((down shr 16) and 0xFF) -
                        ((left shr 16) and 0xFF) - ((right shr 16) and 0xFF)
                    var g = 5 * ((c shr 8) and 0xFF) -
                        ((up shr 8) and 0xFF) - ((down shr 8) and 0xFF) -
                        ((left shr 8) and 0xFF) - ((right shr 8) and 0xFF)
                    var b = 5 * (c and 0xFF) - (up and 0xFF) - (down and 0xFF) -
                        (left and 0xFF) - (right and 0xFF)
                    r = r.coerceIn(0, 255); g = g.coerceIn(0, 255); b = b.coerceIn(0, 255)
                    out[idx] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
                    idx++
                }
            }
            val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            result.setPixels(out, 0, w, 0, 0, w, h)
            if (result !== src) src.recycle()
            result
        } catch (_: Throwable) {
            src
        }
    }

    /** Similarity 0..1 for multi-frame subtitle merging. */
    internal fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val sa = a.lowercase().filter { it.isLetterOrDigit() }.toSet()
        val sb = b.lowercase().filter { it.isLetterOrDigit() }.toSet()
        if (sa.isEmpty() || sb.isEmpty()) return 0.0
        val inter = sa.intersect(sb).size.toDouble()
        return inter / max(sa.size, sb.size)
    }
}
