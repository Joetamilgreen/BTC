package com.btcticker.tv

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class ActiveFeed(val label: String) {
    IDLE("IDLE"),
    DELTA_INDIA_WS("DELTA INDIA WS"),
    DELTA_GLOBAL_WS("DELTA GLOBAL WS"),
    DELTA_REST("DELTA REST")
}

enum class ConnectionState(val label: String) {
    DISCONNECTED("DISCONNECTED"),
    CONNECTING("CONNECTING"),
    CONNECTED("CONNECTED"),
    PAUSED_STANDBY("STANDBY"),
    NO_NETWORK("OFFLINE")
}

enum class OptionType(val prefix: String, val shortLabel: String) {
    CALL("C", "CE"),
    PUT("P", "PE");

    companion object {
        fun fromPrefix(prefix: String?): OptionType =
            if (prefix.equals("P", ignoreCase = true)) PUT else CALL
    }
}

data class Candle(
    val timeSec: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double
)

data class ExpiryChoice(
    val ddmmyy: String,
    val displayLabel: String
)

data class OptionItem(
    val id: String,
    val strike: Long,
    val expiry: String,
    val type: String,
    val symbol: String,
    val entryPrice: Double? = null,
    val enabled: Boolean = true
) {
    val optionType: OptionType
        get() = OptionType.fromPrefix(type)

    fun shortExpiry(): String = formatDdmmyyShort(expiry)

    fun displayRowTitle(): String {
        val base = "$strike ${optionType.shortLabel} • ${formatDdmmyyWithYear(expiry)}"
        val entry = entryPrice
        return if (entry != null && entry.isFinite()) {
            "$base • Entry: ${formatEntryUsd(entry)}"
        } else {
            "$base • Entry: —"
        }
    }

    fun overlayLabel(showExpiry: Boolean): String =
        if (showExpiry) "$strike ${optionType.shortLabel} ${shortExpiry()}"
        else "$strike ${optionType.shortLabel}"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("strike", strike)
        put("expiry", expiry)
        put("type", optionType.prefix)
        put("symbol", symbol)
        if (entryPrice != null && entryPrice.isFinite()) {
            put("entryPrice", entryPrice)
        } else {
            put("entryPrice", JSONObject.NULL)
        }
        put("enabled", enabled)
    }

    companion object {
        private val entryWholeFmt = DecimalFormat("$#,##0.0", DecimalFormatSymbols(Locale.US))
        private val entrySmallFmt = DecimalFormat("$0.00", DecimalFormatSymbols(Locale.US))

        fun buildSymbol(type: OptionType, strike: Long, expiryDdmmyy: String): String =
            "${type.prefix}-BTC-$strike-$expiryDdmmyy"

        fun formatEntryUsd(value: Double): String =
            if (value >= 10.0) entryWholeFmt.format(value) else entrySmallFmt.format(value)

        fun fromJson(obj: JSONObject): OptionItem? {
            val strike = obj.optLong("strike", -1L).let { parsed ->
                if (parsed > 0L) parsed else obj.optString("strike", "").trim().toLongOrNull() ?: -1L
            }
            val expiry = obj.optString("expiry", "").trim()
            val optType = OptionType.fromPrefix(obj.optString("type", "C"))
            if (strike <= 0L || expiry.length != 6) return null
            val symbol = obj.optString("symbol", "").ifBlank { buildSymbol(optType, strike, expiry) }
            val id = obj.optString("id", "").ifBlank { symbol }
            val entryPrice = if (obj.has("entryPrice") && !obj.isNull("entryPrice")) {
                val raw = obj.optString("entryPrice", "").trim()
                raw.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
            } else {
                null
            }
            val enabled = obj.optBoolean("enabled", true)
            return OptionItem(
                id = id,
                strike = strike,
                expiry = expiry,
                type = optType.prefix,
                symbol = symbol,
                entryPrice = entryPrice,
                enabled = enabled
            )
        }

        fun serializeList(list: List<OptionItem>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun deserializeList(raw: String?): List<OptionItem> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        fromJson(obj)?.let { add(it) }
                    }
                }
            }.getOrDefault(emptyList())
        }

        fun formatDdmmyyShort(ddmmyy: String): String {
            return runCatching {
                val inFmt = SimpleDateFormat("ddMMyy", Locale.US).apply { isLenient = false }
                val outFmt = SimpleDateFormat("d MMM", Locale.US)
                val date = inFmt.parse(ddmmyy) ?: return ddmmyy
                outFmt.format(date)
            }.getOrDefault(ddmmyy)
        }

        fun formatDdmmyyWithYear(ddmmyy: String): String {
            return runCatching {
                val inFmt = SimpleDateFormat("ddMMyy", Locale.US).apply { isLenient = false }
                val outFmt = SimpleDateFormat("dd MMM yy", Locale.US)
                val date = inFmt.parse(ddmmyy) ?: return ddmmyy
                outFmt.format(date)
            }.getOrDefault(ddmmyy)
        }
    }
}

data class OptionQuote(
    val item: OptionItem,
    val buyingRate: Double?,
    val diffAmount: Double?,
    val isFromBestAsk: Boolean,
    val timestampMs: Long
)

data class PriceTick(
    val priceUsd: Double,
    val change30mPercent: Double?,
    val feed: ActiveFeed,
    val timestampMs: Long
)

data class TickerStatus(
    val activeFeed: ActiveFeed = ActiveFeed.IDLE,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val latestTick: PriceTick? = null,
    val candles: List<Candle> = emptyList(),
    val optionQuotes: List<OptionQuote> = emptyList(),
    val isOverlayVisible: Boolean = false
)

/**
 * Thread-safe market snapshot holder for the zero-jank UI coalescer.
 * Writers on Dispatchers.IO publish snapshots and flip [overlayDirty];
 * OverlayController's main-thread loop reads only when dirty.
 */
object TickerRuntimeState {
    private val _status = MutableStateFlow(TickerStatus())
    val status: StateFlow<TickerStatus> = _status.asStateFlow()

    val latestSnapshot = AtomicReference(TickerStatus())
    val overlayDirty = AtomicBoolean(false)

    fun publishMarketSnapshot(transform: (TickerStatus) -> TickerStatus) {
        while (true) {
            val prev = latestSnapshot.get()
            val next = transform(prev)
            if (latestSnapshot.compareAndSet(prev, next)) {
                overlayDirty.set(true)
                _status.value = next
                return
            }
        }
    }

    fun update(transform: (TickerStatus) -> TickerStatus) {
        publishMarketSnapshot(transform)
    }

    fun consumeOverlaySnapshotIfDirty(): TickerStatus? =
        if (overlayDirty.compareAndSet(true, false)) latestSnapshot.get() else null
}
