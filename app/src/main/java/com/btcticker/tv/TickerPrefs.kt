package com.btcticker.tv

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CornerPosition(val key: String, val gravity: Int) {
    TOP_RIGHT("top_right", Gravity.TOP or Gravity.END),
    TOP_LEFT("top_left", Gravity.TOP or Gravity.START),
    BOTTOM_RIGHT("bottom_right", Gravity.BOTTOM or Gravity.END),
    BOTTOM_LEFT("bottom_left", Gravity.BOTTOM or Gravity.START);

    companion object {
        fun fromKey(key: String?): CornerPosition =
            entries.firstOrNull { it.key == key } ?: TOP_RIGHT
    }
}

enum class WidgetScale(val key: String, val factor: Float) {
    SMALL("small", 0.80f),
    MEDIUM("medium", 1.00f),
    LARGE("large", 1.25f);

    companion object {
        fun fromKey(key: String?): WidgetScale =
            entries.firstOrNull { it.key == key } ?: MEDIUM
    }
}

enum class OpacityLevel(val percent: Int, val alphaByte: Int) {
    P0(0, 0x00),
    P30(30, 0x4D),
    P60(60, 0x99),
    P80(80, 0xCC),
    P100(100, 0xFF);

    companion object {
        fun fromPercent(percent: Int): OpacityLevel =
            entries.firstOrNull { it.percent == percent } ?: P80
    }
}

enum class UpdateSpeed(val intervalMs: Long) {
    REALTIME(500L),
    BALANCED(1_000L),
    CALM(3_000L);

    companion object {
        fun fromInterval(intervalMs: Long): UpdateSpeed =
            entries.firstOrNull { it.intervalMs == intervalMs } ?: REALTIME
    }
}

enum class ChartBgStyle(val key: String, val alphaByte: Int) {
    TRANSPARENT("transparent", 0x00),
    SEMI_DARK("semi_dark", 0x73),
    SOLID_DARK("solid_dark", 0xD9);

    companion object {
        fun fromKey(key: String?): ChartBgStyle =
            entries.firstOrNull { it.key == key } ?: TRANSPARENT
    }
}

enum class ChartSize(val key: String, val widthDp: Float, val heightDp: Float) {
    SMALL("small", 160f, 65f),
    MEDIUM("medium", 220f, 95f),
    LARGE("large", 300f, 135f);

    companion object {
        fun fromKey(key: String?): ChartSize =
            entries.firstOrNull { it.key == key } ?: MEDIUM
    }
}

data class TickerSettings(
    val enabled: Boolean = false,
    val autoStart: Boolean = true,
    val keepScreenOn: Boolean = false,
    val aodShowClock: Boolean = true,
    val aodBrightnessPercent: Int = 40,
    val burnInProtection: Boolean = true,
    val corner: CornerPosition = CornerPosition.TOP_RIGHT,
    val scale: WidgetScale = WidgetScale.MEDIUM,
    val opacity: OpacityLevel = OpacityLevel.P80,
    val speed: UpdateSpeed = UpdateSpeed.REALTIME,
    val showCandleChart: Boolean = true,
    val chartBgStyle: ChartBgStyle = ChartBgStyle.TRANSPARENT,
    val chartSize: ChartSize = ChartSize.MEDIUM,
    val watchlist: List<OptionItem> = emptyList()
)

object TickerPrefs {
    private const val PREFS_NAME = "btc_tv_ticker_prefs"
    private const val KEY_ENABLED = "ticker_enabled"
    private const val KEY_AUTO_START = "auto_start_boot"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_AOD_SHOW_CLOCK = "aod_show_clock"
    private const val KEY_AOD_BRIGHTNESS = "aod_brightness_pct"
    private const val KEY_BURN_IN_PROTECTION = "burn_in_protection"
    private const val KEY_CORNER = "corner_position"
    private const val KEY_SCALE = "widget_scale"
    private const val KEY_OPACITY = "background_opacity"
    private const val KEY_SPEED = "update_speed_ms"
    private const val KEY_SHOW_CHART = "show_candle_chart"
    private const val KEY_CHART_BG = "chart_bg_style"
    private const val KEY_CHART_SIZE = "chart_size"
    private const val KEY_WATCHLIST = "options_watchlist_json"

    private val _settingsFlow = MutableStateFlow<TickerSettings?>(null)
    val settingsFlow: StateFlow<TickerSettings?> = _settingsFlow.asStateFlow()

    fun canDrawOverlays(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }

