package com.btcticker.tv

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

class AlwaysOnActivity : AppCompatActivity() {

    private val priceFormat = DecimalFormat("$#,##0", DecimalFormatSymbols(Locale.US))
    private val diffFormat = DecimalFormat("#,##0", DecimalFormatSymbols(Locale.US))
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("EEE, MMM d", Locale.getDefault())

    private lateinit var aodRoot: FrameLayout
    private lateinit var aodContent: LinearLayout
    private lateinit var aodClockContainer: LinearLayout
    private lateinit var tvAodTime: TextView
    private lateinit var tvAodDate: TextView
    private lateinit var tvAodPrice: TextView
    private lateinit var tvAodChange: TextView
    private lateinit var tvAodSource: TextView

    private var standaloneRepo: PriceRepository? = null
    private var burnInJob: Job? = null
    private var clockJob: Job? = null
    private var flashAnimator: ValueAnimator? = null
    private var lastDisplayedPrice: Double? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_always_on)

        aodRoot = findViewById(R.id.aodRoot)
        aodContent = findViewById(R.id.aodContent)
        aodClockContainer = findViewById(R.id.aodClockContainer)
        tvAodTime = findViewById(R.id.tvAodTime)
        tvAodDate = findViewById(R.id.tvAodDate)
        tvAodPrice = findViewById(R.id.tvAodPrice)
        tvAodChange = findViewById(R.id.tvAodChange)
        tvAodSource = findViewById(R.id.tvAodSource)

        hideSystemUi()
        aodRoot.setOnClickListener { finish() }

        val settings = TickerPrefs.load(this)
        applyAodSettings(settings)
        observeState()
    }

    override fun onStart() {
        super.onStart()
        val settings = TickerPrefs.load(this)
        applyAodSettings(settings)
        startClockLoop()
        if (settings.burnInProtection) {
            startBurnInLoop()
        }

        // If the overlay service isn't actively streaming, start a local repository while AOD is visible.
        if (!TickerRuntimeState.status.value.isOverlayVisible) {
            standaloneRepo = PriceRepository(this).also { it.start(settings) }
        }
    }

    override fun onStop() {
        burnInJob?.cancel()
        burnInJob = null
        clockJob?.cancel()
        clockJob = null
        standaloneRepo?.stop()
        standaloneRepo = null
        super.onStop()
    }

    override fun onDestroy() {
        flashAnimator?.cancel()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_ESCAPE -> {
                    finish()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    TickerPrefs.settingsFlow.collectLatest { settings ->
                        if (settings != null) {
                            applyAodSettings(settings)
                            standaloneRepo?.updateSettings(settings)
                        }
                    }
                }
                launch {
                    TickerRuntimeState.status.collectLatest { status ->
                        renderStatus(status)
                    }
                }
            }
        }
    }

    private fun applyAodSettings(settings: TickerSettings) {
        aodClockContainer.visibility = if (settings.aodShowClock) View.VISIBLE else View.GONE

        val pct = settings.aodBrightnessPercent.coerceIn(10, 100)
        window.attributes = window.attributes.apply {
            screenBrightness = pct / 100f
        }
        aodContent.alpha = when {
            pct <= 20 -> 0.50f
            pct <= 45 -> 0.72f
            pct <= 75 -> 0.88f
            else -> 1.00f
        }

        if (!settings.burnInProtection) {
            burnInJob?.cancel()
            burnInJob = null
            aodContent.translationX = 0f
            aodContent.translationY = 0f
        } else if (burnInJob == null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            startBurnInLoop()
        }
    }

    private fun renderStatus(status: TickerStatus) {
        tvAodSource.text = "${status.activeFeed.label} • ${status.connectionState.label}"
        val tick = status.latestTick ?: return

        val prev = lastDisplayedPrice
        lastDisplayedPrice = tick.priceUsd
        tvAodPrice.text = priceFormat.format(tick.priceUsd)

        if (prev != null && tick.priceUsd != prev) {
            val flashColor = if (tick.priceUsd > prev) COLOR_POS_FG else COLOR_NEG_FG
            flashAnimator?.cancel()
            flashAnimator = ValueAnimator.ofArgb(flashColor, Color.WHITE).apply {
                duration = 300L
                addUpdateListener { anim -> tvAodPrice.setTextColor(anim.animatedValue as Int) }
                start()
            }
        }

        val pct = tick.change30mPercent
        val diffUsd = tick.change30mDiffUsd
        val radius = 10f * resources.displayMetrics.density
        when {
            pct == null || diffUsd == null -> {
                tvAodChange.text = "—"
                tvAodChange.setTextColor(COLOR_NEUTRAL_FG)
                tvAodChange.background = badgeBg(COLOR_NEUTRAL_BG, radius)
            }
            diffUsd >= 0.0 -> {
                tvAodChange.text = String.format(
                    Locale.US,
                    "▲ +%.2f%% (+$%s)",
                    kotlin.math.abs(pct),
                    diffFormat.format(kotlin.math.abs(diffUsd))
                )
                tvAodChange.setTextColor(COLOR_POS_FG)
                tvAodChange.background = badgeBg(COLOR_POS_BG, radius)
            }
            else -> {
                tvAodChange.text = String.format(
                    Locale.US,
                    "▼ -%.2f%% (-$%s)",
                    kotlin.math.abs(pct),
                    diffFormat.format(kotlin.math.abs(diffUsd))
                )
                tvAodChange.setTextColor(COLOR_NEG_FG)
                tvAodChange.background = badgeBg(COLOR_NEG_BG, radius)
            }
        }
    }

    private fun badgeBg(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
        }

    private fun startClockLoop() {
        clockJob?.cancel()
        clockJob = lifecycleScope.launch {
            while (isActive) {
                val now = Date()
                tvAodTime.text = timeFormat.format(now)
                tvAodDate.text = dateFormat.format(now)
                delay(1_000L)
            }
        }
    }

    private fun startBurnInLoop() {
        burnInJob?.cancel()
        burnInJob = lifecycleScope.launch {
            val maxShiftPx = 16f * resources.displayMetrics.density
            while (isActive) {
                delay(60_000L)
                val dx = (Random.nextFloat() * 2f - 1f) * maxShiftPx
                val dy = (Random.nextFloat() * 2f - 1f) * maxShiftPx
                aodContent.animate()
                    .translationX(dx)
                    .translationY(dy)
                    .setDuration(800L)
                    .start()
            }
        }
    }

    private fun hideSystemUi() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    companion object {
        private const val COLOR_POS_BG = 0xFF1E4620.toInt()
        private const val COLOR_POS_FG = 0xFF4ADE80.toInt()
        private const val COLOR_NEG_BG = 0xFF4C1D1D.toInt()
        private const val COLOR_NEG_FG = 0xFFF87171.toInt()
        private const val COLOR_NEUTRAL_BG = 0xFF27272A.toInt()
        private const val COLOR_NEUTRAL_FG = 0xFF9CA3AF.toInt()
    }
}
