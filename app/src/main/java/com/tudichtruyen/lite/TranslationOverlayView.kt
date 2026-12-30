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
 * Lớp hiển thị ô chữ tiếng Việt gọn trên các bong bóng thoại.
 * Tự nới khung ngang nhẹ để chữ tiếng Việt ít bị tràn và tự co cỡ chữ cho vừa khung.
 */
class TranslationOverlayView(context: Context) : View(context) {

    private val boxes = mutableListOf<TranslatedOverlayBox>()
    private val drawnRects = mutableListOf<Rect>()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(246, 255, 255, 255)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(48, 17, 24, 39)
        style = Paint.Style.STROKE
        strokeWidth = dpToPx(1f)
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(17, 24, 39)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private val tempRectF = RectF()
    private val cornerRadius = dpToPx(8f)
    private val paddingH = dpToPx(6f)
    private val paddingV = dpToPx(4f)
    private val minTextPx = spToPx(9.5f)
    private val maxTextPx = spToPx(18f)
    private val edgeMarginPx = dpToPx(4f).toInt()

    fun setBoxes(newBoxes: List<TranslatedOverlayBox>) {
        boxes.clear()
        boxes.addAll(newBoxes)
        drawnRects.clear()
        for (item in newBoxes) {
            drawnRects.add(computeExpandedRect(item.rect, width, height))
        }
        invalidate()
    }

    fun clearBoxes() {
        if (boxes.isNotEmpty() || drawnRects.isNotEmpty()) {
            boxes.clear()
            drawnRects.clear()
            invalidate()
        }
    }

    fun getDrawnRectsSnapshot(): List<Rect> = drawnRects.map { Rect(it) }

    private fun computeExpandedRect(orig: Rect, viewW: Int, viewH: Int): Rect {
        val maxW = if (viewW > 0) viewW else orig.right + 16
        val maxH = if (viewH > 0) viewH else orig.bottom + 16

        // Tự nới khung ngang nhẹ (~14% mỗi bên, giới hạn 18dp) để câu tiếng Việt ít bị tràn
        val expandX = min(
            dpToPx(18f).toInt(),
            (orig.width() * 0.14f).toInt().coerceAtLeast(dpToPx(6f).toInt())
        )
        val expandY = dpToPx(4f).toInt()

        val left = (orig.left - expandX).coerceAtLeast(edgeMarginPx)
        val right = (orig.right + expandX).coerceAtMost(max(edgeMarginPx + 24, maxW - edgeMarginPx))
        val top = (orig.top - expandY).coerceAtLeast(edgeMarginPx)
        val bottom = (orig.bottom + expandY).coerceAtMost(max(edgeMarginPx + 20, maxH - edgeMarginPx))

        return Rect(left, top, right, bottom)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (boxes.isEmpty()) return

        for (box in boxes) {
            val expanded = computeExpandedRect(box.rect, width, height)
            val availW = (expanded.width() - paddingH * 2f).toInt().coerceAtLeast(24)
            val availH = (expanded.height() - paddingV * 2f).toInt().coerceAtLeast(18)

            val fittedLayout = buildFittedLayout(box.translatedText, availW, availH)

            val neededH = fittedLayout.height + paddingV * 2f
            val finalRect = if (neededH > expanded.height()) {
                val extra = ((neededH - expanded.height()) / 2f).toInt() + dpToPx(2f).toInt()
                Rect(
                    expanded.left,
                    (expanded.top - extra).coerceAtLeast(edgeMarginPx),
                    expanded.right,
                    (expanded.bottom + extra).coerceAtMost(max(edgeMarginPx + 20, height - edgeMarginPx))
                )
            } else {
                expanded
            }

            tempRectF.set(finalRect)
            canvas.drawRoundRect(tempRectF, cornerRadius, cornerRadius, bgPaint)
            canvas.drawRoundRect(tempRectF, cornerRadius, cornerRadius, borderPaint)

            val drawX = finalRect.left + paddingH
            val drawY = finalRect.top + (finalRect.height() - fittedLayout.height) / 2f

            canvas.save()
            canvas.translate(drawX, drawY.coerceAtLeast(finalRect.top + paddingV))
            fittedLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildFittedLayout(text: String, maxWidth: Int, maxHeight: Int): StaticLayout {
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
        return makeLayout(text, maxWidth, bestSize)
    }

    private fun makeLayout(text: String, width: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.05f)
            .setIncludePad(false)
            .build()
    }

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
}
