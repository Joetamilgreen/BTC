package com.btcticker.tv

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Zero-jank WindowManager overlay controller for Android 9+ Smart TVs.
 * - Single 500ms coalescer loop on Dispatchers.Main checking a dirty flag (max 2 renders/sec).
 * - Strict view reuse: binds TextView refs once per Settings change.
 * - NEVER calls WindowManager.updateViewLayout() or rebuilds views on price ticks.
 * - No ValueAnimator flash transitions inside the overlay window.
 */
class OverlayController(
    private val context: Context,
    private val mainScope: CoroutineScope
) {
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val density = context.resources.displayMetrics.density
    private val btcPriceFormat = DecimalFormat("$#,##0", DecimalFormatSymbols(Locale.US))
    private val optPriceWholeFormat = DecimalFormat("$#,##0.0", DecimalFormatSymbols(Locale.US))
    private val optPriceSmallFormat = DecimalFormat("$0.00", DecimalFormatSymbols(Locale.US))
    private val pctFormat = DecimalFormat("0.00", DecimalFormatSymbols(Locale.US))

    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var overlayRoot: LinearLayout? = null
    private var ivBitcoin: ImageView? = null
    private var priceColumn: LinearLayout? = null
    private var tvPair: TextView? = null
    private var tvPrice: TextView? = null
    private var tvChange: TextView? = null
    private var candleChart: CandleChartView? = null
    private var optionsContainer: LinearLayout? = null

    // Pre-allocated badge drawables (rebuilt ONLY on scale/settings change, never on ticks).
    private var posBadgeBg: GradientDrawable? = null
    private var negBadgeBg: GradientDrawable? = null
    private var neutralBadgeBg: GradientDrawable? = null

    // Pre-allocated option row TextView references for strict view reuse.
    private class OptionRowRefs(
        val tvSymbol: TextView,
        val tvBuyingRate: TextView,
        val tvDiff: TextView,
        var lastSymbol: String = "",
        var lastRate: String = "",
        var lastDiff: String = "",
        var lastDiffColor: Int = COLOR_NEUTRAL_FG
    )

    private val optionRowRefs = mutableListOf<OptionRowRefs>()
    private var lastBtcPriceText: String = ""
    private var lastChangeText: String = ""
    private var lastChangeTone: Int = TONE_UNKNOWN

    private var renderLoopJob: Job? = null
    private var burnInJob: Job? = null

    private var currentShiftX = 0
    private var currentShiftY = 0
    private var currentSettings = TickerSettings()
    private var currentOptionCount: Int = -1
    private var currentOptionScale: Float = -1f

    fun attach(settings: TickerSettings): Boolean {
        currentSettings = settings
        if (!TickerPrefs.canDrawOverlays(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW permission missing; cannot attach overlay")
            TickerRuntimeState.publishMarketSnapshot { it.copy(isOverlayVisible = false) }
            return false
        }

        if (rootView != null) {
            applySettings(settings)
            return true
        }

        val view = LayoutInflater.from(context).inflate(R.layout.overlay_ticker, null)
        overlayRoot = view.findViewById<LinearLayout>(R.id.overlayRoot).apply {
            layoutTransition = null
        }
        ivBitcoin = view.findViewById(R.id.ivBitcoin)
        priceColumn = view.findViewById(R.id.priceColumn)
        tvPair = view.findViewById(R.id.tvPair)
        tvPrice = view.findViewById(R.id.tvPrice)
        tvChange = view.findViewById(R.id.tvChange)
        candleChart = view.findViewById(R.id.candleChart)
        optionsContainer = view.findViewById<LinearLayout>(R.id.optionsContainer).apply {
            layoutTransition = null
        }

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }

        val baseMargin = dpToPx(BASE_SAFE_MARGIN_DP)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            buildWindowFlags(settings.keepScreenOn),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = settings.corner.gravity
            x = baseMargin
            y = baseMargin
            windowAnimations = 0
        }

        rootView = view
        layoutParams = params
        applyAppearance(settings)

        return try {
            windowManager.addView(view, params)
            TickerRuntimeState.publishMarketSnapshot { it.copy(isOverlayVisible = true) }
            startRenderCoalescerLoop()
            startBurnInProtection()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay view", e)
            rootView = null
            layoutParams = null
            TickerRuntimeState.publishMarketSnapshot { it.copy(isOverlayVisible = false) }
            false
        }
    }

    /**
     * Called ONLY when user settings change (never on price ticks).
     */
    fun applySettings(settings: TickerSettings) {
        currentSettings = settings
        val view = rootView ?: return
        val params = layoutParams ?: return

        applyAppearance(settings)
        params.gravity = settings.corner.gravity
        params.flags = buildWindowFlags(settings.keepScreenOn)
        if (!settings.burnInProtection) {
            currentShiftX = 0
            currentShiftY = 0
        }
        val baseMargin = dpToPx(BASE_SAFE_MARGIN_DP)
        params.x = (baseMargin + currentShiftX).coerceAtLeast(0)
        params.y = (baseMargin + currentShiftY).coerceAtLeast(0)

        if (view.isAttachedToWindow) {
            runCatching { windowManager.updateViewLayout(view, params) }
                .onFailure { Log.w(TAG, "updateViewLayout failed", it) }
        }
    }

    /**
     * Single lightweight main-thread UI coalescer loop.
     * Checks the dirty boolean flag at 500ms (max 2 UI updates/sec for REALTIME)
     * and applies strictly in-place text/color/chart updates.
     */
    private fun startRenderCoalescerLoop() {
        renderLoopJob?.cancel()
        renderLoopJob = mainScope.launch {
            while (isActive) {
                val snapshot = TickerRuntimeState.consumeOverlaySnapshotIfDirty()
                if (snapshot != null) {
                    renderTickInPlace(snapshot)
                }
                delay(currentSettings.speed.intervalMs.coerceAtLeast(500L))
            }
        }
    }

    private fun renderTickInPlace(status: TickerStatus) {
        val tick = status.latestTick
        val priceView = tvPrice
        val changeView = tvChange

        if (tick != null && priceView != null && changeView != null) {
            val formattedPrice = btcPriceFormat.format(tick.priceUsd)
            if (formattedPrice != lastBtcPriceText) {
                lastBtcPriceText = formattedPrice
                priceView.text = formattedPrice
            }

            render30mBadgeInPlace(changeView, tick.change30mPercent)
        }

        candleChart?.let { chart ->
            if (currentSettings.showCandleChart) {
                chart.updateData(status.candles, tick?.priceUsd)
            }
        }

        renderOptionRowsInPlace(status.optionQuotes)
    }

    private fun render30mBadgeInPlace(target: TextView, pct: Double?) {
        val tone: Int
        val text: String
        when {
            pct == null -> {
                tone = TONE_NEUTRAL
                text = "— (30m)"
            }
            pct >= 0.0 -> {
                tone = TONE_POS
                text = "▲ +${pctFormat.format(pct)}% (30m)"
            }
            else -> {
                tone = TONE_NEG
                text = "▼ ${pctFormat.format(pct)}% (30m)"
            }
        }

        if (text != lastChangeText) {
            lastChangeText = text
            target.text = text
        }
        if (tone != lastChangeTone) {
            lastChangeTone = tone
            when (tone) {
                TONE_POS -> {
                    target.setTextColor(COLOR_BULL)
                    target.background = posBadgeBg
                }
                TONE_NEG -> {
                    target.setTextColor(COLOR_BEAR)
                    target.background = negBadgeBg
                }
                else -> {
                    target.setTextColor(COLOR_NEUTRAL_FG)
                    target.background = neutralBadgeBg
                }
            }
        }
    }

    private fun renderOptionRowsInPlace(quotes: List<OptionQuote>) {
        val container = optionsContainer ?: return
        if (quotes.isEmpty()) {
            if (container.visibility != View.GONE) {
                container.visibility = View.GONE
            }
            return
        }
        if (container.visibility != View.VISIBLE) {
            container.visibility = View.VISIBLE
        }

        // Only rebuild if row count genuinely changed (e.g., settings added/removed an option).
        if (optionRowRefs.size != quotes.size) {
            rebuildOptionRows(container, quotes.size, currentSettings.scale.factor)
        }

        var showExpiryTag = false
        if (quotes.size > 1) {
            val firstExpiry = quotes[0].item.expiry
            for (i in 1 until quotes.size) {
                if (quotes[i].item.expiry != firstExpiry) {
                    showExpiryTag = true
                    break
                }
            }
        }

        for (i in quotes.indices) {
            val quote = quotes[i]
            val refs = optionRowRefs[i]

            val label = quote.item.overlayLabel(showExpiryTag)
            if (label != refs.lastSymbol) {
                refs.lastSymbol = label
                refs.tvSymbol.text = label
            }

            val rateText = formatOptionUsd(quote.buyingRate)
            if (rateText != refs.lastRate) {
                refs.lastRate = rateText
                refs.tvBuyingRate.text = rateText
            }

            // Seller difference formula: diff = entryPrice - buyingRate
            // Positive = profit (green), Negative = loss (red), Zero/null = neutral.
            val diff = quote.diffAmount
            val diffText: String
            val diffColor: Int
            when {
                diff == null || !diff.isFinite() -> {
                    diffText = "—"
                    diffColor = COLOR_NEUTRAL_FG
                }
                diff > 0.0001 -> {
                    diffText = "+${formatOptionUsd(diff)}"
                    diffColor = COLOR_BULL
                }
                diff < -0.0001 -> {
                    diffText = "-${formatOptionUsd(abs(diff))}"
                    diffColor = COLOR_BEAR
                }
                else -> {
                    diffText = "$0.0"
                    diffColor = COLOR_NEUTRAL_FG
                }
            }

            if (diffText != refs.lastDiff) {
                refs.lastDiff = diffText
                refs.tvDiff.text = diffText
            }
            if (diffColor != refs.lastDiffColor) {
                refs.lastDiffColor = diffColor
                refs.tvDiff.setTextColor(diffColor)
            }
        }
    }

    private fun rebuildOptionRows(container: LinearLayout, count: Int, scale: Float) {
        container.removeAllViews()
        optionRowRefs.clear()
        currentOptionCount = count
        currentOptionScale = scale

        val textSizeSp = 11.5f * scale
        val padH = dpToPx(5f * scale)
        val padV = dpToPx(2.5f * scale)
        val rowGap = dpToPx(3f * scale)
        val rowRadius = dpToPxF(6f * scale)
        val colGap = dpToPx(8f * scale)

        for (index in 0 until count) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutTransition = null
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (index > 0) topMargin = rowGap
                }
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = rowRadius
                    setColor(0x660E0E12)
                }
            }

            val tvSymbol = TextView(context).apply {
                setTextColor(0xFFE5E7EB.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setShadowLayer(2.5f * density, 0f, 1f * density, 0xE6000000.toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                maxLines = 1
                isSingleLine = true
            }
            val tvBuyingRate = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                typeface = Typeface.DEFAULT_BOLD
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                setShadowLayer(2.5f * density, 0f, 1f * density, 0xE6000000.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = colGap
                    marginEnd = colGap
                }
                maxLines = 1
                isSingleLine = true
            }
            val tvDiff = TextView(context).apply {
                setTextColor(COLOR_NEUTRAL_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                typeface = Typeface.DEFAULT_BOLD
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                setShadowLayer(2.5f * density, 0f, 1f * density, 0xE6000000.toInt())
                gravity = Gravity.END
                maxLines = 1
                isSingleLine = true
            }

            row.addView(tvSymbol)
            row.addView(tvBuyingRate)
            row.addView(tvDiff)
            container.addView(row)
            optionRowRefs.add(OptionRowRefs(tvSymbol, tvBuyingRate, tvDiff))
        }
    }

    private fun formatOptionUsd(price: Double?): String {
        if (price == null || !price.isFinite()) return "$--"
        return if (price >= 10.0) {
            optPriceWholeFormat.format(price)
        } else {
            optPriceSmallFormat.format(price)
        }
    }

    private fun badgeDrawable(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
        }

    fun detach() {
        renderLoopJob?.cancel()
        renderLoopJob = null
        burnInJob?.cancel()
        burnInJob = null
        optionRowRefs.clear()
        currentOptionCount = -1
        currentOptionScale = -1f
        lastBtcPriceText = ""
        lastChangeText = ""
        lastChangeTone = TONE_UNKNOWN

        val view = rootView
        rootView = null
        layoutParams = null

        if (view != null && view.isAttachedToWindow) {
            runCatching { windowManager.removeViewImmediate(view) }
                .onFailure { Log.w(TAG, "removeViewImmediate failed", it) }
        }
        TickerRuntimeState.publishMarketSnapshot { it.copy(isOverlayVisible = false) }
    }

    private fun applyAppearance(settings: TickerSettings) {
        val scale = settings.scale.factor
        val root = overlayRoot ?: return

        if (settings.opacity == OpacityLevel.P0) {
            root.background = null
        } else {
            val bgColor = Color.argb(settings.opacity.alphaByte, 0x14, 0x14, 0x16)
            root.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPxF(14f * scale)
                setColor(bgColor)
                setStroke(dpToPx(1f).coerceAtLeast(1), COLOR_BORDER)
            }
        }

        val padH = dpToPx(12f * scale)
        val padV = dpToPx(8f * scale)
        root.setPadding(padH, padV, padH, padV)

        ivBitcoin?.layoutParams = (ivBitcoin?.layoutParams as? LinearLayout.LayoutParams)?.apply {
            val size = dpToPx(24f * scale)
            width = size
            height = size
        }

        priceColumn?.layoutParams = (priceColumn?.layoutParams as? LinearLayout.LayoutParams)?.apply {
            marginStart = dpToPx(8f * scale)
            marginEnd = dpToPx(9f * scale)
        }

        tvPair?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f * scale)
            setShadowLayer(2.5f * density, 0f, 1f * density, 0xE6000000.toInt())
        }
        tvPrice?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f * scale)
            setShadowLayer(3.0f * density, 0f, 1f * density, 0xE6000000.toInt())
        }

        val badgeRadius = dpToPxF(8f * scale)
        posBadgeBg = badgeDrawable(COLOR_POS_BG, badgeRadius)
        negBadgeBg = badgeDrawable(COLOR_NEG_BG, badgeRadius)
        neutralBadgeBg = badgeDrawable(COLOR_NEUTRAL_BG, badgeRadius)
        lastChangeTone = TONE_UNKNOWN

        tvChange?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * scale)
            val badgeH = dpToPx(7f * scale)
            val badgeV = dpToPx(4f * scale)
            setPadding(badgeH, badgeV, badgeH, badgeV)
            background = neutralBadgeBg
        }

        candleChart?.apply {
            visibility = if (settings.showCandleChart) View.VISIBLE else View.GONE
            configure(settings.chartSize, settings.chartBgStyle, scale)
            layoutParams = (layoutParams as? LinearLayout.LayoutParams)?.apply {
                topMargin = dpToPx(6f * scale)
            }
        }

        optionsContainer?.let { container ->
            container.layoutParams = (container.layoutParams as? LinearLayout.LayoutParams)?.apply {
                topMargin = dpToPx(6f * scale)
            }
            val desiredRows = settings.watchlist.count { it.enabled }
            if (desiredRows != currentOptionCount || scale != currentOptionScale) {
                rebuildOptionRows(container, desiredRows, scale)
            }
        }

        renderTickInPlace(TickerRuntimeState.latestSnapshot.get())
    }

    private fun buildWindowFlags(keepScreenOn: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (keepScreenOn) {
            flags = flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        }
        return flags
    }

    private fun startBurnInProtection() {
        burnInJob?.cancel()
        burnInJob = mainScope.launch {
            while (isActive) {
                delay(BURN_IN_INTERVAL_MS)
                if (!currentSettings.burnInProtection) continue
                val view = rootView ?: continue
                val params = layoutParams ?: continue
                if (!view.isAttachedToWindow) continue

                currentShiftX = randomShiftPx()
                currentShiftY = randomShiftPx()
                val baseMargin = dpToPx(BASE_SAFE_MARGIN_DP)
                params.x = (baseMargin + currentShiftX).coerceAtLeast(0)
                params.y = (baseMargin + currentShiftY).coerceAtLeast(0)

                runCatching { windowManager.updateViewLayout(view, params) }
                    .onFailure { Log.w(TAG, "Burn-in shift failed", it) }
            }
        }
    }

    private fun randomShiftPx(): Int {
        val sign = if (Random.nextBoolean()) 1 else -1
        return sign * Random.nextInt(2, 7)
    }

    private fun dpToPx(dp: Float): Int = (dp * density).roundToInt()

    private fun dpToPxF(dp: Float): Float = dp * density

    companion object {
        private const val TAG = "OverlayController"
        private const val BASE_SAFE_MARGIN_DP = 24f
        private const val BURN_IN_INTERVAL_MS = 3 * 60 * 1_000L

        private const val TONE_UNKNOWN = -1
        private const val TONE_NEUTRAL = 0
        private const val TONE_POS = 1
        private const val TONE_NEG = 2

        private const val COLOR_BORDER = 0x33FFFFFF
        private const val COLOR_BULL = 0xFF00E676.toInt()
        private const val COLOR_BEAR = 0xFFFF5252.toInt()
        private const val COLOR_POS_BG = 0xCC0A2E1A.toInt()
        private const val COLOR_NEG_BG = 0xCC3B1111.toInt()
        private const val COLOR_NEUTRAL_BG = 0xB327272A.toInt()
        private const val COLOR_NEUTRAL_FG = 0xFF9CA3AF.toInt()
    }
}