    private fun prefs(context: Context): SharedPreferences {
        // Use device-protected storage so Direct Boot (LOCKED_BOOT_COMPLETED) reads safely.
        val storageContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.createDeviceProtectedStorageContext()
        } else {
            context
        }
        return storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun load(context: Context): TickerSettings {
        val p = prefs(context)
        val loaded = TickerSettings(
            enabled = p.getBoolean(KEY_ENABLED, false),
            autoStart = p.getBoolean(KEY_AUTO_START, true),
            keepScreenOn = p.getBoolean(KEY_KEEP_SCREEN_ON, false),
            aodShowClock = p.getBoolean(KEY_AOD_SHOW_CLOCK, true),
            aodBrightnessPercent = p.getInt(KEY_AOD_BRIGHTNESS, 40),
            burnInProtection = p.getBoolean(KEY_BURN_IN_PROTECTION, true),
            corner = CornerPosition.fromKey(p.getString(KEY_CORNER, CornerPosition.TOP_RIGHT.key)),
            scale = WidgetScale.fromKey(p.getString(KEY_SCALE, WidgetScale.MEDIUM.key)),
            opacity = OpacityLevel.fromPercent(p.getInt(KEY_OPACITY, OpacityLevel.P80.percent)),
            speed = UpdateSpeed.fromInterval(p.getLong(KEY_SPEED, UpdateSpeed.REALTIME.intervalMs)),
            showCandleChart = p.getBoolean(KEY_SHOW_CHART, true),
            chartBgStyle = ChartBgStyle.fromKey(
                p.getString(KEY_CHART_BG, ChartBgStyle.TRANSPARENT.key)
            ),
            chartSize = ChartSize.fromKey(p.getString(KEY_CHART_SIZE, ChartSize.MEDIUM.key)),
            watchlist = OptionItem.deserializeList(p.getString(KEY_WATCHLIST, null))
        )
        _settingsFlow.value = loaded
        return loaded
    }

    fun update(context: Context, transform: (TickerSettings) -> TickerSettings): TickerSettings {
        val current = _settingsFlow.value ?: load(context)
        val updated = transform(current)
        prefs(context).edit()
            .putBoolean(KEY_ENABLED, updated.enabled)
            .putBoolean(KEY_AUTO_START, updated.autoStart)
            .putBoolean(KEY_KEEP_SCREEN_ON, updated.keepScreenOn)
            .putBoolean(KEY_AOD_SHOW_CLOCK, updated.aodShowClock)
            .putInt(KEY_AOD_BRIGHTNESS, updated.aodBrightnessPercent)
            .putBoolean(KEY_BURN_IN_PROTECTION, updated.burnInProtection)
            .putString(KEY_CORNER, updated.corner.key)
            .putString(KEY_SCALE, updated.scale.key)
            .putInt(KEY_OPACITY, updated.opacity.percent)
            .putLong(KEY_SPEED, updated.speed.intervalMs)
            .putBoolean(KEY_SHOW_CHART, updated.showCandleChart)
            .putString(KEY_CHART_BG, updated.chartBgStyle.key)
            .putString(KEY_CHART_SIZE, updated.chartSize.key)
            .putString(KEY_WATCHLIST, OptionItem.serializeList(updated.watchlist))
            .apply()
        _settingsFlow.value = updated
        return updated
    }

    fun addOrEnableOption(context: Context, item: OptionItem): TickerSettings {
        return update(context) { current ->
            val filtered = current.watchlist.filterNot { it.symbol == item.symbol || it.id == item.id }
            current.copy(watchlist = filtered + item.copy(enabled = true))
        }
    }

    fun updateOption(context: Context, originalId: String, updatedItem: OptionItem): TickerSettings {
        return update(context) { current ->
            val deduped = current.watchlist.filterNot {
                it.id != originalId && it.symbol == updatedItem.symbol
            }
            val replaced = deduped.map {
                if (it.id == originalId) updatedItem else it
            }
            current.copy(watchlist = replaced)
        }
    }

    fun toggleOptionEnabled(context: Context, symbol: String): TickerSettings {
        return update(context) { current ->
            val updatedList = current.watchlist.map {
                if (it.symbol == symbol) it.copy(enabled = !it.enabled) else it
            }
            current.copy(watchlist = updatedList)
        }
    }

    fun removeOption(context: Context, symbol: String): TickerSettings {
        return update(context) { current ->
            current.copy(watchlist = current.watchlist.filterNot { it.symbol == symbol })
        }
    }
}
