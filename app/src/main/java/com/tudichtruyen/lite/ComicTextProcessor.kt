package com.tudichtruyen.lite

import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class MergedBubble(
    val rect: Rect,
    val sourceText: String
)

/**
 * Xử lý văn bản OCR cho bong bóng thoại truyện tranh:
 * - Lọc bỏ vùng thanh trạng thái / thanh điều hướng / thanh nút nổi / số trang.
 * - Gộp dòng & gộp các khối nằm sát trong cùng một bong bóng thoại (có giới hạn chống dính chùm).
 * - Hạ chữ IN HOA về câu tự nhiên để ML Kit dịch tiếng Việt mượt hơn.
 * - Chống tự đọc lại chữ tiếng Việt đã vẽ (kiểm tra dấu & vùng cũ).
 */
object ComicTextProcessor {

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val LATIN_LETTER_REGEX = Regex("[A-Za-z]")
    private val HYPHEN_JOIN_REGEX = Regex("([A-Za-z])-\\s+([A-Za-z])")
    private val STANDALONE_PIPE_REGEX = Regex("(^|\\s)\\|(\\s|$)")
    private val WORD_PIPE_REGEX = Regex("([A-Za-z])\\|([A-Za-z])")
    private val URL_REGEX = Regex("^(https?://|www\\.).+", RegexOption.IGNORE_CASE)
    private val PAGINATION_REGEX = Regex(
        "^[^A-Za-z]*(?:(?:page|pg\\.?|trang|ch\\.?|chap(?:ter)?)\\s*)?\\d+\\s*(?:of|/|out\\s+of|trên)\\s*\\d+[^A-Za-z]*$",
        RegexOption.IGNORE_CASE
    )
    private val VIETNAMESE_DIACRITIC_REGEX = Regex(
        "[àáạảãâầấậẩẫăằắặẳẵèéẹẻẽêềếệểễìíịỉĩòóọỏõôồốộổỗơờớợởỡùúụủũưừứựửữỳýỵỷỹđĐ]"
    )

    private val KEEP_UPPER_WORDS = setOf(
        "I", "OK", "TV", "HP", "MP", "ID", "UI", "AI", "PC", "VR",
        "CEO", "VIP", "DNA", "USA", "FBI", "CIA", "FAQ", "DIY", "ATM"
    )

    private val PRONOUN_I_FIXES = listOf(
        Regex("\\bi\\b") to "I",
        Regex("\\bi'm\\b") to "I'm",
        Regex("\\bi'll\\b") to "I'll",
        Regex("\\bi've\\b") to "I've",
        Regex("\\bi'd\\b") to "I'd",
        Regex("\\bi’m\\b") to "I'm",
        Regex("\\bi’ll\\b") to "I'll",
        Regex("\\bi’ve\\b") to "I've",
        Regex("\\bi’d\\b") to "I'd"
    )

    private data class RawBlock(
        val rect: Rect,
        val text: String,
        val avgLineHeight: Float
    )

    fun extractBubbles(
        visionText: Text,
        scaleX: Float,
        scaleY: Float,
        screenWidth: Int,
        screenHeight: Int,
        ignoreBars: Boolean,
        topBarPx: Int,
        bottomBarPx: Int,
        controlBarRect: Rect?,
        excludeRects: List<Rect>
    ): List<MergedBubble> {
        val rawBlocks = mutableListOf<RawBlock>()

        for (block in visionText.textBlocks) {
            val box = block.boundingBox ?: continue
            val screenRect = Rect(
                (box.left * scaleX).toInt().coerceIn(0, screenWidth),
                (box.top * scaleY).toInt().coerceIn(0, screenHeight),
                (box.right * scaleX).toInt().coerceIn(0, screenWidth),
                (box.bottom * scaleY).toInt().coerceIn(0, screenHeight)
            )
            if (screenRect.width() < 16 || screenRect.height() < 12) continue

            if (ignoreBars) {
                val centerY = screenRect.centerY()
                if (centerY < topBarPx || centerY > screenHeight - bottomBarPx) continue
            }

            // Chỉ bỏ qua khi ô thoại bị thanh nút nổi che phần lớn (>75%), tránh mất thoại mép phải
            if (controlBarRect != null && Rect.intersects(screenRect, controlBarRect)) {
                val overlap = intersectionArea(screenRect, controlBarRect)
                val area = max(1, screenRect.width() * screenRect.height())
                if (overlap.toFloat() / area > 0.75f) continue
            }

            if (isHeavilyOverlappingAny(screenRect, excludeRects, 0.55f)) {
                continue
            }

            val joinedLines = joinBlockLines(block)
            if (!isUsefulEnglishText(joinedLines)) continue

            val lineHeights = block.lines.mapNotNull { it.boundingBox?.height() }.filter { it > 0 }
            val avgH = if (lineHeights.isNotEmpty()) {
                lineHeights.average().toFloat() * scaleY
            } else {
                screenRect.height().toFloat()
            }

            rawBlocks.add(RawBlock(screenRect, joinedLines, avgH))
        }

        if (rawBlocks.isEmpty()) return emptyList()

        val sorted = rawBlocks.sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
        val merged = mutableListOf<RawBlock>()

        for (candidate in sorted) {
            var didMerge = false
            for (i in merged.indices) {
                val existing = merged[i]
                if (shouldMerge(existing, candidate, screenHeight)) {
                    val unionRect = Rect(existing.rect).apply { union(candidate.rect) }
                    val combinedText = cleanSpaces("${existing.text} ${candidate.text}")
                    val combinedAvgH = (existing.avgLineHeight + candidate.avgLineHeight) * 0.5f
                    merged[i] = RawBlock(unionRect, combinedText, combinedAvgH)
                    didMerge = true
                    break
                }
            }
            if (!didMerge) {
                merged.add(candidate)
            }
        }

        return merged.mapNotNull { block ->
            val normalized = normalizeComicText(block.text)
            if (isUsefulEnglishText(normalized)) {
                MergedBubble(block.rect, normalized)
            } else {
                null
            }
        }
    }

