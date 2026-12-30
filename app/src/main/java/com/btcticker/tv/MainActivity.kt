package com.btcticker.tv

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private val priceFormat = DecimalFormat("$#,##0", DecimalFormatSymbols(Locale.US))
    private val diffFormat = DecimalFormat("#,##0", DecimalFormatSymbols(Locale.US))

    @Volatile
    private var cachedExpiries: List<ExpiryChoice> = emptyList()

    private lateinit var tvLivePreview: TextView
    private lateinit var badgeOverlay: TextView
    private lateinit var badgeBattery: TextView
    private lateinit var badgeSource: TextView
    private lateinit var badgeConnection: TextView

    private lateinit var btnOverlayPermission: TextView
    private lateinit var btnBatteryExemption: TextView
    private lateinit var btnNotificationPermission: TextView
    private lateinit var btnLaunchAod: TextView

    private lateinit var rowMasterToggle: LinearLayout
    private lateinit var tvMasterStatus: TextView
    private lateinit var rowAutoStart: LinearLayout
    private lateinit var tvAutoStartStatus: TextView
    private lateinit var rowShowChart: LinearLayout
    private lateinit var tvShowChartStatus: TextView
    private lateinit var rowKeepScreenOn: LinearLayout
    private lateinit var tvKeepScreenOnStatus: TextView
    private lateinit var rowAodClock: LinearLayout
    private lateinit var tvAodClockStatus: TextView
    private lateinit var rowBurnInShift: LinearLayout
    private lateinit var tvBurnInShiftStatus: TextView

    private lateinit var btnAddOption: TextView
    private lateinit var tvWatchlistEmpty: TextView
    private lateinit var watchlistContainer: LinearLayout

    private lateinit var chipModeBottomScoreboard: TextView
    private lateinit var chipModeTopStack: TextView

    private lateinit var chipSbHeightCompact: TextView
    private lateinit var chipSbHeightNormal: TextView
    private lateinit var chipSbHeightTall: TextView

    private lateinit var chipSbBgTransparent: TextView
    private lateinit var chipSbBgTranslucent: TextView
    private lateinit var chipSbBgSolid: TextView

    private lateinit var tvUsdInrTitle: TextView
    private lateinit var chipInr84: TextView
    private lateinit var chipInr85: TextView
    private lateinit var chipInr86: TextView
    private lateinit var chipInr87: TextView
    private lateinit var chipInrCustom: TextView

    private lateinit var chipChartBgTransparent: TextView
    private lateinit var chipChartBgSemi: TextView
    private lateinit var chipChartBgSolid: TextView

    private lateinit var chipChartSizeSmall: TextView
    private lateinit var chipChartSizeMedium: TextView
    private lateinit var chipChartSizeLarge: TextView

    private lateinit var chipAodBrightness15: TextView
    private lateinit var chipAodBrightness40: TextView
    private lateinit var chipAodBrightness70: TextView
    private lateinit var chipAodBrightness100: TextView

    private lateinit var chipCornerTopRight: TextView
    private lateinit var chipCornerTopLeft: TextView
    private lateinit var chipCornerBottomRight: TextView
    private lateinit var chipCornerBottomLeft: TextView

    private lateinit var chipScaleSmall: TextView
    private lateinit var chipScaleMedium: TextView
    private lateinit var chipScaleLarge: TextView

    private lateinit var chipOpacity0: TextView
    private lateinit var chipOpacity30: TextView
    private lateinit var chipOpacity60: TextView
    private lateinit var chipOpacity80: TextView
    private lateinit var chipOpacity100: TextView

    private lateinit var chipSpeed1s: TextView
    private lateinit var chipSpeed3s: TextView
    private lateinit var chipSpeed10s: TextView

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshSystemBadges()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupListeners()
        TickerPrefs.load(this)
        observeState()
        prefetchLiveExpiries()

        if (!TickerPrefs.canDrawOverlays(this)) {
            btnOverlayPermission.requestFocus()
        } else {
            rowMasterToggle.requestFocus()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemBadges()
        val settings = TickerPrefs.load(this)
        renderSettings(settings)

        // Ensure service is active if user previously enabled ticker and permission was just granted.
        if (settings.enabled &&
            TickerPrefs.canDrawOverlays(this) &&
            !TickerRuntimeState.latestSnapshot.get().isOverlayVisible
        ) {
            startTickerService()
        }
    }

    private fun bindViews() {
        tvLivePreview = findViewById(R.id.tvLivePreview)
        badgeOverlay = findViewById(R.id.badgeOverlay)
        badgeBattery = findViewById(R.id.badgeBattery)
        badgeSource = findViewById(R.id.badgeSource)
        badgeConnection = findViewById(R.id.badgeConnection)

        btnOverlayPermission = findViewById(R.id.btnOverlayPermission)
        btnBatteryExemption = findViewById(R.id.btnBatteryExemption)
        btnNotificationPermission = findViewById(R.id.btnNotificationPermission)
        btnLaunchAod = findViewById(R.id.btnLaunchAod)

        rowMasterToggle = findViewById(R.id.rowMasterToggle)
        tvMasterStatus = findViewById(R.id.tvMasterStatus)
        rowAutoStart = findViewById(R.id.rowAutoStart)
        tvAutoStartStatus = findViewById(R.id.tvAutoStartStatus)
        rowShowChart = findViewById(R.id.rowShowChart)
        tvShowChartStatus = findViewById(R.id.tvShowChartStatus)
        rowKeepScreenOn = findViewById(R.id.rowKeepScreenOn)
        tvKeepScreenOnStatus = findViewById(R.id.tvKeepScreenOnStatus)
        rowAodClock = findViewById(R.id.rowAodClock)
        tvAodClockStatus = findViewById(R.id.tvAodClockStatus)
        rowBurnInShift = findViewById(R.id.rowBurnInShift)
        tvBurnInShiftStatus = findViewById(R.id.tvBurnInShiftStatus)

        btnAddOption = findViewById(R.id.btnAddOption)
        tvWatchlistEmpty = findViewById(R.id.tvWatchlistEmpty)
        watchlistContainer = findViewById(R.id.watchlistContainer)

        chipModeBottomScoreboard = findViewById(R.id.chipModeBottomScoreboard)
        chipModeTopStack = findViewById(R.id.chipModeTopStack)

        chipSbHeightCompact = findViewById(R.id.chipSbHeightCompact)
        chipSbHeightNormal = findViewById(R.id.chipSbHeightNormal)
        chipSbHeightTall = findViewById(R.id.chipSbHeightTall)

        chipSbBgTransparent = findViewById(R.id.chipSbBgTransparent)
        chipSbBgTranslucent = findViewById(R.id.chipSbBgTranslucent)
        chipSbBgSolid = findViewById(R.id.chipSbBgSolid)

        tvUsdInrTitle = findViewById(R.id.tvUsdInrTitle)
        chipInr84 = findViewById(R.id.chipInr84)
        chipInr85 = findViewById(R.id.chipInr85)
        chipInr86 = findViewById(R.id.chipInr86)
        chipInr87 = findViewById(R.id.chipInr87)
        chipInrCustom = findViewById(R.id.chipInrCustom)

        chipChartBgTransparent = findViewById(R.id.chipChartBgTransparent)
        chipChartBgSemi = findViewById(R.id.chipChartBgSemi)
        chipChartBgSolid = findViewById(R.id.chipChartBgSolid)

        chipChartSizeSmall = findViewById(R.id.chipChartSizeSmall)
        chipChartSizeMedium = findViewById(R.id.chipChartSizeMedium)
        chipChartSizeLarge = findViewById(R.id.chipChartSizeLarge)

        chipAodBrightness15 = findViewById(R.id.chipAodBrightness15)
        chipAodBrightness40 = findViewById(R.id.chipAodBrightness40)
        chipAodBrightness70 = findViewById(R.id.chipAodBrightness70)
        chipAodBrightness100 = findViewById(R.id.chipAodBrightness100)

        chipCornerTopRight = findViewById(R.id.chipCornerTopRight)
        chipCornerTopLeft = findViewById(R.id.chipCornerTopLeft)
        chipCornerBottomRight = findViewById(R.id.chipCornerBottomRight)
        chipCornerBottomLeft = findViewById(R.id.chipCornerBottomLeft)

        chipScaleSmall = findViewById(R.id.chipScaleSmall)
        chipScaleMedium = findViewById(R.id.chipScaleMedium)
        chipScaleLarge = findViewById(R.id.chipScaleLarge)

        chipOpacity0 = findViewById(R.id.chipOpacity0)
        chipOpacity30 = findViewById(R.id.chipOpacity30)
        chipOpacity60 = findViewById(R.id.chipOpacity60)
        chipOpacity80 = findViewById(R.id.chipOpacity80)
        chipOpacity100 = findViewById(R.id.chipOpacity100)

        chipSpeed1s = findViewById(R.id.chipSpeed1s)
        chipSpeed3s = findViewById(R.id.chipSpeed3s)
        chipSpeed10s = findViewById(R.id.chipSpeed10s)
    }

    private fun setupListeners() {
        btnOverlayPermission.setOnClickListener { openOverlaySettings() }
        btnBatteryExemption.setOnClickListener { requestBatteryExemption() }
        btnNotificationPermission.setOnClickListener { requestNotificationPermission() }
        btnLaunchAod.setOnClickListener {
            startActivity(Intent(this, AlwaysOnActivity::class.java))
        }
        btnAddOption.setOnClickListener { showOptionDialog(editingItem = null) }

        rowMasterToggle.setOnClickListener {
            val current = TickerPrefs.load(this)
            if (!current.enabled) {
                if (!TickerPrefs.canDrawOverlays(this)) {
                    Toast.makeText(
                        this,
                        "Enable 'Display over other apps' first (or use install_tv script).",
                        Toast.LENGTH_LONG
                    ).show()
                    openOverlaySettings()
                    return@setOnClickListener
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                TickerPrefs.update(this) { it.copy(enabled = true) }
                startTickerService()
            } else {
                TickerPrefs.update(this) { it.copy(enabled = false) }
                stopTickerService()
            }
        }

        rowAutoStart.setOnClickListener {
            TickerPrefs.update(this) { it.copy(autoStart = !it.autoStart) }
        }

        rowShowChart.setOnClickListener {
            TickerPrefs.update(this) { it.copy(showCandleChart = !it.showCandleChart) }
        }

        rowKeepScreenOn.setOnClickListener {
            TickerPrefs.update(this) { it.copy(keepScreenOn = !it.keepScreenOn) }
        }

        rowAodClock.setOnClickListener {
            TickerPrefs.update(this) { it.copy(aodShowClock = !it.aodShowClock) }
        }

        rowBurnInShift.setOnClickListener {
            TickerPrefs.update(this) { it.copy(burnInProtection = !it.burnInProtection) }
        }

        chipModeBottomScoreboard.setOnClickListener {
            TickerPrefs.update(this) { it.copy(optionsDisplayMode = OptionsDisplayMode.BOTTOM_SCOREBOARD) }
        }
        chipModeTopStack.setOnClickListener {
            TickerPrefs.update(this) { it.copy(optionsDisplayMode = OptionsDisplayMode.TOP_STACK) }
        }

        chipSbHeightCompact.setOnClickListener {
            TickerPrefs.update(this) { it.copy(scoreboardHeight = ScoreboardHeight.COMPACT) }
        }
        chipSbHeightNormal.setOnClickListener {
            TickerPrefs.update(this) { it.copy(scoreboardHeight = ScoreboardHeight.NORMAL) }
        }
        chipSbHeightTall.setOnClickListener {
            TickerPrefs.update(this) { it.copy(scoreboardHeight = ScoreboardHeight.TALL) }
        }

        chipSbBgTransparent.setOnClickListener {
            TickerPrefs.update(this) { it.copy(scoreboardBgStyle = ScoreboardBgStyle.TRANSPARENT) }
        }
        chipSbBgTranslucent.setOnClickListener {
            TickerPrefs.update(this) { it.copy(scoreboardBgStyle = ScoreboardBgStyle.TRANSLUCENT) }
        }
        chipSbBgSolid.setOnClickListener {
            TickerPrefs.update(this) { it.copy(scoreboardBgStyle = ScoreboardBgStyle.SOLID_DARK) }
        }

        chipInr84.setOnClickListener { updateUsdInrRate(84.0) }
        chipInr85.setOnClickListener { updateUsdInrRate(85.0) }
        chipInr86.setOnClickListener { updateUsdInrRate(86.0) }
        chipInr87.setOnClickListener { updateUsdInrRate(87.0) }
        chipInrCustom.setOnClickListener { showCustomUsdInrDialog() }

        chipChartBgTransparent.setOnClickListener { updateChartBg(ChartBgStyle.TRANSPARENT) }
        chipChartBgSemi.setOnClickListener { updateChartBg(ChartBgStyle.SEMI_DARK) }
        chipChartBgSolid.setOnClickListener { updateChartBg(ChartBgStyle.SOLID_DARK) }

        chipChartSizeSmall.setOnClickListener { updateChartSize(ChartSize.SMALL) }
        chipChartSizeMedium.setOnClickListener { updateChartSize(ChartSize.MEDIUM) }
        chipChartSizeLarge.setOnClickListener { updateChartSize(ChartSize.LARGE) }

        chipAodBrightness15.setOnClickListener { updateAodBrightness(15) }
        chipAodBrightness40.setOnClickListener { updateAodBrightness(40) }
        chipAodBrightness70.setOnClickListener { updateAodBrightness(70) }
        chipAodBrightness100.setOnClickListener { updateAodBrightness(100) }

        chipCornerTopRight.setOnClickListener { updateCorner(CornerPosition.TOP_RIGHT) }
        chipCornerTopLeft.setOnClickListener { updateCorner(CornerPosition.TOP_LEFT) }
        chipCornerBottomRight.setOnClickListener { updateCorner(CornerPosition.BOTTOM_RIGHT) }
        chipCornerBottomLeft.setOnClickListener { updateCorner(CornerPosition.BOTTOM_LEFT) }

        chipScaleSmall.setOnClickListener { updateScale(WidgetScale.SMALL) }
        chipScaleMedium.setOnClickListener { updateScale(WidgetScale.MEDIUM) }
        chipScaleLarge.setOnClickListener { updateScale(WidgetScale.LARGE) }

        chipOpacity0.setOnClickListener { updateOpacity(OpacityLevel.P0) }
        chipOpacity30.setOnClickListener { updateOpacity(OpacityLevel.P30) }
        chipOpacity60.setOnClickListener { updateOpacity(OpacityLevel.P60) }
        chipOpacity80.setOnClickListener { updateOpacity(OpacityLevel.P80) }
        chipOpacity100.setOnClickListener { updateOpacity(OpacityLevel.P100) }

        chipSpeed1s.setOnClickListener { updateSpeed(UpdateSpeed.REALTIME) }
        chipSpeed3s.setOnClickListener { updateSpeed(UpdateSpeed.BALANCED) }
        chipSpeed10s.setOnClickListener { updateSpeed(UpdateSpeed.CALM) }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    TickerPrefs.settingsFlow.collectLatest { settings ->
                        if (settings != null) {
                            renderSettings(settings)
                        }
                    }
                }
                launch {
                    TickerRuntimeState.status.collectLatest { status ->
                        renderRuntimeStatus(status)
                    }
                }
            }
        }
    }

    private fun renderSettings(settings: TickerSettings) {
        if (settings.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        applyTogglePill(tvMasterStatus, settings.enabled)
        applyTogglePill(tvAutoStartStatus, settings.autoStart)
        applyTogglePill(tvShowChartStatus, settings.showCandleChart)
        applyTogglePill(tvKeepScreenOnStatus, settings.keepScreenOn)
        applyTogglePill(tvAodClockStatus, settings.aodShowClock)
        applyTogglePill(tvBurnInShiftStatus, settings.burnInProtection)

        chipModeBottomScoreboard.isSelected = settings.optionsDisplayMode == OptionsDisplayMode.BOTTOM_SCOREBOARD
        chipModeTopStack.isSelected = settings.optionsDisplayMode == OptionsDisplayMode.TOP_STACK

        chipSbHeightCompact.isSelected = settings.scoreboardHeight == ScoreboardHeight.COMPACT
        chipSbHeightNormal.isSelected = settings.scoreboardHeight == ScoreboardHeight.NORMAL
        chipSbHeightTall.isSelected = settings.scoreboardHeight == ScoreboardHeight.TALL

        chipSbBgTransparent.isSelected = settings.scoreboardBgStyle == ScoreboardBgStyle.TRANSPARENT
        chipSbBgTranslucent.isSelected = settings.scoreboardBgStyle == ScoreboardBgStyle.TRANSLUCENT
        chipSbBgSolid.isSelected = settings.scoreboardBgStyle == ScoreboardBgStyle.SOLID_DARK

        val rate = settings.usdInrRate
        tvUsdInrTitle.text = "USD / INR Rate (for Total ₹ P&L): ₹${formatEditableDouble(rate)}"
        chipInr84.isSelected = rate == 84.0
        chipInr85.isSelected = rate == 85.0
        chipInr86.isSelected = rate == 86.0
        chipInr87.isSelected = rate == 87.0
        chipInrCustom.isSelected = rate !in listOf(84.0, 85.0, 86.0, 87.0)

        chipChartBgTransparent.isSelected = settings.chartBgStyle == ChartBgStyle.TRANSPARENT
        chipChartBgSemi.isSelected = settings.chartBgStyle == ChartBgStyle.SEMI_DARK
        chipChartBgSolid.isSelected = settings.chartBgStyle == ChartBgStyle.SOLID_DARK

        chipChartSizeSmall.isSelected = settings.chartSize == ChartSize.SMALL
        chipChartSizeMedium.isSelected = settings.chartSize == ChartSize.MEDIUM
        chipChartSizeLarge.isSelected = settings.chartSize == ChartSize.LARGE

        chipAodBrightness15.isSelected = settings.aodBrightnessPercent == 15
        chipAodBrightness40.isSelected = settings.aodBrightnessPercent == 40
        chipAodBrightness70.isSelected = settings.aodBrightnessPercent == 70
        chipAodBrightness100.isSelected = settings.aodBrightnessPercent == 100

        chipCornerTopRight.isSelected = settings.corner == CornerPosition.TOP_RIGHT
        chipCornerTopLeft.isSelected = settings.corner == CornerPosition.TOP_LEFT
        chipCornerBottomRight.isSelected = settings.corner == CornerPosition.BOTTOM_RIGHT
        chipCornerBottomLeft.isSelected = settings.corner == CornerPosition.BOTTOM_LEFT

        chipScaleSmall.isSelected = settings.scale == WidgetScale.SMALL
        chipScaleMedium.isSelected = settings.scale == WidgetScale.MEDIUM
        chipScaleLarge.isSelected = settings.scale == WidgetScale.LARGE

        chipOpacity0.isSelected = settings.opacity == OpacityLevel.P0
        chipOpacity30.isSelected = settings.opacity == OpacityLevel.P30
        chipOpacity60.isSelected = settings.opacity == OpacityLevel.P60
        chipOpacity80.isSelected = settings.opacity == OpacityLevel.P80
        chipOpacity100.isSelected = settings.opacity == OpacityLevel.P100

        chipSpeed1s.isSelected = settings.speed == UpdateSpeed.REALTIME
        chipSpeed3s.isSelected = settings.speed == UpdateSpeed.BALANCED
        chipSpeed10s.isSelected = settings.speed == UpdateSpeed.CALM

        renderWatchlist(settings.watchlist)
    }

    private fun renderWatchlist(watchlist: List<OptionItem>) {
        watchlistContainer.removeAllViews()
        if (watchlist.isEmpty()) {
            tvWatchlistEmpty.visibility = View.VISIBLE
            return
        }
        tvWatchlistEmpty.visibility = View.GONE

        val density = resources.displayMetrics.density
        watchlist.forEachIndexed { idx, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = (8 * density).toInt()
                }
                setPadding(
                    (12 * density).toInt(),
                    (9 * density).toInt(),
                    (12 * density).toInt(),
                    (9 * density).toInt()
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 8f * density
                    setColor(0xFF1D1D24.toInt())
                    setStroke((1 * density).toInt(), 0xFF2E2E38.toInt())
                }
            }

            val labelCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(this).apply {
                text = item.displayRowTitle()
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            }
            val tvSub = TextView(this).apply {
                text = item.symbol
                setTextColor(0xFF9CA3AF.toInt())
                textSize = 11.5f
            }
            labelCol.addView(tvTitle)
            labelCol.addView(tvSub)

            val btnEdit = TextView(this).apply {
                isFocusable = true
                isClickable = true
                gravity = Gravity.CENTER
                setPadding(
                    (14 * density).toInt(),
                    (7 * density).toInt(),
                    (14 * density).toInt(),
                    (7 * density).toInt()
                )
                text = "Edit"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.tv_button_text))
                setBackgroundResource(R.drawable.bg_tv_button_selector)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
                setOnClickListener {
                    showOptionDialog(editingItem = item)
                }
            }

            val btnToggle = TextView(this).apply {
                isFocusable = true
                isClickable = true
                gravity = Gravity.CENTER
                setPadding(
                    (14 * density).toInt(),
                    (7 * density).toInt(),
                    (14 * density).toInt(),
                    (7 * density).toInt()
                )
                text = if (item.enabled) "Shown (ON)" else "Hidden (OFF)"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.tv_chip_text))
                setBackgroundResource(R.drawable.bg_tv_chip_selector)
                isSelected = item.enabled
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
                setOnClickListener {
                    TickerPrefs.toggleOptionEnabled(this@MainActivity, item.symbol)
                }
            }

            val btnDelete = TextView(this).apply {
                isFocusable = true
                isClickable = true
                gravity = Gravity.CENTER
                setPadding(
                    (14 * density).toInt(),
                    (7 * density).toInt(),
                    (14 * density).toInt(),
                    (7 * density).toInt()
                )
                text = "Delete"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.tv_button_text))
                setBackgroundResource(R.drawable.bg_tv_button_selector)
                setOnClickListener {
                    TickerPrefs.removeOption(this@MainActivity, item.symbol)
                }
            }

            row.addView(labelCol)
            row.addView(btnEdit)
            row.addView(btnToggle)
            row.addView(btnDelete)
            watchlistContainer.addView(row)
        }
    }

    private fun prefetchLiveExpiries() {
        lifecycleScope.launch {
            val fetched = withContext(Dispatchers.IO) {
                DeltaApiClient.fetchLiveOptionExpiries()
            }
            if (fetched.isNotEmpty()) {
                cachedExpiries = fetched
            }
        }
    }

    private fun showOptionDialog(editingItem: OptionItem?) {
        val isEdit = editingItem != null
        val dialogView = layoutInflater.inflate(R.layout.dialog_add_option, null)
        val tvDialogTitle = dialogView.findViewById<TextView>(R.id.tvDialogTitle)
        val tvContractPreview = dialogView.findViewById<TextView>(R.id.tvContractPreview)
        val etStrike = dialogView.findViewById<EditText>(R.id.etStrike)
        val btnSelectExpiry = dialogView.findViewById<TextView>(R.id.btnSelectExpiry)
        val etExpiryDdmmyy = dialogView.findViewById<EditText>(R.id.etExpiryDdmmyy)
        val btnTypeCall = dialogView.findViewById<TextView>(R.id.btnTypeCall)
        val btnTypePut = dialogView.findViewById<TextView>(R.id.btnTypePut)
        val etEntryPrice = dialogView.findViewById<EditText>(R.id.etEntryPrice)
        val etLots = dialogView.findViewById<EditText>(R.id.etLots)
        val tvValidationError = dialogView.findViewById<TextView>(R.id.tvValidationError)
        val btnDialogCancel = dialogView.findViewById<TextView>(R.id.btnDialogCancel)
        val btnDialogSave = dialogView.findViewById<TextView>(R.id.btnDialogSave)

        tvDialogTitle.text = if (isEdit) "Edit BTC Option Contract" else "Add BTC Option Contract"
        btnDialogSave.text = if (isEdit) "Save Changes" else "Verify & Add"

        var selectedType = editingItem?.optionType ?: OptionType.CALL
        btnTypeCall.isSelected = selectedType == OptionType.CALL
        btnTypePut.isSelected = selectedType == OptionType.PUT

        if (editingItem != null) {
            etStrike.setText(editingItem.strike.toString())
            etExpiryDdmmyy.setText(editingItem.expiry)
            editingItem.entryPrice?.let { entry ->
                etEntryPrice.setText(formatEditableDouble(entry))
            }
            editingItem.lots?.let { lots ->
                etLots.setText(lots.toString())
            }
        }

        fun updatePreview() {
            val strikeStr = etStrike.text.toString().trim().ifEmpty { "----" }
            val expStr = etExpiryDdmmyy.text.toString().trim().ifEmpty { "------" }
            tvContractPreview.text = "Symbol: ${selectedType.prefix}-BTC-$strikeStr-$expStr"
        }
        updatePreview()

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                tvValidationError.visibility = View.GONE
                updatePreview()
            }
        }
        etStrike.addTextChangedListener(watcher)
        etExpiryDdmmyy.addTextChangedListener(watcher)
        etEntryPrice.addTextChangedListener(watcher)
        etLots.addTextChangedListener(watcher)

        btnTypeCall.setOnClickListener {
            selectedType = OptionType.CALL
            btnTypeCall.isSelected = true
            btnTypePut.isSelected = false
            tvValidationError.visibility = View.GONE
            updatePreview()
        }
        btnTypePut.setOnClickListener {
            selectedType = OptionType.PUT
            btnTypeCall.isSelected = false
            btnTypePut.isSelected = true
            tvValidationError.visibility = View.GONE
            updatePreview()
        }

        fun applyExpiriesList(list: List<ExpiryChoice>) {
            if (list.isEmpty()) {
                btnSelectExpiry.text = "No active expiries loaded (Enter DDMMYY below)"
            } else {
                val first = list.first()
                if (etExpiryDdmmyy.text.isNullOrBlank()) {
                    etExpiryDdmmyy.setText(first.ddmmyy)
                    btnSelectExpiry.text = "Expiry: ${first.displayLabel} (Click to change)"
                } else {
                    btnSelectExpiry.text = "Pick from ${list.size} Active BTC Expiries"
                }
            }
        }

        applyExpiriesList(cachedExpiries)
        if (cachedExpiries.isEmpty()) {
            lifecycleScope.launch {
                val loaded = withContext(Dispatchers.IO) {
                    DeltaApiClient.fetchLiveOptionExpiries()
                }
                if (loaded.isNotEmpty()) {
                    cachedExpiries = loaded
                }
                applyExpiriesList(cachedExpiries)
            }
        }

        btnSelectExpiry.setOnClickListener {
            val list = cachedExpiries
            if (list.isEmpty()) {
                etExpiryDdmmyy.requestFocus()
                return@setOnClickListener
            }
            val labels = (list.map { it.displayLabel } + "Manual DDMMYY entry").toTypedArray()
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Select BTC Option Expiry")
                .setItems(labels) { _, which ->
                    if (which < list.size) {
                        val chosen = list[which]
                        etExpiryDdmmyy.setText(chosen.ddmmyy)
                        btnSelectExpiry.text = "Expiry: ${chosen.displayLabel}"
                    } else {
                        etExpiryDdmmyy.setText("")
                        etExpiryDdmmyy.requestFocus()
                        btnSelectExpiry.text = "Manual DDMMYY mode"
                    }
                    updatePreview()
                }
                .show()
        }

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
            .setView(dialogView)
            .setCancelable(true)
            .create()

        btnDialogCancel.setOnClickListener { dialog.dismiss() }

        btnDialogSave.setOnClickListener {
            val strike = etStrike.text.toString().trim().toLongOrNull()
            val expiry = etExpiryDdmmyy.text.toString().trim()
            val rawEntry = etEntryPrice.text.toString().trim()
            val parsedEntry: Double? = if (rawEntry.isEmpty()) {
                null
            } else {
                val v = rawEntry.toDoubleOrNull()
                if (v == null || !v.isFinite() || v < 0.0) {
                    tvValidationError.text = "Enter a valid numeric Entry Price (e.g. 450.0) or leave blank."
                    tvValidationError.visibility = View.VISIBLE
                    etEntryPrice.requestFocus()
                    return@setOnClickListener
                }
                v
            }

            val rawLots = etLots.text.toString().trim()
            val parsedLots: Int? = if (rawLots.isEmpty()) {
                null
            } else {
                val lv = rawLots.toIntOrNull()
                if (lv == null || lv <= 0) {
                    tvValidationError.text = "Enter a valid whole number of Lots (e.g. 10) or leave blank."
                    tvValidationError.visibility = View.VISIBLE
                    etLots.requestFocus()
                    return@setOnClickListener
                }
                lv
            }

            if (strike == null || strike <= 0L) {
                tvValidationError.text = "Enter a valid numeric strike price (e.g. 98000)."
                tvValidationError.visibility = View.VISIBLE
                etStrike.requestFocus()
                return@setOnClickListener
            }
            if (expiry.length != 6 || !expiry.all { it.isDigit() }) {
                tvValidationError.text = "Enter a valid 6-digit DDMMYY expiry (e.g. 291226)."
                tvValidationError.visibility = View.VISIBLE
                etExpiryDdmmyy.requestFocus()
                return@setOnClickListener
            }

            val symbol = OptionItem.buildSymbol(selectedType, strike, expiry)

            // Fast path: editing Entry Price on an existing contract — save immediately with zero network wait.
            if (editingItem != null && editingItem.symbol == symbol) {
                val updated = editingItem.copy(
                    strike = strike,
                    expiry = expiry,
                    type = selectedType.prefix,
                    symbol = symbol,
                    entryPrice = parsedEntry,
                    lots = parsedLots
                )
                TickerPrefs.updateOption(this@MainActivity, editingItem.id, updated)
                Toast.makeText(
                    this@MainActivity,
                    "Updated $symbol",
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
                return@setOnClickListener
            }

            btnDialogSave.isEnabled = false
            btnDialogSave.text = "Checking..."
            tvValidationError.visibility = View.GONE

            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    DeltaApiClient.validateOptionContract(symbol)
                }
                btnDialogSave.isEnabled = true
                btnDialogSave.text = if (isEdit) "Save Changes" else "Verify & Add"

                when (result) {
                    is ContractValidationResult.Valid -> {
                        val rateLabel = if (result.isFromBestAsk) "Ask" else "Mark"
                        if (editingItem != null) {
                            val updated = editingItem.copy(
                                strike = strike,
                                expiry = expiry,
                                type = selectedType.prefix,
                                symbol = symbol,
                                entryPrice = parsedEntry,
                                lots = parsedLots
                            )
                            TickerPrefs.updateOption(this@MainActivity, editingItem.id, updated)
                            Toast.makeText(
                                this@MainActivity,
                                "Updated $symbol ($rateLabel: $${String.format(Locale.US, "%.2f", result.buyingRate)})",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            val item = OptionItem(
                                id = UUID.randomUUID().toString(),
                                strike = strike,
                                expiry = expiry,
                                type = selectedType.prefix,
                                symbol = symbol,
                                entryPrice = parsedEntry,
                                lots = parsedLots,
                                enabled = true
                            )
                            TickerPrefs.addOrEnableOption(this@MainActivity, item)
                            Toast.makeText(
                                this@MainActivity,
                                "Added $symbol ($rateLabel: $${String.format(Locale.US, "%.2f", result.buyingRate)})",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        dialog.dismiss()
                    }
                    ContractValidationResult.NotFound -> {
                        tvValidationError.text =
                            "Contract not found on Delta Exchange. Check Strike or Expiry."
                        tvValidationError.visibility = View.VISIBLE
                    }
                    is ContractValidationResult.NetworkError -> {
                        tvValidationError.text =
                            "Network error verifying contract (${result.message}). Retry."
                        tvValidationError.visibility = View.VISIBLE
                    }
                }
            }
        }

        dialog.show()
        if (isEdit) {
            etEntryPrice.requestFocus()
        } else {
            etStrike.requestFocus()
        }
    }

    private fun formatEditableDouble(value: Double): String {
        val asLong = value.toLong()
        return if (value == asLong.toDouble()) asLong.toString() else value.toString()
    }

    private fun renderRuntimeStatus(status: TickerStatus) {
        val sourceTone = when (status.activeFeed) {
            ActiveFeed.DELTA_INDIA_WS, ActiveFeed.DELTA_GLOBAL_WS -> BadgeTone.GREEN
            ActiveFeed.DELTA_REST -> BadgeTone.AMBER
            ActiveFeed.IDLE -> BadgeTone.NEUTRAL
        }
        applyBadge(badgeSource, status.activeFeed.label, sourceTone)

        val connTone = when (status.connectionState) {
            ConnectionState.CONNECTED -> BadgeTone.GREEN
            ConnectionState.CONNECTING, ConnectionState.PAUSED_STANDBY -> BadgeTone.AMBER
            ConnectionState.DISCONNECTED, ConnectionState.NO_NETWORK -> BadgeTone.RED
        }
        applyBadge(badgeConnection, status.connectionState.label, connTone)

        val tick = status.latestTick
        if (tick == null) {
            tvLivePreview.text = "BTC $--,---"
        } else {
            val pct = tick.change30mPercent
            val diffUsd = tick.change30mDiffUsd
            val pctText = when {
                pct == null || diffUsd == null -> "  —"
                diffUsd >= 0.0 -> String.format(
                    Locale.US,
                    "  ▲ +%.2f%% (+$%s)",
                    kotlin.math.abs(pct),
                    diffFormat.format(kotlin.math.abs(diffUsd))
                )
                else -> String.format(
                    Locale.US,
                    "  ▼ -%.2f%% (-$%s)",
                    kotlin.math.abs(pct),
                    diffFormat.format(kotlin.math.abs(diffUsd))
                )
            }
            tvLivePreview.text = "BTC ${priceFormat.format(tick.priceUsd)}$pctText"
        }
    }

    private fun refreshSystemBadges() {
        val canOverlay = TickerPrefs.canDrawOverlays(this)
        applyBadge(
            badgeOverlay,
            if (canOverlay) "GRANTED" else "MISSING",
            if (canOverlay) BadgeTone.GREEN else BadgeTone.RED
        )
        btnOverlayPermission.visibility = View.VISIBLE
        btnOverlayPermission.text =
            if (canOverlay) "Overlay Settings (Granted)" else "Grant Overlay Permission"

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val isBatteryExempt = pm.isIgnoringBatteryOptimizations(packageName)
        applyBadge(
            badgeBattery,
            if (isBatteryExempt) "EXEMPT" else "OPTIMIZED",
            if (isBatteryExempt) BadgeTone.GREEN else BadgeTone.RED
        )
        btnBatteryExemption.visibility = View.VISIBLE
        btnBatteryExemption.text =
            if (isBatteryExempt) "Battery Exempt (Active)" else "Disable Battery Optimization"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            btnNotificationPermission.visibility = View.VISIBLE
            val notifGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            btnNotificationPermission.text =
                if (notifGranted) "Notifications (Granted)" else "Grant Notification Access"
        } else {
            btnNotificationPermission.visibility = View.GONE
        }
    }

    private fun updateUsdInrRate(rate: Double) {
        TickerPrefs.update(this) { it.copy(usdInrRate = rate) }
    }

    private fun showCustomUsdInrDialog() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
            hint = "e.g. 85.0"
            setText(formatEditableDouble(TickerPrefs.load(this@MainActivity).usdInrRate))
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF6B7280.toInt())
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Custom USD / INR Rate")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val v = input.text.toString().trim().toDoubleOrNull()
                if (v != null && v.isFinite() && v > 0.0) {
                    updateUsdInrRate(v)
                } else {
                    Toast.makeText(this, "Enter a valid positive rate (e.g. 85.0)", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun updateChartBg(style: ChartBgStyle) {
        TickerPrefs.update(this) { it.copy(chartBgStyle = style) }
    }

    private fun updateChartSize(size: ChartSize) {
        TickerPrefs.update(this) { it.copy(chartSize = size) }
    }

    private fun updateAodBrightness(percent: Int) {
        TickerPrefs.update(this) { it.copy(aodBrightnessPercent = percent) }
    }

    private fun updateCorner(corner: CornerPosition) {
        TickerPrefs.update(this) { it.copy(corner = corner) }
    }

    private fun updateScale(scale: WidgetScale) {
        TickerPrefs.update(this) { it.copy(scale = scale) }
    }

    private fun updateOpacity(opacity: OpacityLevel) {
        TickerPrefs.update(this) { it.copy(opacity = opacity) }
    }

    private fun updateSpeed(speed: UpdateSpeed) {
        TickerPrefs.update(this) { it.copy(speed = speed) }
    }

    private fun startTickerService() {
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, TickerOverlayService::class.java)
            )
        }.onFailure {
            Toast.makeText(this, "Could not start service: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopTickerService() {
        runCatching {
            val stopIntent = Intent(this, TickerOverlayService::class.java).apply {
                action = TickerOverlayService.ACTION_STOP
            }
            startService(stopIntent)
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }.onFailure {
            val fallback = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
            runCatching { startActivity(fallback) }.onFailure {
                Toast.makeText(
                    this,
                    "TV settings screen unavailable; use ADB: appops set $packageName SYSTEM_ALERT_WINDOW allow",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun requestBatteryExemption() {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }.onFailure {
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            runCatching { startActivity(fallback) }.onFailure {
                Toast.makeText(
                    this,
                    "Use ADB: dumpsys deviceidle whitelist +$packageName",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(this, "Notification permission already granted", Toast.LENGTH_SHORT)
                    .show()
            } else {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun applyTogglePill(target: TextView, enabled: Boolean) {
        applyBadge(
            target,
            if (enabled) "ON" else "OFF",
            if (enabled) BadgeTone.GREEN else BadgeTone.NEUTRAL
        )
    }

    private fun applyBadge(target: TextView, text: String, tone: BadgeTone) {
        val bgRes = when (tone) {
            BadgeTone.GREEN -> R.color.badge_green_bg
            BadgeTone.RED -> R.color.badge_red_bg
            BadgeTone.AMBER -> R.color.badge_amber_bg
            BadgeTone.NEUTRAL -> R.color.badge_neutral_bg
        }
        val fgRes = when (tone) {
            BadgeTone.GREEN -> R.color.badge_green_fg
            BadgeTone.RED -> R.color.badge_red_fg
            BadgeTone.AMBER -> R.color.badge_amber_fg
            BadgeTone.NEUTRAL -> R.color.badge_neutral_fg
        }

        target.text = text
        target.setTextColor(ContextCompat.getColor(this, fgRes))
        target.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 6f * resources.displayMetrics.density
            setColor(ContextCompat.getColor(this@MainActivity, bgRes))
        }
    }

    private enum class BadgeTone {
        GREEN,
        RED,
        AMBER,
        NEUTRAL
    }
}
