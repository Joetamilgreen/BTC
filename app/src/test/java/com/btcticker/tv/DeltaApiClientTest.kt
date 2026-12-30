package com.btcticker.tv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader

class DeltaApiClientTest {

    @Test
    fun parseBtcusdTickerPrioritizesClose() {
        val json = """
            {"success":true,"result":{"symbol":"BTCUSD","close":48276.5,"mark_price":"48277.17039586"}}
        """.trimIndent()
        val parsed = DeltaApiClient.parseTickerEnvelope(json, "BTCUSD")
        assertNotNull(parsed)
        assertEquals("BTCUSD", parsed!!.symbol)
        assertEquals(48276.5, parsed.priceUsd, 0.0001)
    }

    @Test
    fun parseOptionTickerPrioritizesQuotesBestAskThenTopLevelThenMarkPrice() {
        // 1. quotes.best_ask strictly wins over best_bid, close, and mark_price
        val withQuotesAsk = """
            {"success":true,"result":{"symbol":"C-BTC-98000-291226","close":500.0,"mark_price":"460.0","best_ask":"480.0","quotes":{"best_bid":"440.0","best_ask":"472.5"}}}
        """.trimIndent()
        val parsedQuotes = DeltaApiClient.parseTickerEnvelope(withQuotesAsk, "C-BTC-98000-291226")
        assertNotNull(parsedQuotes)
        assertTrue(parsedQuotes!!.isFromBestAsk)
        assertEquals(472.5, parsedQuotes.priceUsd, 0.0001)

        // 2. top-level best_ask used when quotes.best_ask missing/null
        val withTopAsk = """
            {"success":true,"result":{"symbol":"P-BTC-90000-291226","close":300.0,"mark_price":"250.0","best_ask":"265.25","quotes":{"best_bid":"240.0","best_ask":null}}}
        """.trimIndent()
        val parsedTop = DeltaApiClient.parseTickerEnvelope(withTopAsk, "P-BTC-90000-291226")
        assertNotNull(parsedTop)
        assertTrue(parsedTop!!.isFromBestAsk)
        assertEquals(265.25, parsedTop.priceUsd, 0.0001)

        // 3. Zero/missing best_ask falls back gracefully to mark_price (NEVER best_bid or close)
        val zeroAskFallback = """
            {"success":true,"result":{"symbol":"C-BTC-98000-291226","close":599.0,"mark_price":"451.8","quotes":{"best_bid":"420.0","best_ask":"0.0"}}}
        """.trimIndent()
        val parsedFallback = DeltaApiClient.parseTickerEnvelope(zeroAskFallback, "C-BTC-98000-291226")
        assertNotNull(parsedFallback)
        assertFalse(parsedFallback!!.isFromBestAsk)
        assertEquals(451.8, parsedFallback.priceUsd, 0.0001)

        // 4. Missing both best_ask and mark_price returns null (NEVER falls back to close or best_bid)
        val closeOnly = """
            {"success":true,"result":{"symbol":"C-BTC-98000-291226","close":599.0,"quotes":{"best_bid":"420.0"}}}
        """.trimIndent()
        assertNull(DeltaApiClient.parseTickerEnvelope(closeOnly, "C-BTC-98000-291226"))
    }

    @Test
    fun parseWsTickerMessageHandlesOptionBuyingRateAndBtc() {
        val btcWs = """
            {"type":"v2/ticker","symbol":"BTCUSD","close":49100.0,"mark_price":"49098.5"}
        """.trimIndent()
        val optWs = """
            {"type":"v2/ticker","symbol":"P-BTC-45000-291226","close":300.0,"mark_price":"312.75","quotes":{"best_bid":"305.0","best_ask":"318.5"}}
        """.trimIndent()

        assertEquals(49100.0, DeltaApiClient.parseWsTickerMessage(btcWs)!!.priceUsd, 0.0001)
        val optParsed = DeltaApiClient.parseWsTickerMessage(optWs)!!
        assertTrue(optParsed.isFromBestAsk)
        assertEquals(318.5, optParsed.priceUsd, 0.0001)
    }

    @Test
    fun parseWsCandleMessageNormalizesMicrosecondsAndSeconds() {
        val microWs = """
            {"type":"candlestick_1m","symbol":"BTCUSD","candle_start_time":1700000040000000,"open":"65000.0","high":"65100.5","low":"64950.0","close":"65080.2"}
        """.trimIndent()
        val parsed = DeltaApiClient.parseWsCandleMessage(microWs)
        assertNotNull(parsed)
        assertEquals("BTCUSD", parsed!!.symbol)
        assertEquals(1700000040L, parsed.candle.timeSec)
        assertEquals(65080.2, parsed.candle.close, 0.0001)
    }

    @Test
    fun buildSubscribeAndUnsubscribePayloadsContainRequiredChannels() {
        val initJson = JSONObject(DeltaApiClient.buildInitialSubscribePayload(listOf("C-BTC-98000-291226")))
        assertEquals("subscribe", initJson.getString("type"))
        val channels = initJson.getJSONObject("payload").getJSONArray("channels")
        assertEquals(2, channels.length())
        assertEquals("v2/ticker", channels.getJSONObject(0).getString("name"))
        assertEquals("candlestick_1m", channels.getJSONObject(1).getString("name"))

        val unsubJson = JSONObject(DeltaApiClient.buildTickerUnsubscribePayload(listOf("C-BTC-98000-291226")))
        assertEquals("unsubscribe", unsubJson.getString("type"))
    }

