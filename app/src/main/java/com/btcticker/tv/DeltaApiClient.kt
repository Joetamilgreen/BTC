package com.btcticker.tv

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Reader
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

sealed interface ContractValidationResult {
    data class Valid(val buyingRate: Double, val isFromBestAsk: Boolean) : ContractValidationResult
    data object NotFound : ContractValidationResult
    data class NetworkError(val message: String) : ContractValidationResult
}

data class DeltaTickerPayload(
    val symbol: String,
    val priceUsd: Double,
    val isFromBestAsk: Boolean = false
)

data class DeltaCandleUpdate(
    val symbol: String,
    val candle: Candle
)

object DeltaApiClient {

    const val REST_INDIA_BASE = "https://api.india.delta.exchange"
    const val REST_GLOBAL_BASE = "https://api.delta.exchange"
    const val WS_INDIA_URL = "wss://socket.india.delta.exchange"
    const val WS_GLOBAL_URL = "wss://socket.delta.exchange"
    const val BTC_SYMBOL = "BTCUSD"
    const val PING_PAYLOAD = """{"type":"ping"}"""

    private val REST_BASES = listOf(REST_INDIA_BASE, REST_GLOBAL_BASE)

    /**
     * Single shared OkHttpClient singleton for the entire process.
     * Configured for persistent WebSockets with 15s keepalive ping and infinite read timeout.
     */
    val wsHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(15, TimeUnit.SECONDS)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Lightweight derived client sharing the exact same connection pool & dispatcher as [wsHttpClient]
     * with a bounded read timeout for background REST calls.
     */
    val restHttpClient: OkHttpClient by lazy {
        wsHttpClient.newBuilder()
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Single combined initial WebSocket subscription payload:
     * - v2/ticker for BTCUSD + all enabled option symbols
     * - candlestick_1m for BTCUSD
     */
    fun buildInitialSubscribePayload(optionSymbols: List<String>): String {
        val tickerSymbols = JSONArray()
        (listOf(BTC_SYMBOL) + optionSymbols).distinct().forEach { tickerSymbols.put(it) }

        val tickerChannel = JSONObject()
            .put("name", "v2/ticker")
            .put("symbols", tickerSymbols)

        val candleSymbols = JSONArray().put(BTC_SYMBOL)
        val candleChannel = JSONObject()
            .put("name", "candlestick_1m")
            .put("symbols", candleSymbols)

        val channels = JSONArray()
            .put(tickerChannel)
            .put(candleChannel)

        return JSONObject()
            .put("type", "subscribe")
            .put("payload", JSONObject().put("channels", channels))
            .toString()
    }

    fun buildTickerSubscribePayload(symbols: List<String>): String =
        buildSingleChannelMessage("subscribe", "v2/ticker", symbols)

    fun buildTickerUnsubscribePayload(symbols: List<String>): String =
        buildSingleChannelMessage("unsubscribe", "v2/ticker", symbols)

    private fun buildSingleChannelMessage(
        type: String,
        channelName: String,
        symbols: List<String>
    ): String {
        val symArray = JSONArray()
        symbols.distinct().forEach { symArray.put(it) }
        val channel = JSONObject()
            .put("name", channelName)
            .put("symbols", symArray)
        return JSONObject()
            .put("type", type)
            .put("payload", JSONObject().put("channels", JSONArray().put(channel)))
            .toString()
    }

    fun fetchTicker(symbol: String, client: OkHttpClient = restHttpClient): DeltaTickerPayload? {
        val encoded = URLEncoder.encode(symbol, "UTF-8")
        for (base in REST_BASES) {
            val url = "$base/v2/tickers/$encoded"
            val result = executeGet(client, url) ?: continue
            val parsed = parseTickerEnvelope(result, symbol)
            if (parsed != null) return parsed
        }
        return null
    }

    fun validateOptionContract(
        symbol: String,
        client: OkHttpClient = restHttpClient
    ): ContractValidationResult {
        val encoded = URLEncoder.encode(symbol, "UTF-8")
        var hadReachableResponse = false
        var lastError = "Unable to reach Delta Exchange API"
        for (base in REST_BASES) {
            val request = Request.Builder().url("$base/v2/tickers/$encoded").build()
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.code == 404) {
                        hadReachableResponse = true
                    } else if (response.isSuccessful) {
                        hadReachableResponse = true
                        val parsed = parseTickerEnvelope(body, symbol)
                        if (parsed != null) {
                            return ContractValidationResult.Valid(parsed.priceUsd, parsed.isFromBestAsk)
                        }
                        val json = runCatching { JSONObject(body) }.getOrNull()
                        if (json != null && !json.optBoolean("success", true)) {
                            return ContractValidationResult.NotFound
                        }
                    } else if (response.code in 400..499) {
                        return ContractValidationResult.NotFound
                    } else {
                        lastError = "HTTP ${response.code}"
                    }
                }
            } catch (e: Exception) {
                lastError = e.message ?: "Connection failed"
            }
        }
        return if (hadReachableResponse) {
            ContractValidationResult.NotFound
        } else {
            ContractValidationResult.NetworkError(lastError)
        }
    }

    fun fetch1mCandles(
        symbol: String,
        lookbackMinutes: Int = 40,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        client: OkHttpClient = restHttpClient
    ): List<Candle> {
        val startSec = nowSec - (lookbackMinutes.toLong() * 60L)
        val encoded = URLEncoder.encode(symbol, "UTF-8")
        for (base in REST_BASES) {
            val url = "$base/v2/history/candles?resolution=1m&symbol=$encoded&start=$startSec&end=$nowSec"
            val body = executeGet(client, url) ?: continue
            val candles = parseCandlesResponse(body)
            if (candles.isNotEmpty()) return candles
        }
        return emptyList()
    }

    fun fetchLiveOptionExpiries(client: OkHttpClient = restHttpClient): List<ExpiryChoice> {
        val path = "/v2/products?contract_types=call_options,put_options&underlying_asset_symbols=BTC&states=live"
        for (base in REST_BASES) {
            val request = Request.Builder().url("$base$path").build()
            try {
                val expiries = client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use emptyList()
                    val stream = response.body?.charStream() ?: return@use emptyList()
                    parseExpiriesFromProductsStream(stream)
                }
                if (expiries.isNotEmpty()) return expiries
            } catch (_: Exception) {
                // Fall back to global Delta Exchange endpoint.
            }
        }
        return emptyList()
    }

    internal fun parseTickerEnvelope(jsonText: String, fallbackSymbol: String): DeltaTickerPayload? {
        return runCatching {
            val root = JSONObject(jsonText)
            if (!root.optBoolean("success", false)) return null
            val result = root.optJSONObject("result") ?: return null
            parseTickerObject(result, fallbackSymbol)
        }.getOrNull()
    }

    internal fun parseWsTickerMessage(jsonText: String): DeltaTickerPayload? {
        return runCatching {
            val json = JSONObject(jsonText)
            if (json.optString("type") != "v2/ticker") return null
            val symbol = json.optString("symbol", "").trim()
            if (symbol.isEmpty()) return null
            parseTickerObject(json, symbol)
        }.getOrNull()
    }

    internal fun parseWsCandleMessage(jsonText: String): DeltaCandleUpdate? {
        return runCatching {
            val json = JSONObject(jsonText)
            if (json.optString("type") != "candlestick_1m") return null
            val symbol = json.optString("symbol", "").trim()
            if (symbol.isEmpty()) return null
            val open = json.parsePositiveDoubleOrNull("open") ?: return null
            val high = json.parsePositiveDoubleOrNull("high") ?: return null
            val low = json.parsePositiveDoubleOrNull("low") ?: return null
            val close = json.parsePositiveDoubleOrNull("close") ?: return null
            val rawStart = when {
                json.has("candle_start_time") && !json.isNull("candle_start_time") ->
                    json.optLong("candle_start_time", -1L)
                json.has("time") && !json.isNull("time") ->
                    json.optLong("time", -1L)
                else -> -1L
            }
            if (rawStart <= 0L) return null
            val timeSec = when {
                rawStart > 1_000_000_000_000_000L -> rawStart / 1_000_000L // microseconds
                rawStart > 1_000_000_000_000L -> rawStart / 1_000L         // milliseconds
                else -> rawStart                                           // seconds
            }
            val minuteBucket = (timeSec / 60L) * 60L
            DeltaCandleUpdate(
                symbol = symbol,
                candle = Candle(
                    timeSec = minuteBucket,
                    open = open,
                    high = maxOf(high, open, close),
                    low = minOf(low, open, close),
                    close = close
                )
            )
        }.getOrNull()
    }

    private fun parseTickerObject(obj: JSONObject, fallbackSymbol: String): DeltaTickerPayload? {
        val symbol = obj.optString("symbol", fallbackSymbol).ifBlank { fallbackSymbol }
        if (isOptionSymbol(symbol)) {
            // Options Buying Rate strictly comes from quotes.best_ask (or top-level best_ask).
            // Fall back to mark_price ONLY if best_ask is missing, null, or <= 0.0.
            // Never use best_bid or close for options.
            val quotesAsk = obj.optJSONObject("quotes")?.parsePositiveDoubleOrNull("best_ask")
            val topLevelAsk = obj.parsePositiveDoubleOrNull("best_ask")
            val bestAsk = quotesAsk ?: topLevelAsk
            if (bestAsk != null) {
                return DeltaTickerPayload(symbol = symbol, priceUsd = bestAsk, isFromBestAsk = true)
            }
            val markFallback = obj.parsePositiveDoubleOrNull("mark_price") ?: return null
            return DeltaTickerPayload(symbol = symbol, priceUsd = markFallback, isFromBestAsk = false)
        } else {
            val btcPrice = obj.parsePositiveDoubleOrNull("close")
                ?: obj.parsePositiveDoubleOrNull("mark_price")
                ?: return null
            return DeltaTickerPayload(symbol = symbol, priceUsd = btcPrice, isFromBestAsk = false)
        }
    }

    internal fun parseCandlesResponse(jsonText: String): List<Candle> {
        return runCatching {
            val root = JSONObject(jsonText)
            if (!root.optBoolean("success", false)) return emptyList()
            val arr = root.optJSONArray("result") ?: return emptyList()
            val list = ArrayList<Candle>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val timeSec = item.optLong("time", -1L)
                val open = item.parsePositiveDoubleOrNull("open") ?: continue
                val high = item.parsePositiveDoubleOrNull("high") ?: continue
                val low = item.parsePositiveDoubleOrNull("low") ?: continue
                val close = item.parsePositiveDoubleOrNull("close") ?: continue
                if (timeSec > 0L) {
                    list.add(Candle(timeSec = (timeSec / 60L) * 60L, open = open, high = high, low = low, close = close))
                }
            }
            // Delta Exchange returns newest candles first; sort ascending by time.
            list.sortBy { it.timeSec }
            list
        }.getOrDefault(emptyList())
    }

    internal fun computeChange30m(
        candlesAscending: List<Candle>,
        currentPrice: Double,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): Change30m? {
        if (candlesAscending.isEmpty() || !currentPrice.isFinite() || currentPrice <= 0.0) {
            return null
        }
        val targetSec = nowSec - (30L * 60L)
        val oldest = candlesAscending.first()
        val refPrice = if (oldest.timeSec > targetSec + 120L) {
            oldest.open
        } else {
            val closest = candlesAscending.minByOrNull { abs(it.timeSec - targetSec) } ?: oldest
            closest.close
        }
        if (refPrice <= 0.0 || !refPrice.isFinite()) return null
        val diff30m = currentPrice - refPrice
        val pct30m = (diff30m / refPrice) * 100.0
        return Change30m(percent = pct30m, diffUsd = diff30m)
    }

    internal fun computeChange30mPercent(
        candlesAscending: List<Candle>,
        currentPrice: Double,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): Double? = computeChange30m(candlesAscending, currentPrice, nowSec)?.percent

    internal fun mergeCandleUpdate(
        candlesAscending: List<Candle>,
        update: Candle
    ): List<Candle> {
        if (candlesAscending.isEmpty()) return listOf(update)
        val mutable = candlesAscending.toMutableList()
        val last = mutable.last()
        when {
            update.timeSec > last.timeSec -> {
                mutable.add(update)
                if (mutable.size > 40) {
                    mutable.removeAt(0)
                }
            }
            update.timeSec == last.timeSec -> {
                mutable[mutable.lastIndex] = update
            }
            else -> {
                val idx = mutable.indexOfFirst { it.timeSec == update.timeSec }
                if (idx >= 0) mutable[idx] = update
            }
        }
        return mutable
    }

    internal fun applyLiveTickToCandles(
        candlesAscending: List<Candle>,
        livePrice: Double,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): List<Candle> {
        if (!livePrice.isFinite() || livePrice <= 0.0) return candlesAscending
        val minuteBucket = (nowSec / 60L) * 60L
        if (candlesAscending.isEmpty()) {
            return listOf(Candle(minuteBucket, livePrice, livePrice, livePrice, livePrice))
        }
        val mutable = candlesAscending.toMutableList()
        val last = mutable.last()
        if (minuteBucket <= last.timeSec) {
            mutable[mutable.lastIndex] = last.copy(
                high = maxOf(last.high, livePrice),
                low = minOf(last.low, livePrice),
                close = livePrice
            )
        } else {
            mutable.add(
                Candle(
                    timeSec = minuteBucket,
                    open = last.close,
                    high = maxOf(last.close, livePrice),
                    low = minOf(last.close, livePrice),
                    close = livePrice
                )
            )
            if (mutable.size > 40) {
                mutable.removeAt(0)
            }
        }
        return mutable
    }

    internal fun parseExpiriesFromProductsStream(charReader: Reader): List<ExpiryChoice> {
        val rawExpiries = LinkedHashSet<String>()
        BufferedReader(charReader, 16 * 1024).use { reader ->
            var ch = reader.read()
            while (ch != -1) {
                if (ch == '"'.code) {
                    val key = readJsonString(reader)
                    if (key == "symbol") {
                        var next = skipJsonWhitespace(reader)
                        if (next == ':'.code) {
                            next = skipJsonWhitespace(reader)
                            if (next == '"'.code) {
                                val sym = readJsonString(reader)
                                extractExpiryDdmmyy(sym)?.let { rawExpiries.add(it) }
                            } else {
                                ch = next
                                continue
                            }
                        } else {
                            ch = next
                            continue
                        }
                    }
                }
                ch = reader.read()
            }
        }
        return sortExpiryChoices(rawExpiries)
    }

    private fun readJsonString(reader: BufferedReader): String {
        val sb = StringBuilder(24)
        var ch = reader.read()
        while (ch != -1) {
            when (ch) {
                '\\'.code -> {
                    val esc = reader.read()
                    if (esc == -1) break
                    sb.append(esc.toChar())
                }
                '"'.code -> return sb.toString()
                else -> sb.append(ch.toChar())
            }
            ch = reader.read()
        }
        return sb.toString()
    }

    private fun skipJsonWhitespace(reader: BufferedReader): Int {
        var ch = reader.read()
        while (ch != -1 && (ch == ' '.code || ch == '\n'.code || ch == '\r'.code || ch == '\t'.code)) {
            ch = reader.read()
        }
        return ch
    }

    internal fun extractExpiryDdmmyy(symbol: String): String? {
        val parts = symbol.split('-')
        if (parts.size != 4) return null
        if (parts[0] != "C" && parts[0] != "P") return null
        if (parts[1] != "BTC") return null
        val ddmmyy = parts[3]
        return if (ddmmyy.length == 6 && ddmmyy.all { it.isDigit() }) ddmmyy else null
    }

    internal fun sortExpiryChoices(expiries: Iterable<String>): List<ExpiryChoice> {
        val parser = SimpleDateFormat("ddMMyy", Locale.US).apply { isLenient = false }
        val formatter = SimpleDateFormat("dd MMM yy", Locale.US)
        return expiries.distinct()
            .mapNotNull { code ->
                runCatching {
                    val date = parser.parse(code) ?: return@runCatching null
                    date.time to ExpiryChoice(code, "${formatter.format(date)} ($code)")
                }.getOrNull()
            }
            .sortedBy { it.first }
            .map { it.second }
    }

    internal fun isOptionSymbol(symbol: String): Boolean =
        symbol.startsWith("C-BTC-") || symbol.startsWith("P-BTC-")

    private fun executeGet(client: OkHttpClient, url: String): String? {
        val request = Request.Builder().url(url).build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        }.getOrNull()
    }

    private fun JSONObject.parsePositiveDoubleOrNull(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val raw = optString(key, "").trim()
        if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return null
        return raw.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    }
}
