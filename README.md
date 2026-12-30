# BTC TV Ticker (Delta Exchange India)

Lightweight Android 9+ Smart TV / Google TV (`minSdk 26`, `targetSdk 34`) floating **Delta Exchange BTC & OTM Options** overlay, live 1-minute native Canvas candlestick chart, and Always-On Display built with Kotlin, Coroutines, `WindowManager`, and a single shared OkHttp 4.x singleton.

## Features (v1.2.0)
- **Delta Exchange India Public API Only (Zero Auth / No API Keys):**
  - Persistent WebSocket: `wss://socket.india.delta.exchange` subscribing in one payload to `v2/ticker` (`BTCUSD` + enabled options) and `candlestick_1m` (`BTCUSD`).
  - Automatic heartbeat (`{"type":"ping"}` every 15s) + stale watchdog (checks every 5s; reconnects zombie sockets idle > 12s with fast capped backoff `1s -> 2s -> 3s -> 5s`).
  - Dynamic `subscribe` / `unsubscribe` updates when options change without tearing down the WebSocket.
  - Background-only REST usage: initial 40m `1m` candle bootstrap, 60s drift sync, and emergency 3s REST fallback only if WebSocket stays disconnected > 6s (fallback endpoint `https://api.delta.exchange` / `wss://socket.delta.exchange`).
- **Zero-Jank Rendering Engine:**
  - Single shared `OkHttpClient` singleton; WebSocket JSON parsed off the main thread with `org.json.JSONObject`.
  - Coalesced 500ms UI render loop (max 2 updates/sec) with strict view reuse (no `updateViewLayout()` or view recreation on ticks).
  - Allocation-free `CandleChartView.onDraw(Canvas)` rendering the latest 25–28 `1m` candles with dark dual-pass outline for transparent readability over TV video.
- **Options Buying Rate (`best_ask`) & Seller PnL Difference:**
  - Strictly displays option **Buying Rate (`quotes.best_ask`)**, falling back to `mark_price` only if `best_ask` is missing/null/`<= 0`, while retaining last valid `best_ask` across partial ticks.
  - **`Entry Price`** field inside both **Add New Option** and **Edit** option dialogs.
  - Live seller difference calculation: `diff = entryPrice - buyingRate` (Green when profitable `> 0`, Red when at a loss `< 0`).
- **Always-On Display (AOD) & Boot Auto-Start:** Includes Keep Screen Awake, full-screen OLED AOD screen, burn-in pixel shift, and `BOOT_COMPLETED` auto-start.

## Download Verified Universal APK
Download the latest signed, 11-gate-verified APK from [GitHub Releases](https://github.com/Joetamilgreen/BTC/releases).

## Build & Test Locally
```bash
./gradlew testDebugUnitTest assembleDebug assembleRelease --stacktrace
```
Then align and sign using the sideload keystore (`signing/tv-sideload.p12`):
```bash
zipalign -p -f -v 4 app/build/outputs/apk/release/app-release-unsigned.apk aligned-unsigned.apk
apksigner sign --ks signing/tv-sideload.p12 --ks-type PKCS12 --ks-key-alias tvsideload --ks-pass pass:btctvsideload2026 --key-pass pass:btctvsideload2026 --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled false --out btc-tv-ticker-v1.2.0.apk aligned-unsigned.apk
```

## Deploy to Android TV / Google TV via ADB
```bat
install_tv.bat <TV_IP>
```
or for full `PackageManager` diagnostics:
```bat
scripts\install-tv-diagnose.bat <TV_IP>
```