    private fun joinBlockLines(block: Text.TextBlock): String {
        val lines = block.lines.map { it.text.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return block.text.trim()

        val sb = StringBuilder()
        for (i in lines.indices) {
            val line = lines[i]
            if (sb.isEmpty()) {
                sb.append(line)
            } else if (sb.endsWith("-") && line.firstOrNull()?.isLetter() == true) {
                sb.deleteCharAt(sb.length - 1)
                sb.append(line)
            } else {
                sb.append(' ').append(line)
            }
        }
        return cleanSpaces(sb.toString())
    }

    private fun shouldMerge(a: RawBlock, b: RawBlock, screenHeight: Int): Boolean {
        val r1 = a.rect
        val r2 = b.rect

        val verticalGap = max(0, max(r1.top, r2.top) - min(r1.bottom, r2.bottom))
        val refHeight = max(a.avgLineHeight, b.avgLineHeight).coerceAtLeast(18f)
        if (verticalGap > refHeight * 0.65f) return false

        val unionHeight = max(r1.bottom, r2.bottom) - min(r1.top, r2.top)
        if (unionHeight > (screenHeight * 0.48f).toInt()) return false
        if (unionHeight > (screenHeight * 0.36f).toInt() && verticalGap > refHeight * 0.25f) {
            return false
        }

        val horizOverlap = min(r1.right, r2.right) - max(r1.left, r2.left)
        val minWidth = min(r1.width(), r2.width()).coerceAtLeast(1)
        val overlapRatio = horizOverlap.toFloat() / minWidth.toFloat()
        val centerDiff = abs(r1.centerX() - r2.centerX())

        val maxWidth = max(r1.width(), r2.width())
        val unionWidth = max(r1.right, r2.right) - min(r1.left, r2.left)
        if (unionWidth > maxWidth * 1.50f) return false

        return overlapRatio >= 0.45f || centerDiff <= minWidth * 0.30f
    }

    fun normalizeComicText(raw: String): String {
        var text = raw.replace('\n', ' ').replace('\r', ' ')
        text = text.replace(HYPHEN_JOIN_REGEX, "$1$2")
        text = text.replace(STANDALONE_PIPE_REGEX, "$1I$2")
        text = text.replace(WORD_PIPE_REGEX, "$1I$2")
        text = cleanSpaces(text)

        return normalizeAllCaps(text)
    }

    private fun normalizeAllCaps(input: String): String {
        var letters = 0
        var uppers = 0
        for (ch in input) {
            if (ch.isLetter()) {
                letters++
                if (ch.isUpperCase()) uppers++
            }
        }
        if (letters < 3 || uppers.toFloat() / letters.toFloat() < 0.72f) {
            return input
        }

        val lower = input.lowercase(Locale.US)
        val chars = lower.toCharArray()
        var capitalizeNext = true
        for (i in chars.indices) {
            val c = chars[i]
            if (capitalizeNext && c.isLetter()) {
                chars[i] = c.uppercaseChar()
                capitalizeNext = false
            } else if (c == '.' || c == '!' || c == '?' || c == '…') {
                capitalizeNext = true
            }
        }

        var result = String(chars)

        for ((pattern, replacement) in PRONOUN_I_FIXES) {
            result = result.replace(pattern, replacement)
        }

        val tokens = result.split(" ").map { token ->
            val clean = token.trim('.', ',', '!', '?', ';', ':', '"', '\'', '(', ')', '…')
            val upperClean = clean.uppercase(Locale.US)
            if (upperClean in KEEP_UPPER_WORDS && clean.isNotEmpty()) {
                token.replace(clean, upperClean)
            } else {
                token
            }
        }
        return tokens.joinToString(" ")
    }

    private fun isUsefulEnglishText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 2) return false
        if (URL_REGEX.matches(trimmed)) return false
        if (PAGINATION_REGEX.matches(trimmed)) return false

        val viMatches = VIETNAMESE_DIACRITIC_REGEX.findAll(trimmed).count()
        if (viMatches >= 2) return false

        val latinCount = LATIN_LETTER_REGEX.findAll(trimmed).count()
        if (latinCount < 2) return false

        val digitCount = trimmed.count { it.isDigit() }
        if (digitCount > latinCount) return false

        return true
    }

    private fun cleanSpaces(s: String): String =
        s.replace(WHITESPACE_REGEX, " ").trim()

    private fun intersectionArea(a: Rect, b: Rect): Int {
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        return if (right > left && bottom > top) (right - left) * (bottom - top) else 0
    }

    private fun isHeavilyOverlappingAny(
        target: Rect,
        rects: List<Rect>,
        threshold: Float
    ): Boolean {
        if (rects.isEmpty()) return false
        val area = max(1, target.width() * target.height())
        for (existing in rects) {
            if (Rect.intersects(target, existing)) {
                val overlap = intersectionArea(target, existing)
                if (overlap.toFloat() / area >= threshold) return true
            }
        }
        return false
    }
}