    @Test
    fun parseCandlesSortsAscendingAndHandlesNullVolume() {
        val json = """
            {"success":true,"result":[
              {"close":1682.97,"high":1690.47,"low":1676.21,"open":1676.41,"time":1798452180,"volume":null},
              {"close":1672.65,"high":1695.42,"low":1669.85,"open":1690.32,"time":1798452060,"volume":null},
              {"close":1676.49,"high":1677.41,"low":1672.65,"open":1672.65,"time":1798452120,"volume":null}
            ]}
        """.trimIndent()
        val sorted = DeltaApiClient.parseCandlesResponse(json)
        assertEquals(3, sorted.size)
        assertEquals(1798452060L, sorted[0].timeSec)
        assertEquals(1798452120L, sorted[1].timeSec)
        assertEquals(1798452180L, sorted[2].timeSec)
    }

    @Test
    fun computeChange30mPercentMatchesFormulaAndFallbacks() {
        val now = 1_800_000_000L
        val candles = listOf(
            Candle(now - 35 * 60, 49_800.0, 49_900.0, 49_700.0, 49_850.0),
            Candle(now - 30 * 60, 49_950.0, 50_050.0, 49_900.0, 50_000.0),
            Candle(now - 1 * 60, 50_200.0, 50_300.0, 50_150.0, 50_250.0)
        )
        val change = DeltaApiClient.computeChange30m(candles, 50_500.0, now)
        assertNotNull(change)
        assertEquals(1.0, change!!.percent, 0.0001)
        assertEquals(500.0, change.diffUsd, 0.0001)

        val shortHistory = listOf(Candle(now - 10 * 60, 100.0, 110.0, 95.0, 105.0))
        val shortChange = DeltaApiClient.computeChange30m(shortHistory, 115.0, now)
        assertEquals(15.0, shortChange!!.percent, 0.0001)
        assertEquals(15.0, shortChange.diffUsd, 0.0001)

        assertNull(DeltaApiClient.computeChange30m(emptyList(), 100.0, now))
    }

    @Test
    fun optionItemRoundTripSupportsEntryPriceLotsAndLegacyJson() {
        val item = OptionItem(
            id = "opt-1",
            strike = 98000L,
            expiry = "291226",
            type = "C",
            symbol = "C-BTC-98000-291226",
            entryPrice = 450.5,
            lots = 100,
            enabled = true
        )
        val restored = OptionItem.deserializeList(OptionItem.serializeList(listOf(item))).single()
        assertEquals("opt-1", restored.id)
        assertEquals(450.5, restored.entryPrice!!, 0.0001)
        assertEquals(100, restored.lots)
        assertTrue(restored.hasInrPnlConfig())
        assertTrue(restored.displayRowTitle().contains("Entry: $450.5"))
        assertTrue(restored.displayRowTitle().contains("100 lots"))

        // Legacy JSON missing id, entryPrice and lots still loads cleanly
        val legacyJson = """[{"symbol":"P-BTC-90000-291226","strike":90000,"expiry":"291226","type":"P","enabled":true}]"""
        val legacy = OptionItem.deserializeList(legacyJson).single()
        assertEquals("P-BTC-90000-291226", legacy.id)
        assertNull(legacy.entryPrice)
        assertNull(legacy.lots)
        assertFalse(legacy.hasInrPnlConfig())

        // Exact seller diff formula: (entryPrice - buyingRate) * lots * 0.001 * usdInrRate
        val unitProfit = restored.entryPrice!! - 400.5 // +$50.0 per BTC
        val posUsd = unitProfit * restored.lots!! * OptionItem.DELTA_BTC_LOT_SIZE // +$5.00
        val posInr = posUsd * 85.0 // +₹425
        assertEquals(5.0, posUsd, 0.0001)
        assertEquals(425.0, posInr, 0.0001)
    }

    @Test
    fun optionSymbolBuildAndProductExpiryParsing() {
        assertEquals("C-BTC-98000-291226", OptionItem.buildSymbol(OptionType.CALL, 98000, "291226"))
        assertEquals("P-BTC-90000-291226", OptionItem.buildSymbol(OptionType.PUT, 90000, "291226"))

        val sampleProducts = """
            {"success":true,"result":[
              {"symbol":"C-BTC-47000-301226","extra":{"nested":1}},
              {"symbol":"P-BTC-47000-291226"},
              {"symbol":"C-BTC-48000-010127"}
            ]}
        """.trimIndent()
        val expiries = DeltaApiClient.parseExpiriesFromProductsStream(StringReader(sampleProducts))
        assertEquals(listOf("291226", "301226", "010127"), expiries.map { it.ddmmyy })
        assertTrue(expiries.first().displayLabel.contains("29 Dec 26"))
    }
}
