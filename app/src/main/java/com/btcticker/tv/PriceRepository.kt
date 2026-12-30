package com.btcticker.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap

/**
 * High-speed Realtime Data Engine using a single shared OkHttpClient singleton:
 * - Persistent Delta Exchange WebSocket (v2/ticker + candlestick_1m)
 * - 15s app-level ping heartbeat + 5s stale watchdog (>12s idle -> force reconnect)
 * - Fast capped reconnect backoff (1s -> 2s -> 3s -> max 5s)
 * - Dynamic subscribe/unsubscribe without tearing down active socket
 * - Background REST only: initial 40m bootstrap, 60s drift sync, emergency 3s fallback only if WS down >6s
 */
class PriceRepository(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var isStarted = false

    @Volatile
    private var isStandby = false

    @Volatile
    private var enabledOptions: List<OptionItem> = emptyList()

    @Volatile
    private var usdInrRate: Double = TickerSettings.DEFAULT_USD_INR_RATE

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var activeFeed: ActiveFeed = ActiveFeed.IDLE

    @Volatile
    private var lastMessageTimestampMs: Long = 0L

    @Volatile
    private var latestBtcPrice: Double? = null

    @Volatile
    private var latestCandles: List<Candle> = emptyList()

    // Thread-safe option Buying Rate cache; retains last valid best_ask across partial ticks.
    private val latestOptionBuyingRates = ConcurrentHashMap<String, Double>()
    private val optionHasBestAsk = ConcurrentHashMap<String, Boolean>()

    private var connectionJob: Job? = null
    private var heartbeatJob: Job? = null
    private var watchdogJob: Job? = null
    private var candleSyncJob: Job? = null
    private var restFallbackJob: Job? = null

    private var reconnectAttempt = 0
    private var consecutiveIndiaFailures = 0
    private var consecutiveGlobalFailures = 0
    private var connectionAttemptGeneration = 0L

    private var networkCallbackRegistered = false
    private var screenReceiverRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!isStarted || isStandby) return
            Log.i(TAG, "Network available; resetting backoff and reconnecting immediately")
            reconnectAttempt = 0
            if (activeWebSocket == null) {
                scheduleReconnect(immediate = true)
            }
            if (latestCandles.isEmpty()) {
                bootstrapCandlesAsync()
            }
        }

        override fun onLost(network: Network) {
            if (!isStarted) return
            if (!hasActiveNetwork()) {
                Log.w(TAG, "All networks lost")
                cancelSocketHelpers()
                closeCurrentSocket("Network lost", hardCancel = true)
                connectionJob?.cancel()
                restFallbackJob?.cancel()
                updateConnectionState(ActiveFeed.IDLE, ConnectionState.NO_NETWORK)
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    Log.i(TAG, "TV entered standby (SCREEN_OFF); pausing sockets")
                    isStandby = true
                    connectionJob?.cancel()
                    candleSyncJob?.cancel()
                    restFallbackJob?.cancel()
                    cancelSocketHelpers()
                    closeCurrentSocket("TV standby", hardCancel = true)
                    updateConnectionState(ActiveFeed.IDLE, ConnectionState.PAUSED_STANDBY)
                }

                Intent.ACTION_SCREEN_ON -> {
                    Log.i(TAG, "TV woke up (SCREEN_ON); reconnecting immediately")
                    isStandby = false
                    if (isStarted) {
                        reconnectAttempt = 0
                        consecutiveIndiaFailures = 0
                        consecutiveGlobalFailures = 0
                        startCandleSyncLoop()
                        scheduleReconnect(immediate = true)
                    }
                }
            }
        }
    }

    fun start(initialSettings: TickerSettings) {
        enabledOptions = initialSettings.watchlist.filter { it.enabled }
        usdInrRate = initialSettings.usdInrRate
        if (isStarted) return
        isStarted = true
        isStandby = !powerManager.isInteractive

        registerLifecycleObservers()

        if (isStandby) {
            updateConnectionState(ActiveFeed.IDLE, ConnectionState.PAUSED_STANDBY)
        } else {
            reconnectAttempt = 0
            consecutiveIndiaFailures = 0
            consecutiveGlobalFailures = 0
            startCandleSyncLoop()
            scheduleReconnect(immediate = true)
        }
    }

    fun updateSettings(settings: TickerSettings) {
        val prevOptions = enabledOptions
        val newEnabled = settings.watchlist.filter { it.enabled }
        val prevSymbols = prevOptions.map { it.symbol }.toSet()
        val nextSymbols = newEnabled.map { it.symbol }.toSet()
        enabledOptions = newEnabled
        usdInrRate = settings.usdInrRate

        val addedSymbols = nextSymbols - prevSymbols
        val removedSymbols = prevSymbols - nextSymbols

        if (removedSymbols.isNotEmpty()) {
            latestOptionBuyingRates.keys.retainAll(nextSymbols)
            optionHasBestAsk.keys.retainAll(nextSymbols)
        }

        if (isStarted && !isStandby && (addedSymbols.isNotEmpty() || removedSymbols.isNotEmpty())) {
            val ws = activeWebSocket
            if (ws != null) {
                if (removedSymbols.isNotEmpty()) {
                    ws.send(DeltaApiClient.buildTickerUnsubscribePayload(removedSymbols.toList()))
                }
                if (addedSymbols.isNotEmpty()) {
                    ws.send(DeltaApiClient.buildTickerSubscribePayload(addedSymbols.toList()))
                }
            }
        }

        // Always publish immediately so Entry Price edits / toggles appear on next render frame.
        publishSnapshot()
    }

    fun stop() {
        isStarted = false
        connectionJob?.cancel()
        candleSyncJob?.cancel()
        restFallbackJob?.cancel()
        cancelSocketHelpers()
        closeCurrentSocket("Service stopped", hardCancel = true)
        unregisterLifecycleObservers()
        updateConnectionState(ActiveFeed.IDLE, ConnectionState.DISCONNECTED)
        scope.cancel()
        // NOTE: Do NOT shut down DeltaApiClient.wsHttpClient — it is a shared process singleton.
    }

    private fun registerLifecycleObservers() {
        if (!networkCallbackRegistered) {
            runCatching {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    connectivityManager.registerDefaultNetworkCallback(networkCallback)
                } else {
                    connectivityManager.registerNetworkCallback(request, networkCallback)
                }
                networkCallbackRegistered = true
            }.onFailure { Log.w(TAG, "Failed to register NetworkCallback", it) }
        }
        if (!screenReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(
                appContext,
                screenReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenReceiverRegistered = true
        }
    }

    private fun unregisterLifecycleObservers() {
        if (networkCallbackRegistered) {
            runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
            networkCallbackRegistered = false
        }
        if (screenReceiverRegistered) {
            runCatching { appContext.unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
    }

    /**
     * Initial bootstrap fetch once on startup, then lightweight 60-second drift sync
     * in the background to keep 1m candle history and 30m % baseline aligned.
     */
    private fun startCandleSyncLoop() {
        candleSyncJob?.cancel()
        candleSyncJob = scope.launch {
            while (isActive && isStarted && !isStandby) {
                if (hasActiveNetwork()) {
                    fetchBtcCandleHistory()
                }
                delay(CANDLE_DRIFT_SYNC_MS)
            }
        }
    }

    private fun bootstrapCandlesAsync() {
        if (!isStarted || isStandby) return
        scope.launch {
            if (hasActiveNetwork()) {
                fetchBtcCandleHistory()
            }
        }
    }

    private fun fetchBtcCandleHistory() {
        val nowSec = System.currentTimeMillis() / 1000L
        val candles = DeltaApiClient.fetch1mCandles(
            symbol = DeltaApiClient.BTC_SYMBOL,
            lookbackMinutes = 40,
            nowSec = nowSec
        )
        if (candles.isNotEmpty()) {
            val merged = latestBtcPrice?.let {
                DeltaApiClient.applyLiveTickToCandles(candles, it, nowSec)
            } ?: candles
            latestCandles = merged.takeLast(35)
            if (latestBtcPrice == null) {
                latestBtcPrice = merged.last().close
            }
            publishSnapshot()
        }
    }

    private fun nextBackoffDelayMs(): Long {
        val delayMs = BACKOFF_SCHEDULE_MS[minOf(reconnectAttempt, BACKOFF_SCHEDULE_MS.lastIndex)]
        reconnectAttempt++
        return delayMs
    }

    private fun scheduleReconnect(immediate: Boolean) {
        if (!isStarted || isStandby) return
        connectionJob?.cancel()
        connectionJob = scope.launch {
            if (!immediate) {
                val waitMs = nextBackoffDelayMs()
                Log.d(TAG, "Reconnecting Delta WebSocket in ${waitMs}ms")
                delay(waitMs)
            }
            if (!isStarted || isStandby) return@launch
            if (!hasActiveNetwork()) {
                updateConnectionState(ActiveFeed.IDLE, ConnectionState.NO_NETWORK)
                return@launch
            }
            connectDeltaWebSocket()
        }
    }

    private fun connectDeltaWebSocket() {
        cancelSocketHelpers()
        closeCurrentSocket("Switching/reconnecting", hardCancel = true)

        val useGlobalFallback = consecutiveIndiaFailures >= MAX_WS_FAILURES_BEFORE_FALLBACK &&
            consecutiveGlobalFailures < MAX_WS_FAILURES_BEFORE_FALLBACK

        val targetFeed = if (useGlobalFallback) {
            ActiveFeed.DELTA_GLOBAL_WS
        } else {
            ActiveFeed.DELTA_INDIA_WS
        }
        val wsUrl = if (useGlobalFallback) {
            DeltaApiClient.WS_GLOBAL_URL
        } else {
            DeltaApiClient.WS_INDIA_URL
        }

        activeFeed = targetFeed
        val gen = ++connectionAttemptGeneration
        lastMessageTimestampMs = System.currentTimeMillis()
        updateConnectionState(targetFeed, ConnectionState.CONNECTING)
        Log.i(TAG, "Connecting Delta WebSocket: $targetFeed ($wsUrl)")

        val request = Request.Builder().url(wsUrl).build()
        activeWebSocket = DeltaApiClient.wsHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrentAttempt(gen, webSocket)) return
                Log.i(TAG, "Delta WebSocket connected: $targetFeed")
                lastMessageTimestampMs = System.currentTimeMillis()
                restFallbackJob?.cancel()
                restFallbackJob = null
                reconnectAttempt = 0
                if (targetFeed == ActiveFeed.DELTA_INDIA_WS) {
                    consecutiveIndiaFailures = 0
                } else {
                    consecutiveGlobalFailures = 0
                }

                // ONE combined subscription payload for v2/ticker + candlestick_1m.
                val subPayload = DeltaApiClient.buildInitialSubscribePayload(
                    enabledOptions.map { it.symbol }
                )
                webSocket.send(subPayload)
                startSocketHeartbeatAndWatchdog(gen, webSocket, targetFeed)
                updateConnectionState(targetFeed, ConnectionState.CONNECTED)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrentAttempt(gen, webSocket)) return
                lastMessageTimestampMs = System.currentTimeMillis()
                // Parse JSON off the main thread (OkHttp reader thread is background; Dispatchers.IO safe).
                handleIncomingWsFrame(text, targetFeed)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrentAttempt(gen, webSocket)) return
                Log.w(TAG, "Delta WebSocket closed ($targetFeed): $code $reason")
                handleSocketDisconnect(targetFeed)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrentAttempt(gen, webSocket)) return
                Log.w(TAG, "Delta WebSocket failure ($targetFeed): ${t.message}")
                handleSocketDisconnect(targetFeed)
            }
        })
    }

    private fun startSocketHeartbeatAndWatchdog(
        gen: Long,
        webSocket: WebSocket,
        feed: ActiveFeed
    ) {
        cancelSocketHelpers()

        heartbeatJob = scope.launch {
            while (isActive && isCurrentAttempt(gen, webSocket)) {
                delay(APP_HEARTBEAT_INTERVAL_MS)
                if (!isCurrentAttempt(gen, webSocket)) break
                val sent = runCatching { webSocket.send(DeltaApiClient.PING_PAYLOAD) }.getOrDefault(false)
                if (!sent) {
                    Log.w(TAG, "App-level ping send failed; forcing reconnect")
                    webSocket.cancel()
                    handleSocketDisconnect(feed)
                    break
                }
            }
        }

        watchdogJob = scope.launch {
            while (isActive && isCurrentAttempt(gen, webSocket)) {
                delay(WATCHDOG_CHECK_INTERVAL_MS)
                if (!isCurrentAttempt(gen, webSocket)) break
                val silentMs = System.currentTimeMillis() - lastMessageTimestampMs
                if (silentMs > STALE_SOCKET_THRESHOLD_MS) {
                    Log.w(TAG, "Stale WS detected (${silentMs}ms silent); cancelling zombie socket")
                    closeCurrentSocket("Stale watchdog", hardCancel = true)
                    handleSocketDisconnect(feed)
                    break
                }
            }
        }
    }

    private fun cancelSocketHelpers() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun handleSocketDisconnect(failedFeed: ActiveFeed) {
        cancelSocketHelpers()
        activeWebSocket = null
        if (!isStarted || isStandby) return

        if (failedFeed == ActiveFeed.DELTA_INDIA_WS) {
            consecutiveIndiaFailures++
        } else if (failedFeed == ActiveFeed.DELTA_GLOBAL_WS) {
            consecutiveGlobalFailures++
            if (consecutiveGlobalFailures >= MAX_WS_FAILURES_BEFORE_FALLBACK) {
                consecutiveIndiaFailures = 0
                consecutiveGlobalFailures = 0
            }
        }
        updateConnectionState(failedFeed, ConnectionState.DISCONNECTED)

        // Emergency REST fallback activates ONLY if WS remains disconnected > 6 seconds.
        startDelayedRestFallbackLoop()
        scheduleReconnect(immediate = false)
    }

    private fun startDelayedRestFallbackLoop() {
        if (restFallbackJob?.isActive == true) return
        restFallbackJob = scope.launch {
            delay(REST_FALLBACK_START_DELAY_MS)
            while (isActive && isStarted && !isStandby && activeWebSocket == null) {
                if (!hasActiveNetwork()) {
                    updateConnectionState(ActiveFeed.IDLE, ConnectionState.NO_NETWORK)
                    break
                }

                var anySuccess = false
                DeltaApiClient.fetchTicker(DeltaApiClient.BTC_SYMBOL)?.let { btc ->
                    anySuccess = true
                    onTickerPayload(btc, ActiveFeed.DELTA_REST)
                }
                for (opt in enabledOptions) {
                    DeltaApiClient.fetchTicker(opt.symbol)?.let { optTick ->
                        anySuccess = true
                        onTickerPayload(optTick, ActiveFeed.DELTA_REST)
                    }
                }
                if (activeWebSocket == null) {
                    updateConnectionState(
                        ActiveFeed.DELTA_REST,
                        if (anySuccess) ConnectionState.CONNECTED else ConnectionState.DISCONNECTED
                    )
                }

                delay(REST_FALLBACK_POLL_MS)
            }
        }
    }

    private fun handleIncomingWsFrame(text: String, feed: ActiveFeed) {
        if (text.contains("\"pong\"") || text.contains("\"subscriptions\"")) return
        if (text.contains("\"candlestick_1m\"")) {
            val candleUpdate = DeltaApiClient.parseWsCandleMessage(text) ?: return
            if (candleUpdate.symbol == DeltaApiClient.BTC_SYMBOL) {
                latestCandles = DeltaApiClient.mergeCandleUpdate(
                    latestCandles,
                    candleUpdate.candle
                ).takeLast(35)
                publishSnapshot()
            }
            return
        }
        val payload = DeltaApiClient.parseWsTickerMessage(text) ?: return
        onTickerPayload(payload, feed)
    }

    private fun onTickerPayload(payload: DeltaTickerPayload, feed: ActiveFeed) {
        activeFeed = feed
        val nowSec = System.currentTimeMillis() / 1000L
        if (payload.symbol == DeltaApiClient.BTC_SYMBOL) {
            latestBtcPrice = payload.priceUsd
            latestCandles = DeltaApiClient.applyLiveTickToCandles(
                latestCandles,
                payload.priceUsd,
                nowSec
            ).takeLast(35)
        } else {
            // Retain last valid best_ask across partial ticks missing quotes.best_ask.
            val hasExistingBestAsk = optionHasBestAsk[payload.symbol] == true
            if (payload.isFromBestAsk) {
                latestOptionBuyingRates[payload.symbol] = payload.priceUsd
                optionHasBestAsk[payload.symbol] = true
            } else if (!hasExistingBestAsk) {
                latestOptionBuyingRates[payload.symbol] = payload.priceUsd
            }
        }
        publishSnapshot()
    }

    private fun publishSnapshot() {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val btcPrice = latestBtcPrice
        val candlesSnapshot = latestCandles.takeLast(35)

        val btcTick = if (btcPrice != null) {
            val change30m = DeltaApiClient.computeChange30m(candlesSnapshot, btcPrice, nowSec)
            PriceTick(
                priceUsd = btcPrice,
                change30mPercent = change30m?.percent,
                change30mDiffUsd = change30m?.diffUsd,
                feed = activeFeed,
                timestampMs = nowMs
            )
        } else {
            null
        }

        val currentUsdInr = usdInrRate
        var hasAnyConfiguredInr = false
        var totalInrSum = 0.0
        var hasLiveConfiguredInr = false

        val optionQuotes = enabledOptions.map { item ->
            val buyingRate = latestOptionBuyingRates[item.symbol]
            val entry = item.entryPrice
            val lots = item.lots
            val isInrConfigured = item.hasInrPnlConfig()
            if (isInrConfigured) {
                hasAnyConfiguredInr = true
            }

            // Seller formula: unitDiff = entryPrice - buyingRate
            // Positive = profit for seller (green), Negative = loss for seller (red).
            val unitDiff = if (entry != null && buyingRate != null) {
                entry - buyingRate
            } else {
                null
            }

            val pnlUsd: Double?
            val pnlInr: Double?
            if (unitDiff != null && isInrConfigured && lots != null) {
                val positionUsd = unitDiff * lots.toDouble() * OptionItem.DELTA_BTC_LOT_SIZE
                val positionInr = positionUsd * currentUsdInr
                pnlUsd = positionUsd
                pnlInr = positionInr
                totalInrSum += positionInr
                hasLiveConfiguredInr = true
            } else {
                pnlUsd = unitDiff
                pnlInr = null
            }

            OptionQuote(
                item = item,
                buyingRate = buyingRate,
                diffAmount = unitDiff,
                pnlUsd = pnlUsd,
                pnlInr = pnlInr,
                isFromBestAsk = optionHasBestAsk[item.symbol] == true,
                timestampMs = nowMs
            )
        }

        TickerRuntimeState.publishMarketSnapshot {
            it.copy(
                activeFeed = activeFeed,
                latestTick = btcTick ?: it.latestTick,
                candles = if (candlesSnapshot.isNotEmpty()) candlesSnapshot else it.candles,
                optionQuotes = optionQuotes,
                totalPnlInr = if (hasLiveConfiguredInr) totalInrSum else null,
                hasConfiguredInrPnl = hasAnyConfiguredInr
            )
        }
    }

    private fun isCurrentAttempt(gen: Long, webSocket: WebSocket): Boolean =
        isStarted && !isStandby && gen == connectionAttemptGeneration && activeWebSocket === webSocket

    private fun closeCurrentSocket(reason: String, hardCancel: Boolean) {
        connectionAttemptGeneration++
        activeWebSocket?.let { ws ->
            activeWebSocket = null
            runCatching {
                if (hardCancel) ws.cancel() else ws.close(1000, reason)
            }
        }
    }

    private fun hasActiveNetwork(): Boolean {
        val network = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun updateConnectionState(feed: ActiveFeed, state: ConnectionState) {
        activeFeed = feed
        TickerRuntimeState.publishMarketSnapshot {
            it.copy(
                activeFeed = feed,
                connectionState = state
            )
        }
    }

    companion object {
        private const val TAG = "PriceRepository"
        private val BACKOFF_SCHEDULE_MS = longArrayOf(1_000L, 2_000L, 3_000L, 5_000L)
        private const val MAX_WS_FAILURES_BEFORE_FALLBACK = 2
        private const val APP_HEARTBEAT_INTERVAL_MS = 15_000L
        private const val WATCHDOG_CHECK_INTERVAL_MS = 5_000L
        private const val STALE_SOCKET_THRESHOLD_MS = 12_000L
        private const val REST_FALLBACK_START_DELAY_MS = 6_000L
        private const val REST_FALLBACK_POLL_MS = 3_000L
        private const val CANDLE_DRIFT_SYNC_MS = 60_000L
    }
}
