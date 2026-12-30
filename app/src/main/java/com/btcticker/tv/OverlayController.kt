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
import android.widget.HorizontalScrollView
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

/**
 * Dual-Window Ultra-Lightweight Overlay Controller for Android 9+ Smart TVs.
 *
 * Window A (Top-Left Flush): BTC price + 30m % (diff) + 1m CandleChartView (+ optional Top Stack).
 *   Anchored strictly at Gravity.TOP | Gravity.START, x = 0, y = 0, 2dp–3dp edge padding.
 *
 * Window B (Bottom Cricket Scoreboard Strip): Pinned bottom-left TOTAL P&L (INR only) +
 *   horizontal active BTC options cells with best_ask Buying Rate & USD P&L.
 *   Anchored strictly at Gravity.BOTTOM | Gravity.START, width = MATCH_PARENT, x = 0, y = 0.
 *
 * Zero-jank guarantees:
 * - Single 500ms coalescer loop on Dispatchers.Main reading dirty snapshot.
 * - Strict view reuse for both Top Stack rows and Bottom Scoreboard cells.
 * - NEVER calls WindowManager.updateViewLayout() or rebuilds views on price ticks.
 */
class OverlayController(
    private val context: Context,
    private val mainScope: CoroutineScope
) {
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val density = context.resources.displayMetrics.density
    private val btcPriceFormat = DecimalFormat("$#,##0", DecimalFormatSymbols(Locale.US))
    private val btcDiffFormat = DecimalFormat("#,##0", DecimalFormatSymbols(Locale.US))
    private val optAskWholeFormat = DecimalFormat("$#,##0.0", DecimalFormatSymbols(Locale.US))
    private val optAskSmallFormat = DecimalFormat("$0.00", DecimalFormatSymbols(Locale.US))
    private val pnlUsdFormat = DecimalFormat("#,##0.00", DecimalFormatSymbols(Locale.US))
    private val pnlInrFormat = DecimalFormat("#,##0", DecimalFormatSymbols(Locale.US))
    private val pctFormat = DecimalFormat("0.00", DecimalFormatSymbols(Locale.US))

    // Window A: Top-Left BTC Ticker & 1m Candle Chart
    private var topView: View? = null
    private var topParams: WindowManager.LayoutParams? = null
    private var overlayRoot: LinearLayout? = null
    private var ivBitcoin: ImageView? = null
    private var tvPair: TextView? = null
    private var tvPrice: TextView? = null
    private var tvChange: TextView? = null
    private var candleChart: CandleChartView? = null
    private var topStackContainer: LinearLayout? = null
    private var tvTopTotalPnl: TextView? = null
    private var optionsContainer: LinearLayout? = null

    // Window B: Bottom Cricket Scoreboard Strip
    private var scoreboardView: View? = null
    private var scoreboardParams: WindowManager.LayoutParams? = null
    private var scoreboardTopDivider: View? = null
    private var scoreboardBar: LinearLayout? = null
    private var tvScoreboardTotalPnl: TextView? = null
    private var scoreboardTotalDivider: View? = null
    private var scoreboardScrollView: HorizontalScrollView? = null
    private var scoreboardOptionsRow: LinearLayout? = null

    // Pre-allocated cached drawables (rebuilt ONLY on Settings change)
    private var posBadgeBg: GradientDrawable? = null
    private var negBadgeBg: GradientDrawable? = null
    private var neutralBadgeBg: GradientDrawable? = null

    // Strict view reuse refs
    private class OptionCellRefs(
        val tvSymbol: TextView,
        val tvBuyingRate: TextView,
        val tvPnlUsd: TextView,
        var lastSymbol: String = "",
        var lastRate: String = "",
        var lastPnl: String = "",
        var lastPnlColor: Int = COLOR_NEUTRAL_GRAY
    )

    private val topStackRefs = mutableListOf<OptionCellRefs>()
    private val scoreboardRefs = mutableListOf<OptionCellRefs>()

    private var lastBtcPriceText: String = ""
    private var lastChangeText: String = ""
    private var lastChangeTone: Int = TONE_UNKNOWN
    private var lastTotalInrText: String = ""
    private var lastTotalInrColor: Int = COLOR_NEUTRAL_GRAY

    private var builtTopStackCount: Int = -1
    private var builtTopStackScale: Float = -1f
    private var builtScoreboardCount: Int = -1
    private var builtScoreboardHeightKey: String = ""
    private var builtScoreboardBgKey: String = ""

    private var renderLoopJob: Job? = null
    private var autoScrollJob: Job? = null
    private var scrollForward: Boolean = true

    private var currentSettings = TickerSettings()

    fun attach(settings: TickerSettings): Boolean {
        currentSettings = settings
        if (!TickerPrefs.canDrawOverlays(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW permission missing; cannot attach overlay")
            TickerRuntimeState.publishMarketSnapshot { it.copy(isOverlayVisible = false) }
            return false
        }

        val topOk = attachTopWindow(settings)
        if (!topOk) {
            detach()
            return false
        }

        syncBottomScoreboardWindow(settings)
        TickerRuntimeState.publishMarketSnapshot { it.copy(isOverlayVisible = true) }
        startRenderCoalescerLoop()
        return true
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }

    private fun attachTopWindow(settings: TickerSettings): Boolean {
        if (topView != null) {
            applyTopAppearance(settings)
            return true
        }

        val view = LayoutInflater.from(context).inflate(R.layout.overlay_ticker, null)
        overlayRoot = view.findViewById<LinearLayout>(R.id.overlayRoot).apply {
            layoutTransition = null
        }
        ivBitcoin = view.findViewById(R.id.ivBitcoin)
        tvPair = view.findViewById(R.id.tvPair)
        tvPrice = view.findViewById(R.id.tvPrice)
        tvChange = view.findViewById(R.id.tvChange)
        candleChart = view.findViewById(R.id.candleChart)
        topStackContainer = view.findViewById<LinearLayout>(R.id.topStackContainer).apply {
            layoutTransition = null
        }
        tvTopTotalPnl = view.findViewById(R.id.tvTopTotalPnl)
        optionsContainer = view.findViewById<LinearLayout>(R.id.optionsContainer).apply {
            layoutTransition = null
        }

        // Window A strictly anchored flush to Top-Left corner (x = 0, y = 0).
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            buildWindowFlags(settings.keepScreenOn),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            windowAnimations = 0
        }

        topView = view
        topParams = params
        applyTopAppearance(settings)

        return try {
            windowManager.addView(view, params)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach Window A (Top-Left)", e)
            topView = null
            topParams = null
            false
        }
    }

    private fun syncBottomScoreboardWindow(settings: TickerSettings) {
        val shouldShow = settings.optionsDisplayMode == OptionsDisplayMode.BOTTOM_SCOREBOARD
        if (!shouldShow) {
            detachScoreboardWindow()
            return
        }

        if (scoreboardView == null) {
            val view = LayoutInflater.from(context).inflate(R.layout.overlay_scoreboard, null)
            scoreboardTopDivider = view.findViewById(R.id.scoreboardTopDivider)
            scoreboardBar = view.findViewById<LinearLayout>(R.id.scoreboardBar).apply {
                layoutTransition = null
            }
            tvScoreboardTotalPnl = view.findViewById(R.id.tvScoreboardTotalPnl)
            scoreboardTotalDivider = view.findViewById(R.id.scoreboardTotalDivider)
            scoreboardScrollView = view.findViewById(R.id.scoreboardScrollView)
            scoreboardOptionsRow = view.findViewById<LinearLayout>(R.id.scoreboardOptionsRow).apply {
                layoutTransition = null
            }

            // Window B strictly anchored flush to Bottom edge, MATCH_PARENT width, x = 0, y = 0.
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                buildWindowFlags(keepScreenOn = false),
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                x = 0
                y = 0
                windowAnimations = 0
            }

            scoreboardView = view
            scoreboardParams = params
            applyScoreboardAppearance(settings)

            runCatching {
                windowManager.addView(view, params)
                startAutoScrollLoop()
            }.onFailure {
                Log.e(TAG, "Failed to attach Window B (Bottom Scoreboard)", it)
                scoreboardView = null
                scoreboardParams = null
            }
        } else {
            applyScoreboardAppearance(settings)
            if (autoScrollJob?.isActive != true) {
                startAutoScrollLoop()
            }
        }
    }

    private fun detachScoreboardWindow() {
        autoScrollJob?.cancel()
        autoScrollJob = null
        scoreboardRefs.clear()
        builtScoreboardCount = -1
        builtScoreboardHeightKey = ""
        builtScoreboardBgKey = ""

        val view = scoreboardView
        scoreboardView = null
        scoreboardParams = null
        if (view != null && view.isAttachedToWindow) {
            runCatching { windowManager.removeViewImmediate(view) }
                .onFailure { Log.w(TAG, "removeViewImmediate scoreboard failed", it) }
        }
    }

    /**
     * Called ONLY when user settings change (never on price ticks).
     */
    fun applySettings(settings: TickerSettings) {
        currentSettings = settings
        val viewA = topView
        val paramsA = topParams
        if (viewA != null && paramsA != null) {
            applyTopAppearance(settings)
            paramsA.gravity = Gravity.TOP or Gravity.START
            paramsA.x = 0
            paramsA.y = 0
            paramsA.flags = buildWindowFlags(settings.keepScreenOn)
            if (viewA.isAttachedToWindow) {
                runCatching { windowManager.updateViewLayout(viewA, paramsA) }
                    .onFailure { Log.w(TAG, "updateViewLayout top failed", it) }
            }
        }

        syncBottomScoreboardWindow(settings)
        renderTickInPlace(TickerRuntimeState.latestSnapshot.get())
    }

    /**
     * Single lightweight main-thread UI coalescer loop (default 500ms / max 2 updates per sec).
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

    /**
     * Smoothly scrolls Window B horizontal options strip ONLY if content overflows screen width.
     */
    private fun startAutoScrollLoop() {
        autoScrollJob?.cancel()
        autoScrollJob = mainScope.launch {
            while (isActive) {
                delay(AUTO_SCROLL_TICK_MS)
                val scroll = scoreboardScrollView ?: continue
                val row = scoreboardOptionsRow ?: continue
                val maxScroll = row.width - scroll.width
                if (maxScroll <= 4) {
                    if (scroll.scrollX != 0) scroll.scrollTo(0, 0)
                    scrollForward = true
                    delay(1_500L)
                    continue
                }
                val nextX = if (scrollForward) {
                    scroll.scrollX + AUTO_SCROLL_STEP_PX
                } else {
                    scroll.scrollX - AUTO_SCROLL_STEP_PX
                }
                when {
                    nextX >= maxScroll -> {
                        scroll.scrollTo(maxScroll, 0)
                        scrollForward = false
                        delay(1_800L)
                    }
                    nextX <= 0 -> {
                        scroll.scrollTo(0, 0)
                        scrollForward = true
                        delay(1_800L)
                    }
                    else -> {
                        scroll.scrollTo(nextX, 0)
                    }
                }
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
            render30mBadgeInPlace(changeView, tick.change30mPercent, tick.change30mDiffUsd)
        }

        candleChart?.let { chart ->
            if (currentSettings.showCandleChart) {
                chart.updateData(status.candles, tick?.priceUsd)
            }
        }

        // Format Total P&L in INR ONLY
        val totalText: String
        val totalColor: Int
        when {
            !status.hasConfiguredInrPnl || status.totalPnlInr == null || !status.totalPnlInr.isFinite() -> {
                totalText = "TOTAL P&L: —"
                totalColor = COLOR_NEUTRAL_GRAY
            }
            status.totalPnlInr > 0.0 -> {
                totalText = "TOTAL P&L: +₹${pnlInrFormat.format(abs(status.totalPnlInr))}"
                totalColor = COLOR_BULL
            }
            status.totalPnlInr < 0.0 -> {
                totalText = "TOTAL P&L: -₹${pnlInrFormat.format(abs(status.totalPnlInr))}"
                totalColor = COLOR_BEAR
            }
            else -> {
                totalText = "TOTAL P&L: ₹0"
                totalColor = COLOR_BEAR
            }
        }

        val totalChangedText = totalText != lastTotalInrText
        val totalChangedColor = totalColor != lastTotalInrColor
        if (totalChangedText) lastTotalInrText = totalText
        if (totalChangedColor) lastTotalInrColor = totalColor

        if (currentSettings.optionsDisplayMode == OptionsDisplayMode.BOTTOM_SCOREBOARD) {
            tvScoreboardTotalPnl?.let { tv ->
                if (totalChangedText || tv.text != totalText) tv.text = totalText
                if (totalChangedColor || tv.currentTextColor != totalColor) tv.setTextColor(totalColor)
            }
            renderScoreboardOptionsInPlace(status.optionQuotes)
        } else {
            tvTopTotalPnl?.let { tv ->
                if (totalChangedText || tv.text != totalText) tv.text = totalText
                if (totalChangedColor || tv.currentTextColor != totalColor) tv.setTextColor(totalColor)
            }
            renderTopStackOptionsInPlace(status.optionQuotes)
        }
    }

    /**
     * New BTC 30-minute format: NO "(30m)" / "(30 mins)" text; shows % AND USD dollar difference.
     * Example: "▲ +0.45% (+$412)" or "▼ -0.45% (-$412)".
     */
    private fun render30mBadgeInPlace(target: TextView, pct: Double?, diffUsd: Double?) {
        val tone: Int
        val text: String
        when {
            pct == null || diffUsd == null || !pct.isFinite() || !diffUsd.isFinite() -> {
                tone = TONE_NEUTRAL
                text = "—"
            }
            diffUsd >= 0.0 -> {
                tone = TONE_POS
                text = "▲ +${pctFormat.format(abs(pct))}% (+$${btcDiffFormat.format(abs(diffUsd))})"
            }
            else -> {
                tone = TONE_NEG
                text = "▼ -${pctFormat.format(abs(pct))}% (-$${btcDiffFormat.format(abs(diffUsd))})"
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
                    target.setTextColor(COLOR_NEUTRAL_GRAY)
                    target.background = neutralBadgeBg
                }
            }
        }
    }

    private fun hasMultipleExpiries(quotes: List<OptionQuote>): Boolean {
        if (quotes.size <= 1) return false
        val first = quotes[0].item.expiry
        for (i in 1 until quotes.size) {
            if (quotes[i].item.expiry != first) return true
        }
        return false
    }

    private fun updateOptionCells(refsList: List<OptionCellRefs>, quotes: List<OptionQuote>) {
        val showExpiryTag = hasMultipleExpiries(quotes)
        for (i in quotes.indices) {
            val quote = quotes[i]
            val refs = refsList[i]

            val label = quote.item.overlayLabel(showExpiryTag)
            if (label != refs.lastSymbol) {
                refs.lastSymbol = label
                refs.tvSymbol.text = label
            }

            val rateText = formatOptionAsk(quote.buyingRate)
            if (rateText != refs.lastRate) {
                refs.lastRate = rateText
                refs.tvBuyingRate.text = rateText
            }

            val pnl = quote.pnlUsd
            val pnlText: String
            val pnlColor: Int
            when {
                pnl == null || !pnl.isFinite() -> {
                    pnlText = "—"
                    pnlColor = COLOR_NEUTRAL_GRAY
                }
                pnl > 0.0001 -> {
                    pnlText = "+$${pnlUsdFormat.format(abs(pnl))}"
                    pnlColor = COLOR_BULL
                }
                pnl < -0.0001 -> {
                    pnlText = "-$${pnlUsdFormat.format(abs(pnl))}"
                    pnlColor = COLOR_BEAR
                }
                else -> {
                    pnlText = "$0.00"
                    pnlColor = COLOR_NEUTRAL_GRAY
                }
            }

            if (pnlText != refs.lastPnl) {
                refs.lastPnl = pnlText
                refs.tvPnlUsd.text = pnlText
            }
            if (pnlColor != refs.lastPnlColor) {
                refs.lastPnlColor = pnlColor
                refs.tvPnlUsd.setTextColor(pnlColor)
            }
        }
    }

    private fun renderScoreboardOptionsInPlace(quotes: List<OptionQuote>) {
        val row = scoreboardOptionsRow ?: return
        if (scoreboardRefs.size != quotes.size) {
            rebuildScoreboardCells(
                row,
                quotes.size,
                currentSettings.scoreboardHeight,
                currentSettings.scoreboardBgStyle
            )
        }
        if (quotes.isNotEmpty()) {
            updateOptionCells(scoreboardRefs, quotes)
        }
    }

    private fun renderTopStackOptionsInPlace(quotes: List<OptionQuote>) {
        val container = optionsContainer ?: return
        if (topStackRefs.size != quotes.size) {
            rebuildTopStackRows(container, quotes.size, currentSettings.scale.factor)
        }
        if (quotes.isNotEmpty()) {
            updateOptionCells(topStackRefs, quotes)
        }
    }

    private fun rebuildScoreboardCells(
        container: LinearLayout,
        count: Int,
        heightCfg: ScoreboardHeight,
        bgStyle: ScoreboardBgStyle
    ) {
        container.removeAllViews()
        scoreboardRefs.clear()
        builtScoreboardCount = count
        builtScoreboardHeightKey = heightCfg.key
        builtScoreboardBgKey = bgStyle.key

        val textSp = heightCfg.textSp
        val cellGap = dpToPx(5f)
        val dividerH = dpToPx((heightCfg.heightDp * 0.56f).coerceAtLeast(14f))
        val dividerMargin = dpToPx(9f)
        val shadowColor = 0xF0000000.toInt()
        val shadowR = if (bgStyle == ScoreboardBgStyle.TRANSPARENT) 3.5f * density else 1.8f * density

        for (index in 0 until count) {
            if (index > 0) {
                val divider = View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(dpToPx(1f).coerceAtLeast(1), dividerH).apply {
                        marginStart = dividerMargin
                        marginEnd = dividerMargin
                    }
                    setBackgroundColor(0x44FFFFFF)
                }
                container.addView(divider)
            }

            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutTransition = null
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val tvTag = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                setShadowLayer(shadowR, 0f, 1f * density, shadowColor)
            }
            val tvBuyRate = TextView(context).apply {
                setTextColor(COLOR_OPTION_ASK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                typeface = Typeface.DEFAULT_BOLD
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                setShadowLayer(shadowR, 0f, 1f * density, shadowColor)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = cellGap
                }
            }
            val tvPnlUsd = TextView(context).apply {
                setTextColor(COLOR_NEUTRAL_GRAY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                typeface = Typeface.DEFAULT_BOLD
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                maxLines = 1
                isSingleLine = true
                setShadowLayer(shadowR, 0f, 1f * density, shadowColor)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = cellGap
                }
            }

            cell.addView(tvTag)
            cell.addView(tvBuyRate)
            cell.addView(tvPnlUsd)
            container.addView(cell)
            scoreboardRefs.add(OptionCellRefs(tvTag, tvBuyRate, tvPnlUsd))
        }
    }

    private fun rebuildTopStackRows(container: LinearLayout, count: Int, scale: Float) {
        container.removeAllViews()
        topStackRefs.clear()
        builtTopStackCount = count
        builtTopStackScale = scale

        val textSizeSp = 10.5f * scale
        val padH = dpToPx(4f * scale)
        val padV = dpToPx(1.5f * scale)
        val rowGap = dpToPx(2f * scale)
        val rowRadius = dpToPxF(4f * scale)
        val colGap = dpToPx(6f * scale)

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
                    setColor(0x660D1117)
                }
            }

            val tvTag = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setShadowLayer(2.5f * density, 0f, 1f * density, 0xE6000000.toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                maxLines = 1
                isSingleLine = true
            }
            val tvBuyRate = TextView(context).apply {
                setTextColor(COLOR_OPTION_ASK)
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
            val tvPnlUsd = TextView(context).apply {
                setTextColor(COLOR_NEUTRAL_GRAY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                typeface = Typeface.DEFAULT_BOLD
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                setShadowLayer(2.5f * density, 0f, 1f * density, 0xE6000000.toInt())
                gravity = Gravity.END
                maxLines = 1
                isSingleLine = true
            }

            row.addView(tvTag)
            row.addView(tvBuyRate)
            row.addView(tvPnlUsd)
            container.addView(row)
            topStackRefs.add(OptionCellRefs(tvTag, tvBuyRate, tvPnlUsd))
        }
    }

    private fun applyTopAppearance(settings: TickerSettings) {
        val scale = settings.scale.factor
        val root = overlayRoot ?: return

        if (settings.opacity == OpacityLevel.P0) {
            root.background = null
        } else {
            val bgColor = Color.argb(settings.opacity.alphaByte, 0x0D, 0x11, 0x17)
            root.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPxF(6f * scale)
                setColor(bgColor)
                setStroke(dpToPx(1f).coerceAtLeast(1), COLOR_BORDER)
            }
        }

        // Strict tight edge hugging: 2dp–4dp max outer padding.
        val padH = dpToPx(3f)
        val padV = dpToPx(2f)
        root.setPadding(padH, padV, padH, padV)

        ivBitcoin?.layoutParams = (ivBitcoin?.layoutParams as? LinearLayout.LayoutParams)?.apply {
            val size = dpToPx(18f * scale)
            width = size
            height = size
        }

        tvPair?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f * scale)
            setShadowLayer(2.5f * density, 0f, 1f * density, 0xE6000000.toInt())
        }
        tvPrice?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * scale)
            setShadowLayer(3.0f * density, 0f, 1f * density, 0xE6000000.toInt())
        }

        val badgeRadius = dpToPxF(5f * scale)
        posBadgeBg = badgeDrawable(COLOR_POS_BG, badgeRadius)
        negBadgeBg = badgeDrawable(COLOR_NEG_BG, badgeRadius)
        neutralBadgeBg = badgeDrawable(COLOR_NEUTRAL_BG, badgeRadius)
        lastChangeTone = TONE_UNKNOWN

        tvChange?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f * scale)
            val badgeH = dpToPx(5f * scale)
            val badgeV = dpToPx(2f * scale)
            setPadding(badgeH, badgeV, badgeH, badgeV)
            setShadowLayer(2.2f * density, 0f, 1f * density, 0xE6000000.toInt())
            background = neutralBadgeBg
        }

        candleChart?.apply {
            visibility = if (settings.showCandleChart) View.VISIBLE else View.GONE
            configure(settings.chartSize, settings.chartBgStyle, scale)
            layoutParams = (layoutParams as? LinearLayout.LayoutParams)?.apply {
                topMargin = dpToPx(2f)
            }
        }

        val showTopStack = settings.optionsDisplayMode == OptionsDisplayMode.TOP_STACK
        topStackContainer?.visibility = if (showTopStack) View.VISIBLE else View.GONE

        tvTopTotalPnl?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * scale)
            setShadowLayer(2.5f * density, 0f, 1f * density, 0xE6000000.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPxF(4f * scale)
                setColor(0x99161B22.toInt())
                setStroke(dpToPx(1f).coerceAtLeast(1), 0x33FFFFFF)
            }
        }

        optionsContainer?.let { container ->
            if (showTopStack) {
                val desiredRows = settings.watchlist.count { it.enabled }
                if (desiredRows != builtTopStackCount || scale != builtTopStackScale) {
                    rebuildTopStackRows(container, desiredRows, scale)
                }
            }
        }
    }

    private fun applyScoreboardAppearance(settings: TickerSettings) {
        val bar = scoreboardBar ?: return
        val heightCfg = settings.scoreboardHeight
        val bgStyle = settings.scoreboardBgStyle

        bar.layoutParams = (bar.layoutParams as? LinearLayout.LayoutParams)?.apply {
            height = dpToPx(heightCfg.heightDp)
        }

        if (bgStyle == ScoreboardBgStyle.TRANSPARENT) {
            bar.background = null
            scoreboardTopDivider?.visibility = View.GONE
        } else {
            bar.setBackgroundColor(Color.argb(bgStyle.alphaByte, 0x0D, 0x11, 0x17))
            scoreboardTopDivider?.visibility = View.VISIBLE
        }

        val isTransparent = bgStyle == ScoreboardBgStyle.TRANSPARENT
        val shadowR = if (isTransparent) 3.5f * density else 1.8f * density
        tvScoreboardTotalPnl?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, heightCfg.textSp)
            setShadowLayer(shadowR, 0f, 1f * density, 0xF0000000.toInt())
            background = if (isTransparent) {
                null
            } else {
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPxF(4f)
                    setColor(0xB3161B22.toInt())
                    setStroke(dpToPx(1f).coerceAtLeast(1), 0x33FFFFFF)
                }
            }
        }

        val row = scoreboardOptionsRow ?: return
        val desiredCount = settings.watchlist.count { it.enabled }
        if (desiredCount != builtScoreboardCount ||
            heightCfg.key != builtScoreboardHeightKey ||
            bgStyle.key != builtScoreboardBgKey
        ) {
            rebuildScoreboardCells(row, desiredCount, heightCfg, bgStyle)
        }
    }

    private fun formatOptionAsk(price: Double?): String {
        if (price == null || !price.isFinite()) return "$--"
        return if (price >= 10.0) optAskWholeFormat.format(price) else optAskSmallFormat.format(price)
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
        detachScoreboardWindow()

        topStackRefs.clear()
        builtTopStackCount = -1
        builtTopStackScale = -1f
        lastBtcPriceText = ""
        lastChangeText = ""
        lastChangeTone = TONE_UNKNOWN
        lastTotalInrText = ""
        lastTotalInrColor = COLOR_NEUTRAL_GRAY

        val viewA = topView
        topView = null
        topParams = null
        if (viewA != null && viewA.isAttachedToWindow) {
            runCatching { windowManager.removeViewImmediate(viewA) }
                .onFailure { Log.w(TAG, "removeViewImmediate top failed", it) }
        }
        TickerRuntimeState.publishMarketSnapshot { it.copy(isOverlayVisible = false) }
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

    private fun dpToPx(dp: Float): Int = (dp * density).roundToInt()

    private fun dpToPxF(dp: Float): Float = dp * density

    companion object {
        private const val TAG = "OverlayController"
        private const val AUTO_SCROLL_TICK_MS = 45L
        private const val AUTO_SCROLL_STEP_PX = 2

        private const val TONE_UNKNOWN = -1
        private const val TONE_NEUTRAL = 0
        private const val TONE_POS = 1
        private const val TONE_NEG = 2

        private const val COLOR_BORDER = 0x33FFFFFF
        private const val COLOR_BULL = 0xFF00E676.toInt()
        private const val COLOR_BEAR = 0xFFFF5252.toInt()
        private const val COLOR_OPTION_ASK = 0xFFE0E6ED.toInt()
        private const val COLOR_NEUTRAL_GRAY = 0xFFB0BEC5.toInt()
        private const val COLOR_POS_BG = 0xCC0A2E1A.toInt()
        private const val COLOR_NEG_BG = 0xCC3B1111.toInt()
        private const val COLOR_NEUTRAL_BG = 0xB327272A.toInt()
    }
}
