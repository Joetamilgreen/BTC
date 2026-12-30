# BTC TV Ticker (Delta Exchange India)

Lightweight Android 9+ Smart TV / Google TV (`minSdk 26`, `targetSdk 34`) dual-window floating **Delta Exchange BTC & OTM Options** overlay, live 1-minute native Canvas candlestick chart, bottom cricket scoreboard strip, and Always-On Display built with Kotlin, Coroutines, `WindowManager`, and a single shared OkHttp 4.x singleton.

## Features (v1.3.0)
- **Dual-Window Ultra-Lightweight Overlay Architecture:**
  - **Window A (Top-Left Flush):** Anchored strictly at `Gravity.TOP | Gravity.START` (`x = 0`, `y = 0`, `2dp–3dp` padding) with live `BTC` price, 30-minute `% ($diff)` change (no `(30m)` label), and native Canvas `1m` candlestick chart.
  - **Window B (Bottom Cricket Scoreboard Strip — Default):** Anchored flush at `Gravity.BOTTOM | Gravity.START` (`MATCH_PARENT × WRAP_CONTENT`) with pinned bottom-left **Total `₹` P&L** and a horizontal auto-scrolling strip of enabled options showing contract tag, live **Buying Rate (`best_ask`)**, and individual **USD (`$`) P&L**.
  - Selectable **Options Display Mode:** `Bottom Scoreboard` (default) or `Top Stack`.
  - Configurable **Scoreboard Height** (`Compact 28dp` / `Normal 36dp` / `Tall 44dp`), **Scoreboard Background** (`Full Transparent`, `Translucent Dark #CC0D1117`, `Solid Dark #EB0D1117`), and **USD/INR Settlement Rate** (default `₹85`, quick presets + custom dialog).
- **Delta Exchange India Public API Only (Zero Auth / No API Keys):**
  - Persistent WebSocket (`wss://socket.india.delta.exchange`) subscribing in one payload to `v2/ticker` (`BTCUSD` + enabled options) and `candlestick_1m` (`BTCUSD`), with 15s app-level ping, 5s stale watchdog (`>12s` reconnect), dynamic subscribe/unsubscribe, and 3s emergency REST fallback only if WS stays disconnected `>6s`.
- **Options Buying Rate (`best_ask`), Entry Price & Lots P&L:**
  - Strictly displays `quotes.best_ask` (fallback `mark_price` only if missing/null/`<= 0`, retains last valid `best_ask` across partial ticks).
  - **`Entry Price`** and **`Lots`** (`1 lot = 0.001 BTC`) inside Add/Edit Option dialog.
  - Individual P&L in `$` (`+$7.00` green / `-$2.00` red) and Total P&L in `₹` (`+₹425` green when `>0`, red when `<=0`, gray `#B0BEC5` when unconfigured).
- **Zero-Jank Rendering Engine:**
  - Single shared `OkHttpClient` singleton, off-main-thread JSON parsing, `500ms` UI coalescer loop, strict view reuse, and allocation-free `CandleChartView.onDraw(Canvas)`.

## Download Verified APK
Download the latest signed, 11-gate-verified APK from [GitHub Releases](https://github.com/Joetamilgreen/BTC/releases).

## Build & Test Locally
```bash
./gradlew testDebugUnitTest assembleDebug assembleRelease --stacktrace
```
