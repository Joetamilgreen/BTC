package com.btcticker.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight native Canvas 1-minute candlestick chart.
 * Strictly pre-allocates all Paint, RectF, PathEffect, and axis label values
 * so [onDraw] performs ZERO heap allocations on Android 9 Smart TVs.
 */
class CandleChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val priceFmt = DecimalFormat("#,##0", DecimalFormatSymbols(Locale.US))

    private var candles: List<Candle> = emptyList()
    private var livePrice: Double = 0.0
    private var hasLivePrice: Boolean = false
    private var bgStyle: ChartBgStyle = ChartBgStyle.TRANSPARENT
    private var chartSize: ChartSize = ChartSize.MEDIUM
    private var widgetScale: Float = 1.0f

    // Pre-cached plot metrics computed in updateData() / configure() — zero alloc in onDraw()
    private var cachedMinLow: Double = 0.0
    private var cachedMaxHigh: Double = 1.0
    private var cachedSpan: Double = 1.0
    private var cachedHighLabel: String = ""
    private var cachedLowLabel: String = ""
    private var cachedLabelReservePx: Float = 0f
    private var cachedBgRadiusPx: Float = 0f
    private var cachedPadLeftPx: Float = 0f
    private var cachedPadTopPx: Float = 0f
    private var cachedPadBottomPx: Float = 0f
    private var cachedLabelMarginRightPx: Float = 0f
    private var cachedMinBodyHPx: Float = 1.5f
    private var cachedMaxBodyHalfPx: Float = 5.5f
    private var cachedMinBodyHalfPx: Float = 1.5f
    private var cachedHighBaselineOffsetPx: Float = 0f
    private var cachedLowBaselineOffsetPx: Float = 0f

    // Pre-allocated drawing objects (NEVER allocated in onDraw)
    private val bgRect = RectF()
    private val bodyRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bgStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x33FFFFFF
    }

    // Dual-pass dark outline paints for high-contrast readability on transparent video overlays.
    private val outlineWickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xD9000000.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val outlineBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xD9000000.toInt()
        strokeJoin = Paint.Join.ROUND
    }
    private val bullPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_BULL
        style = Paint.Style.FILL
    }
    private val bearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_BEAR
        style = Paint.Style.FILL
    }
    private val bullWickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_BULL
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val bearWickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_BEAR
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val priceLineOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xCC000000.toInt()
    }
    private val priceLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xB3FFFFFF.toInt()
    }

    private val labelOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xE6000000.toInt()
        textAlign = Paint.Align.RIGHT
        isFakeBoldText = true
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        textAlign = Paint.Align.RIGHT
        isFakeBoldText = true
    }

    init {
        updateStrokeMetrics()
    }

    fun configure(size: ChartSize, style: ChartBgStyle, scaleFactor: Float) {
        val sizeChanged = chartSize != size || widgetScale != scaleFactor
        chartSize = size
        bgStyle = style
        widgetScale = scaleFactor
        bgPaint.color = Color.argb(bgStyle.alphaByte, 0x0E, 0x0E, 0x12)
        updateStrokeMetrics()
        recomputeAxisCache()
        if (sizeChanged) {
            requestLayout()
        }
        invalidate()
    }

    fun updateData(newCandles: List<Candle>, currentPrice: Double?) {
        candles = if (newCandles.size > MAX_VISIBLE_CANDLES) {
            newCandles.subList(newCandles.size - MAX_VISIBLE_CANDLES, newCandles.size)
        } else {
            newCandles
        }
        if (currentPrice != null && currentPrice.isFinite() && currentPrice > 0.0) {
            livePrice = currentPrice
            hasLivePrice = true
        } else {
            hasLivePrice = false
        }
        recomputeAxisCache()
        invalidate()
    }

    private fun updateStrokeMetrics() {
        val wickW = (1.3f * density * widgetScale).coerceAtLeast(1.2f)
        val outlineExtra = (1.8f * density).coerceAtLeast(1.5f)
        bullWickPaint.strokeWidth = wickW
        bearWickPaint.strokeWidth = wickW
        outlineWickPaint.strokeWidth = wickW + outlineExtra
        outlineBodyPaint.strokeWidth = outlineExtra

        val dashLen = 3.5f * density * widgetScale
        val gapLen = 3.0f * density * widgetScale
        val dash = DashPathEffect(floatArrayOf(dashLen, gapLen), 0f)
        priceLinePaint.strokeWidth = (1.0f * density * widgetScale).coerceAtLeast(1f)
        priceLinePaint.pathEffect = dash
        priceLineOutlinePaint.strokeWidth = priceLinePaint.strokeWidth + outlineExtra
        priceLineOutlinePaint.pathEffect = dash

        val textPx = (8.5f * density * widgetScale).coerceAtLeast(8f * density)
        labelPaint.textSize = textPx
        labelOutlinePaint.textSize = textPx
        labelOutlinePaint.strokeWidth = (2.2f * density).coerceAtLeast(2f)

        val fm = labelPaint.fontMetrics
        cachedHighBaselineOffsetPx = -fm.ascent * 0.85f
        cachedLowBaselineOffsetPx = -fm.descent * 0.5f

        cachedBgRadiusPx = 8f * density * widgetScale
        cachedPadLeftPx = 4f * density * widgetScale
        cachedPadTopPx = 5f * density * widgetScale
        cachedPadBottomPx = 5f * density * widgetScale
        cachedLabelMarginRightPx = 3f * density * widgetScale
        cachedMinBodyHPx = (1.5f * density).coerceAtLeast(1.5f)
        cachedMinBodyHalfPx = 1.5f * density
        cachedMaxBodyHalfPx = 5.5f * density * widgetScale
    }

    private fun recomputeAxisCache() {
        val count = candles.size
        if (count == 0) {
            cachedHighLabel = ""
            cachedLowLabel = ""
            cachedLabelReservePx = 0f
            return
        }
        var minLow = candles[0].low
        var maxHigh = candles[0].high
        for (i in 1 until count) {
            val c = candles[i]
            if (c.low < minLow) minLow = c.low
            if (c.high > maxHigh) maxHigh = c.high
        }
        val activePrice = if (hasLivePrice) livePrice else candles[count - 1].close
        if (activePrice < minLow) minLow = activePrice
        if (activePrice > maxHigh) maxHigh = activePrice

        val rawSpan = maxHigh - minLow
        cachedMinLow = minLow
        cachedMaxHigh = maxHigh
        cachedSpan = if (rawSpan <= 1e-6) max(activePrice * 0.001, 1.0) else rawSpan
        cachedHighLabel = priceFmt.format(maxHigh)
        cachedLowLabel = priceFmt.format(minLow)
        val highW = labelPaint.measureText(cachedHighLabel)
        val lowW = labelPaint.measureText(cachedLowLabel)
        cachedLabelReservePx = max(highW, lowW) + (6f * density * widgetScale)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = (chartSize.widthDp * density * widgetScale).roundToInt()
        val desiredH = (chartSize.heightDp * density * widgetScale).roundToInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Background card (only when semi-dark or solid-dark is enabled).
        if (bgStyle.alphaByte > 0) {
            bgRect.set(0f, 0f, w, h)
            canvas.drawRoundRect(bgRect, cachedBgRadiusPx, cachedBgRadiusPx, bgPaint)
            canvas.drawRoundRect(bgRect, cachedBgRadiusPx, cachedBgRadiusPx, bgStrokePaint)
        }

        val visible = candles
        val count = visible.size
        if (count == 0) return

        val plotLeft = cachedPadLeftPx
        val plotRight = (w - cachedLabelReservePx - cachedLabelMarginRightPx).coerceAtLeast(plotLeft + 20f)
        val plotTop = cachedPadTopPx
        val plotBottom = (h - cachedPadBottomPx).coerceAtLeast(plotTop + 10f)
        val plotHeight = plotBottom - plotTop
        val plotWidth = plotRight - plotLeft

        val minLow = cachedMinLow
        val invSpan = 1.0 / cachedSpan
        val activePrice = if (hasLivePrice) livePrice else visible[count - 1].close

        val slotCount = if (count > MIN_SLOT_COUNT) count else MIN_SLOT_COUNT
        val stepX = plotWidth / slotCount.toFloat()
        var bodyHalf = stepX * 0.34f
        if (bodyHalf < cachedMinBodyHalfPx) bodyHalf = cachedMinBodyHalfPx
        if (bodyHalf > cachedMaxBodyHalfPx) bodyHalf = cachedMaxBodyHalfPx
        val startOffsetSlots = slotCount - count

        // Live price dashed horizontal line (inline math, zero allocations).
        var liveNorm = ((activePrice - minLow) * invSpan).toFloat()
        if (liveNorm < 0f) liveNorm = 0f else if (liveNorm > 1f) liveNorm = 1f
        val liveY = plotBottom - (liveNorm * plotHeight)
        canvas.drawLine(plotLeft, liveY, plotRight, liveY, priceLineOutlinePaint)
        canvas.drawLine(plotLeft, liveY, plotRight, liveY, priceLinePaint)

        for (i in 0 until count) {
            val c = visible[i]
            val cx = plotLeft + ((startOffsetSlots + i + 0.5f) * stepX)

            var normHigh = ((c.high - minLow) * invSpan).toFloat()
            if (normHigh < 0f) normHigh = 0f else if (normHigh > 1f) normHigh = 1f
            var normLow = ((c.low - minLow) * invSpan).toFloat()
            if (normLow < 0f) normLow = 0f else if (normLow > 1f) normLow = 1f
            var normOpen = ((c.open - minLow) * invSpan).toFloat()
            if (normOpen < 0f) normOpen = 0f else if (normOpen > 1f) normOpen = 1f
            var normClose = ((c.close - minLow) * invSpan).toFloat()
            if (normClose < 0f) normClose = 0f else if (normClose > 1f) normClose = 1f

            val yHigh = plotBottom - (normHigh * plotHeight)
            val yLow = plotBottom - (normLow * plotHeight)
            val yOpen = plotBottom - (normOpen * plotHeight)
            val yClose = plotBottom - (normClose * plotHeight)

            val isBull = c.close >= c.open
            val topY = min(yOpen, yClose)
            val rawBottomY = max(yOpen, yClose)
            val bottomY = if (rawBottomY - topY < cachedMinBodyHPx) topY + cachedMinBodyHPx else rawBottomY

            // Wick: dark outline pass then crisp colored wick.
            canvas.drawLine(cx, yHigh, cx, yLow, outlineWickPaint)
            canvas.drawLine(cx, yHigh, cx, yLow, if (isBull) bullWickPaint else bearWickPaint)

            // Body: dark outline pass then crisp colored candle body.
            bodyRect.set(cx - bodyHalf, topY, cx + bodyHalf, bottomY)
            canvas.drawRect(bodyRect, outlineBodyPaint)
            canvas.drawRect(bodyRect, if (isBull) bullPaint else bearPaint)
        }

        // Pre-formatted high / low labels on the right edge with dark stroke outline.
        val labelX = w - cachedLabelMarginRightPx
        val highY = plotTop + cachedHighBaselineOffsetPx
        val lowY = plotBottom + cachedLowBaselineOffsetPx
        canvas.drawText(cachedHighLabel, labelX, highY, labelOutlinePaint)
        canvas.drawText(cachedHighLabel, labelX, highY, labelPaint)
        canvas.drawText(cachedLowLabel, labelX, lowY, labelOutlinePaint)
        canvas.drawText(cachedLowLabel, labelX, lowY, labelPaint)
    }

    companion object {
        private const val MAX_VISIBLE_CANDLES = 28
        private const val MIN_SLOT_COUNT = 25
        private const val COLOR_BULL = 0xFF00E676.toInt()
        private const val COLOR_BEAR = 0xFFFF5252.toInt()
    }
}
