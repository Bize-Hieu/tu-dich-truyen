package com.tudichtruyen.lite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import kotlin.math.max
import kotlin.math.min

data class TranslatedOverlayBox(
    val rect: Rect,
    val translatedText: String
)

/**
 * Lớp hiển thị ô chữ tiếng Việt nền trắng đặc 100% che kín chữ tiếng Anh bên dưới.
 * Tự nới khung ngang/dọc, tự co cỡ chữ và xuất đúng danh sách khung thực tế đã vẽ.
 */
class TranslationOverlayView(context: Context) : View(context) {

    private data class RenderBox(
        val rect: Rect,
        val layout: StaticLayout,
        val textSizePx: Float
    )

    private val boxes = mutableListOf<TranslatedOverlayBox>()
    private val renderBoxes = mutableListOf<RenderBox>()
    private val drawnRects = mutableListOf<Rect>()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        alpha = 255
        isDither = false
        xfermode = null
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 30, 41, 59)
        style = Paint.Style.STROKE
        strokeWidth = dpToPx(1.2f)
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        alpha = 255
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val tempRectF = RectF()
    private val cornerRadius = dpToPx(5f)
    private val paddingH = dpToPx(7f)
    private val paddingV = dpToPx(5f)
    private val minTextPx = spToPx(9.5f)
    private val maxTextPx = spToPx(17.5f)
    private val edgeMarginPx = dpToPx(4f).toInt()

    init {
        alpha = 1.0f
    }

    fun setBoxes(newBoxes: List<TranslatedOverlayBox>) {
        boxes.clear()
        boxes.addAll(newBoxes)
        rebuildRenderBoxes()
        invalidate()
    }

    fun clearBoxes() {
        if (boxes.isNotEmpty() || renderBoxes.isNotEmpty() || drawnRects.isNotEmpty()) {
            boxes.clear()
            renderBoxes.clear()
            drawnRects.clear()
            invalidate()
        }
    }

    fun getDrawnRectsSnapshot(): List<Rect> = drawnRects.map { Rect(it) }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (boxes.isNotEmpty() && (w != oldw || h != oldh)) {
            rebuildRenderBoxes()
        }
    }

    private fun rebuildRenderBoxes() {
        renderBoxes.clear()
        drawnRects.clear()
        if (boxes.isEmpty()) return

        val viewW = if (width > 0) width else resources.displayMetrics.widthPixels
        val viewH = if (height > 0) height else resources.displayMetrics.heightPixels

        for (box in boxes) {
            if (box.translatedText.isBlank()) continue

            val expanded = computeExpandedRect(box.rect, viewW, viewH)
            val availW = (expanded.width() - paddingH * 2f).toInt().coerceAtLeast(24)
            val availH = (expanded.height() - paddingV * 2f).toInt().coerceAtLeast(18)

            val (fittedLayout, chosenSize) = buildFittedLayout(box.translatedText, availW, availH)

            val neededH = fittedLayout.height + paddingV * 2f
            val finalRect = if (neededH > expanded.height()) {
                val extra = ((neededH - expanded.height()) / 2f).toInt() + dpToPx(3f).toInt()
                Rect(
                    expanded.left,
                    (expanded.top - extra).coerceAtLeast(edgeMarginPx),
                    expanded.right,
                    (expanded.bottom + extra).coerceAtMost(max(edgeMarginPx + 20, viewH - edgeMarginPx))
                )
            } else {
                expanded
            }

            renderBoxes.add(RenderBox(finalRect, fittedLayout, chosenSize))
            drawnRects.add(Rect(finalRect))
        }
    }

    private fun computeExpandedRect(orig: Rect, viewW: Int, viewH: Int): Rect {
        val maxW = max(edgeMarginPx + 24, viewW - edgeMarginPx)
        val maxH = max(edgeMarginPx + 20, viewH - edgeMarginPx)

        // Nới khung ngang/dọc để che kín viền chữ tiếng Anh gốc
        val expandX = min(
            dpToPx(20f).toInt(),
            (orig.width() * 0.16f).toInt().coerceAtLeast(dpToPx(8f).toInt())
        )
        val expandY = dpToPx(7f).toInt()

        val left = (orig.left - expandX).coerceAtLeast(edgeMarginPx)
        val right = (orig.right + expandX).coerceAtMost(maxW).coerceAtLeast(left + 24)
        val top = (orig.top - expandY).coerceAtLeast(edgeMarginPx)
        val bottom = (orig.bottom + expandY).coerceAtMost(maxH).coerceAtLeast(top + 20)

        return Rect(left, top, right, bottom)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (boxes.isEmpty()) return
        if (renderBoxes.isEmpty()) {
            rebuildRenderBoxes()
        }

        for (item in renderBoxes) {
            tempRectF.set(item.rect)
            canvas.drawRoundRect(tempRectF, cornerRadius, cornerRadius, bgPaint)
            canvas.drawRoundRect(tempRectF, cornerRadius, cornerRadius, borderPaint)

            textPaint.textSize = item.textSizePx
            val drawX = item.rect.left + paddingH
            val drawY = item.rect.top + (item.rect.height() - item.layout.height) / 2f

            canvas.save()
            canvas.clipRect(item.rect)
            canvas.translate(drawX, drawY.coerceAtLeast(item.rect.top + paddingV))
            item.layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildFittedLayout(text: String, maxWidth: Int, maxHeight: Int): Pair<StaticLayout, Float> {
        var low = minTextPx
        var high = maxTextPx
        var bestSize = minTextPx

        repeat(7) {
            val mid = (low + high) * 0.5f
            val layout = makeLayout(text, maxWidth, mid)
            if (layout.height <= maxHeight) {
                bestSize = mid
                low = mid
            } else {
                high = mid
            }
        }
        return Pair(makeLayout(text, maxWidth, bestSize), bestSize)
    }

    private fun makeLayout(text: String, width: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.08f)
            .setIncludePad(false)
            .build()
    }

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
}
