package com.pravesh.btcgoldoi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.round

object NativeOiFetcher {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS) // whole request, so a sync ends quickly
        .retryOnConnectionFailure(true)
        .build()

    fun fetchUrl(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) BTCGoldOI/2.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Requests run together, so a sync takes seconds instead of adding up each call. */
    private suspend fun fetchAll(vararg urls: String): List<String?> = coroutineScope {
        urls.map { async(Dispatchers.IO) { fetchUrl(it) } }.awaitAll()
    }

    private fun round3(v: Double): Double = round(v * 1000.0) / 1000.0

    private const val FAR_DAYS = 45.0
    private val syncMutex = Mutex()

    /** "yymmdd" expiry code -> epoch millis (08:00 UTC; Delta settles 12:00 UTC). */
    private fun expiryMs(code: String, hourUtc: Int): Long? {
        if (code.length != 6 || code.any { !it.isDigit() }) return null
        return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(2000 + code.substring(0, 2).toInt(), code.substring(2, 4).toInt() - 1, code.substring(4, 6).toInt(), hourUtc, 0, 0)
        }.timeInMillis
    }

    /** Returns the storage code for an expiry, or null if unknown / already settled. */
    private fun storedExpiry(code: String?, hourUtc: Int = 8): String? {
        val at = expiryMs(code ?: return null, hourUtc) ?: return null
        val days = (at - System.currentTimeMillis()) / 86_400_000.0
        return if (days <= 0) null else if (days > FAR_DAYS) "far" else code
    }

    private val MONTHS = listOf("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC")
    private val DERIBIT_DATE = Regex("^(\\d{1,2})([A-Z]{3})(\\d{2})$")

    private fun deribitCode(name: String): String? {
        val m = DERIBIT_DATE.matchEntire(name.split("-").getOrNull(1) ?: return null) ?: return null
        val (dd, mon, yy) = m.destructured
        val mm = MONTHS.indexOf(mon) + 1
        return if (mm == 0) null else yy + mm.toString().padStart(2, '0') + dd.padStart(2, '0')
    }

    private fun deltaCode(symbol: String): String? {
        val d = symbol.split("-").getOrNull(3) ?: return null
        return if (d.length == 6) d.substring(4, 6) + d.substring(2, 4) + d.substring(0, 2) else null
    }

    private data class OptAcc(var callOiBtc: Double = 0.0, var putOiBtc: Double = 0.0)

    private fun compactOptionsToJsonArray(
        accMap: Map<Pair<Double, String>, OptAcc>,
        spotRef: Double
    ): JSONArray {
        val arr = JSONArray()
        for ((key, acc) in accMap) {
            val (strike, exp) = key
            if (spotRef > 0 && abs(strike - spotRef) / spotRef > 0.28) continue
            if (acc.callOiBtc + acc.putOiBtc < 0.05) continue
            arr.put(JSONArray().put(strike).put(exp).put(round3(acc.callOiBtc)).put(round3(acc.putOiBtc)))
        }
        return arr
    }

    private data class ExchangeBundle(
        val spot: Double = 0.0,
        val btcFuture: JSONObject? = null,
        val btcOptions: JSONArray? = null,
        val goldFutures: List<JSONObject> = emptyList(),
        val btcBasisPct: Double? = null,
        val btcWhaleRatio: Double? = null,
        val goldBasisPct: Double? = null,
        val goldWhaleRatio: Double? = null
    )

    private suspend fun fetchDeribitBundle(): ExchangeBundle {
        val (perpBody, optBody) = fetchAll(
            "https://www.deribit.com/api/v2/public/get_book_summary_by_instrument?instrument_name=BTC-PERPETUAL",
            "https://www.deribit.com/api/v2/public/get_book_summary_by_currency?currency=BTC&kind=option"
        )

        var spot = 0.0
        var futObj: JSONObject? = null
        if (perpBody != null) {
            try {
                val res = JSONObject(perpBody).optJSONArray("result")?.optJSONObject(0)
                if (res != null) {
                    spot = res.optDouble("underlying_price", res.optDouble("mark_price", 0.0))
                    val oiUsd = res.optDouble("open_interest", 0.0)
                    val funding = res.optDouble("funding_8h", 0.0)
                    if (spot > 0) {
                        futObj = JSONObject().apply {
                            put("price", spot)
                            put("oiUsd", oiUsd)
                            put("funding", funding)
                            put("takerRatio", JSONObject.NULL)
                            put("chg24h", res.optDouble("price_change", 0.0))
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        val accMap = HashMap<Pair<Double, String>, OptAcc>()
        if (optBody != null) {
            try {
                val list = JSONObject(optBody).optJSONArray("result")
                if (list != null) {
                    for (i in 0 until list.length()) {
                        val item = list.optJSONObject(i) ?: continue
                        val oiBtc = item.optDouble("open_interest", 0.0)
                        if (oiBtc <= 0.0) continue
                        val name = item.optString("instrument_name", "")
                        val parts = name.split("-")
                        if (parts.size < 4) continue
                        val strike = parts[2].toDoubleOrNull() ?: continue
                        val side = parts[3]
                        if (side != "C" && side != "P") continue
                        val bucket = storedExpiry(deribitCode(name)) ?: continue
                        val acc = accMap.getOrPut(Pair(strike, bucket)) { OptAcc() }
                        if (side == "C") acc.callOiBtc += oiBtc else acc.putOiBtc += oiBtc
                    }
                }
            } catch (_: Exception) {}
        }

        val optsArr = if (accMap.isNotEmpty()) compactOptionsToJsonArray(accMap, spot) else null
        return ExchangeBundle(spot = spot, btcFuture = futObj, btcOptions = optsArr)
    }

    private suspend fun fetchDeltaBundle(): ExchangeBundle {
        val (perpBody, optBody) = fetchAll(
            "https://api.india.delta.exchange/v2/tickers?contract_types=perpetual_futures",
            "https://api.india.delta.exchange/v2/tickers?contract_types=call_options,put_options&underlying_asset_symbols=BTC"
        )

        var spot = 0.0
        var futObj: JSONObject? = null
        val goldList = mutableListOf<JSONObject>()

        if (perpBody != null) {
            try {
                val perps = JSONObject(perpBody).optJSONArray("result")
                if (perps != null) {
                    for (i in 0 until perps.length()) {
                        val p = perps.optJSONObject(i) ?: continue
                        val sym = p.optString("symbol", "")
                        if (sym == "BTCUSD" || sym == "BTCUSDT") {
                            spot = p.optDouble("spot_price", p.optDouble("mark_price", 0.0))
                            val oiUsd = p.optDouble("oi_value_usd", p.optDouble("oi", 0.0) * 0.001 * spot)
                            val funding = p.optDouble("funding_rate", 0.0) / 100.0
                            if (spot > 0) {
                                futObj = JSONObject().apply {
                                    put("price", spot)
                                    put("oiUsd", oiUsd)
                                    put("funding", funding)
                                    put("takerRatio", JSONObject.NULL)
                                    put("chg24h", p.optDouble("mark_change_24h", 0.0))
                                }
                            }
                        } else if (sym == "PAXGUSD" || sym == "XAUTUSD" || sym == "PAXGUSDT" || sym == "XAUTUSDT") {
                            val gp = p.optDouble("mark_price", p.optDouble("spot_price", 0.0))
                            val gOi = p.optDouble("oi_value_usd", 0.0)
                            if (gp > 0) {
                                goldList.add(JSONObject().apply {
                                    put("id", "delta_$sym")
                                    put("exch", "Delta India")
                                    put("exchId", "delta")
                                    put("symbol", sym)
                                    put("price", gp)
                                    put("oiUsd", gOi)
                                    put("funding", p.optDouble("funding_rate", 0.0) / 100.0)
                                    put("takerRatio", JSONObject.NULL)
                                    put("chg24h", p.optDouble("mark_change_24h", 0.0))
                                })
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        val accMap = HashMap<Pair<Double, String>, OptAcc>()
        if (optBody != null) {
            try {
                val list = JSONObject(optBody).optJSONArray("result")
                if (list != null) {
                    for (i in 0 until list.length()) {
                        val item = list.optJSONObject(i) ?: continue
                        val strike = item.optDouble("strike_price", 0.0)
                        if (strike <= 0.0) continue
                        val oiUsdVal = item.optDouble("oi_value_usd", 0.0)
                        val oiBtc = if (oiUsdVal > 0 && spot > 0) oiUsdVal / spot else item.optDouble("oi", 0.0) * 0.001
                        if (oiBtc <= 0.0) continue
                        val sym = item.optString("symbol", "")
                        val isCall = item.optString("contract_type") == "call_options" || sym.startsWith("C-")
                        val bucket = storedExpiry(deltaCode(sym), 12) ?: continue
                        val acc = accMap.getOrPut(Pair(strike, bucket)) { OptAcc() }
                        if (isCall) acc.callOiBtc += oiBtc else acc.putOiBtc += oiBtc
                    }
                }
            } catch (_: Exception) {}
        }

        val optsArr = if (accMap.isNotEmpty()) compactOptionsToJsonArray(accMap, spot) else null
        return ExchangeBundle(spot = spot, btcFuture = futObj, btcOptions = optsArr, goldFutures = goldList)
    }

    private suspend fun fetchBinanceOptions(spotRef: Double): JSONArray? {
        val infoBody = fetchUrl("https://eapi.binance.com/eapi/v1/exchangeInfo") ?: return null
        val expirations = LinkedHashSet<String>()
        try {
            val syms = JSONObject(infoBody).optJSONArray("optionSymbols") ?: return null
            val expList = mutableListOf<Pair<Long, String>>()
            val seen = HashSet<String>()
            for (i in 0 until syms.length()) {
                val s = syms.optJSONObject(i) ?: continue
                if (s.optString("underlying") != "BTCUSDT") continue
                val name = s.optString("symbol", "")
                val parts = name.split("-")
                if (parts.size < 4) continue
                val yymmdd = parts[1]
                if (seen.add(yymmdd)) {
                    expList.add(Pair(s.optLong("expiryDate", Long.MAX_VALUE), yymmdd))
                }
            }
            expList.sortBy { it.first }
            for (pair in expList.take(6)) {
                expirations.add(pair.second)
            }
        } catch (_: Exception) {
            return null
        }

        val accMap = HashMap<Pair<Double, String>, OptAcc>()
        val expList = expirations.toList()
        val bodies = fetchAll(*expList.map {
            "https://eapi.binance.com/eapi/v1/openInterest?underlyingAsset=BTC&expiration=$it"
        }.toTypedArray())
        for ((index, exp) in expList.withIndex()) {
            val oiBody = bodies[index] ?: continue
            try {
                val arr = JSONArray(oiBody)
                val bucket = storedExpiry(exp) ?: continue
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val oiBtc = item.optString("sumOpenInterest", "0").toDoubleOrNull() ?: 0.0
                    if (oiBtc <= 0.0) continue
                    val sym = item.optString("symbol", "")
                    val parts = sym.split("-")
                    if (parts.size < 4) continue
                    val strike = parts[2].toDoubleOrNull() ?: continue
                    val side = parts[3]
                    if (side != "C" && side != "P") continue
                    val acc = accMap.getOrPut(Pair(strike, bucket)) { OptAcc() }
                    if (side == "C") acc.callOiBtc += oiBtc else acc.putOiBtc += oiBtc
                }
            } catch (_: Exception) {}
        }

        return if (accMap.isNotEmpty()) compactOptionsToJsonArray(accMap, spotRef) else null
    }

    private suspend fun fetchBinanceBundle(): ExchangeBundle {
        val (bPrem, bOi, bTaker, bWhale) = fetchAll(
            "https://fapi.binance.com/fapi/v1/premiumIndex?symbol=BTCUSDT",
            "https://fapi.binance.com/fapi/v1/openInterest?symbol=BTCUSDT",
            "https://fapi.binance.com/futures/data/takerlongshortRatio?symbol=BTCUSDT&period=5m&limit=1",
            "https://fapi.binance.com/futures/data/topLongShortPositionRatio?symbol=BTCUSDT&period=5m&limit=1"
        )

        var btcPrice = 0.0
        var btcBasis: Double? = null
        var btcWhaleRatio: Double? = null
        var btcFut: JSONObject? = null

        if (bPrem != null && bOi != null) {
            try {
                val pJson = JSONObject(bPrem)
                val oJson = JSONObject(bOi)
                btcPrice = pJson.optDouble("markPrice", 0.0)
                val idxPrice = pJson.optDouble("indexPrice", 0.0)
                if (btcPrice > 0 && idxPrice > 0) {
                    btcBasis = round(((btcPrice - idxPrice) / idxPrice) * 100000.0) / 1000.0
                }
                val oiBtc = oJson.optDouble("openInterest", 0.0)
                val takerVal = try {
                    bTaker?.let { JSONArray(it).optJSONObject(0)?.optString("buySellRatio")?.toDoubleOrNull() }
                } catch (_: Exception) { null }
                btcWhaleRatio = try {
                    bWhale?.let { JSONArray(it).optJSONObject(0)?.optString("longShortRatio")?.toDoubleOrNull() }
                } catch (_: Exception) { null }

                if (btcPrice > 0) {
                    btcFut = JSONObject().apply {
                        put("price", btcPrice)
                        if (idxPrice > 0) put("indexPrice", idxPrice)
                        if (btcBasis != null) put("basisPct", btcBasis)
                        put("oiUsd", oiBtc * btcPrice)
                        put("funding", pJson.optDouble("lastFundingRate", 0.0))
                        put("takerRatio", takerVal ?: JSONObject.NULL)
                        put("whaleRatio", btcWhaleRatio ?: JSONObject.NULL)
                        put("chg24h", 0.0)
                    }
                }
            } catch (_: Exception) {}
        }

        val btcOptions = fetchBinanceOptions(btcPrice)

        val goldList = mutableListOf<JSONObject>()
        var goldBasis: Double? = null
        var goldWhaleRatio: Double? = null
        val (gPrem, gOi, gTaker, gWhale) = fetchAll(
            "https://fapi.binance.com/fapi/v1/premiumIndex?symbol=PAXGUSDT",
            "https://fapi.binance.com/fapi/v1/openInterest?symbol=PAXGUSDT",
            "https://fapi.binance.com/futures/data/takerlongshortRatio?symbol=PAXGUSDT&period=5m&limit=1",
            "https://fapi.binance.com/futures/data/topLongShortPositionRatio?symbol=PAXGUSDT&period=5m&limit=1"
        )

        if (gPrem != null && gOi != null) {
            try {
                val pJson = JSONObject(gPrem)
                val oJson = JSONObject(gOi)
                val gPrice = pJson.optDouble("markPrice", 0.0)
                val gIdx = pJson.optDouble("indexPrice", 0.0)
                if (gPrice > 0 && gIdx > 0) {
                    goldBasis = round(((gPrice - gIdx) / gIdx) * 100000.0) / 1000.0
                }
                val oiBase = oJson.optDouble("openInterest", 0.0)
                val takerVal = try {
                    gTaker?.let { JSONArray(it).optJSONObject(0)?.optString("buySellRatio")?.toDoubleOrNull() }
                } catch (_: Exception) { null }
                goldWhaleRatio = try {
                    gWhale?.let { JSONArray(it).optJSONObject(0)?.optString("longShortRatio")?.toDoubleOrNull() }
                } catch (_: Exception) { null }

                if (gPrice > 0) {
                    goldList.add(JSONObject().apply {
                        put("id", "binance_PAXGUSDT")
                        put("exch", "Binance")
                        put("exchId", "binance")
                        put("symbol", "PAXGUSDT")
                        put("price", gPrice)
                        if (gIdx > 0) put("indexPrice", gIdx)
                        if (goldBasis != null) put("basisPct", goldBasis)
                        put("oiUsd", oiBase * gPrice)
                        put("funding", pJson.optDouble("lastFundingRate", 0.0))
                        put("takerRatio", takerVal ?: JSONObject.NULL)
                        put("whaleRatio", goldWhaleRatio ?: JSONObject.NULL)
                    })
                }
            } catch (_: Exception) {}
        }

        return ExchangeBundle(
            spot = btcPrice,
            btcFuture = btcFut,
            btcOptions = btcOptions,
            goldFutures = goldList,
            btcBasisPct = btcBasis,
            btcWhaleRatio = btcWhaleRatio,
            goldBasisPct = goldBasis,
            goldWhaleRatio = goldWhaleRatio
        )
    }

    private suspend fun fetchBybitBundle(): ExchangeBundle {
        val (btcPerpBody, btcOptBody, xautBody, paxgBody) = fetchAll(
            "https://api.bybit.com/v5/market/tickers?category=linear&symbol=BTCUSDT",
            "https://api.bybit.com/v5/market/tickers?category=option&baseCoin=BTC",
            "https://api.bybit.com/v5/market/tickers?category=linear&symbol=XAUTUSDT",
            "https://api.bybit.com/v5/market/tickers?category=linear&symbol=PAXGUSDT"
        )

        var spot = 0.0
        var futObj: JSONObject? = null
        if (btcPerpBody != null) {
            try {
                val item = JSONObject(btcPerpBody).optJSONObject("result")?.optJSONArray("list")?.optJSONObject(0)
                if (item != null) {
                    spot = item.optDouble("markPrice", item.optDouble("lastPrice", 0.0))
                    val oiUsd = item.optDouble("openInterestValue", 0.0)
                    if (spot > 0) {
                        futObj = JSONObject().apply {
                            put("price", spot)
                            put("oiUsd", oiUsd)
                            put("funding", item.optDouble("fundingRate", 0.0))
                            put("takerRatio", JSONObject.NULL)
                            put("chg24h", item.optDouble("price24hPcnt", 0.0) * 100.0)
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        val accMap = HashMap<Pair<Double, String>, OptAcc>()
        if (btcOptBody != null) {
            try {
                val list = JSONObject(btcOptBody).optJSONObject("result")?.optJSONArray("list")
                if (list != null) {
                    for (i in 0 until list.length()) {
                        val item = list.optJSONObject(i) ?: continue
                        val oiBtc = item.optDouble("openInterest", 0.0)
                        if (oiBtc <= 0.0) continue
                        val sym = item.optString("symbol", "")
                        val parts = sym.split("-")
                        if (parts.size < 4) continue
                        val strike = parts[2].toDoubleOrNull() ?: continue
                        val side = parts[3]
                        if (side != "C" && side != "P") continue
                        val bucket = storedExpiry(deribitCode(sym)) ?: continue
                        val acc = accMap.getOrPut(Pair(strike, bucket)) { OptAcc() }
                        if (side == "C") acc.callOiBtc += oiBtc else acc.putOiBtc += oiBtc
                    }
                }
            } catch (_: Exception) {}
        }

        val goldList = mutableListOf<JSONObject>()
        for ((body, sym) in listOf(Pair(xautBody, "XAUTUSDT"), Pair(paxgBody, "PAXGUSDT"))) {
            if (body == null) continue
            try {
                val item = JSONObject(body).optJSONObject("result")?.optJSONArray("list")?.optJSONObject(0) ?: continue
                val price = item.optDouble("markPrice", item.optDouble("lastPrice", 0.0))
                val oiUsd = item.optDouble("openInterestValue", 0.0)
                if (price > 0) {
                    goldList.add(JSONObject().apply {
                        put("id", "bybit_$sym")
                        put("exch", "Bybit")
                        put("exchId", "bybit")
                        put("symbol", sym)
                        put("price", price)
                        put("oiUsd", oiUsd)
                        put("funding", item.optDouble("fundingRate", 0.0))
                        put("takerRatio", JSONObject.NULL)
                        put("chg24h", item.optDouble("price24hPcnt", 0.0) * 100.0)
                    })
                }
            } catch (_: Exception) {}
        }

        val optsArr = if (accMap.isNotEmpty()) compactOptionsToJsonArray(accMap, spot) else null
        return ExchangeBundle(spot = spot, btcFuture = futObj, btcOptions = optsArr, goldFutures = goldList)
    }

    private suspend fun fetchOkxBundle(): ExchangeBundle {
        val (bTick, bOi, bFund) = fetchAll(
            "https://www.okx.com/api/v5/market/ticker?instId=BTC-USDT-SWAP",
            "https://www.okx.com/api/v5/public/open-interest?instType=SWAP&instId=BTC-USDT-SWAP",
            "https://www.okx.com/api/v5/public/funding-rate?instId=BTC-USDT-SWAP"
        )

        var spot = 0.0
        var futObj: JSONObject? = null
        if (bTick != null && bOi != null) {
            try {
                val bt = JSONObject(bTick).optJSONArray("data")?.optJSONObject(0)
                val bo = JSONObject(bOi).optJSONArray("data")?.optJSONObject(0)
                val bf = bFund?.let { JSONObject(it).optJSONArray("data")?.optJSONObject(0) }
                if (bt != null && bo != null) {
                    spot = bt.optString("last", "0").toDoubleOrNull() ?: 0.0
                    val oiUsd = bo.optString("oiUsd", "0").toDoubleOrNull()
                        ?: ((bo.optString("oiCcy", "0").toDoubleOrNull() ?: 0.0) * spot)
                    val open24 = bt.optString("open24h", "0").toDoubleOrNull() ?: spot
                    val chg = if (open24 > 0) ((spot - open24) / open24) * 100.0 else 0.0
                    if (spot > 0) {
                        futObj = JSONObject().apply {
                            put("price", spot)
                            put("oiUsd", oiUsd)
                            put("funding", bf?.optString("fundingRate", "0")?.toDoubleOrNull() ?: 0.0)
                            put("takerRatio", JSONObject.NULL)
                            put("chg24h", chg)
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        val goldList = mutableListOf<JSONObject>()
        val (gTick, gOi, gFund) = fetchAll(
            "https://www.okx.com/api/v5/market/ticker?instId=XAUT-USDT-SWAP",
            "https://www.okx.com/api/v5/public/open-interest?instType=SWAP&instId=XAUT-USDT-SWAP",
            "https://www.okx.com/api/v5/public/funding-rate?instId=XAUT-USDT-SWAP"
        )
        if (gTick != null && gOi != null) {
            try {
                val gt = JSONObject(gTick).optJSONArray("data")?.optJSONObject(0)
                val go = JSONObject(gOi).optJSONArray("data")?.optJSONObject(0)
                val gf = gFund?.let { JSONObject(it).optJSONArray("data")?.optJSONObject(0) }
                if (gt != null && go != null) {
                    val gp = gt.optString("last", "0").toDoubleOrNull() ?: 0.0
                    val gOiUsd = go.optString("oiUsd", "0").toDoubleOrNull()
                        ?: ((go.optString("oiCcy", "0").toDoubleOrNull() ?: 0.0) * gp)
                    if (gp > 0) {
                        goldList.add(JSONObject().apply {
                            put("id", "okx_XAUT-USDT-SWAP")
                            put("exch", "OKX")
                            put("exchId", "okx")
                            put("symbol", "XAUT-USDT-SWAP")
                            put("price", gp)
                            put("oiUsd", gOiUsd)
                            put("funding", gf?.optString("fundingRate", "0")?.toDoubleOrNull() ?: 0.0)
                            put("takerRatio", JSONObject.NULL)
                        })
                    }
                }
            } catch (_: Exception) {}
        }

        return ExchangeBundle(spot = spot, btcFuture = futObj, goldFutures = goldList)
    }

    /** One exchange failing must never lose the others. */
    private suspend fun safely(block: suspend () -> ExchangeBundle): ExchangeBundle = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ExchangeBundle()
    }

    suspend fun fetchCompactSnapshot(): JSONObject? = syncMutex.withLock { fetchAllBundles() }

    private suspend fun fetchAllBundles(): JSONObject? = coroutineScope {
        val now = Date()
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val labelFmt = SimpleDateFormat("hh:mm a", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }

        val deribitDef = async(Dispatchers.IO) { safely { fetchDeribitBundle() } }
        val deltaDef = async(Dispatchers.IO) { safely { fetchDeltaBundle() } }
        val binanceDef = async(Dispatchers.IO) { safely { fetchBinanceBundle() } }
        val bybitDef = async(Dispatchers.IO) { safely { fetchBybitBundle() } }
        val okxDef = async(Dispatchers.IO) { safely { fetchOkxBundle() } }

        val bundles = mapOf(
            "deribit" to deribitDef.await(),
            "delta" to deltaDef.await(),
            "binance" to binanceDef.await(),
            "bybit" to bybitDef.await(),
            "okx" to okxDef.await()
        )

        val btcFutures = JSONObject()
        val btcOptions = JSONObject()
        val goldFutures = JSONArray()
        val spots = mutableListOf<Double>()

        var btcBasisPct: Double? = null
        var btcWhaleRatio: Double? = null
        var goldBasisPct: Double? = null
        var goldWhaleRatio: Double? = null

        for ((id, b) in bundles) {
            if (b.spot > 0) spots.add(b.spot)
            if (b.btcFuture != null && b.btcFuture.optDouble("oiUsd", 0.0) > 0) btcFutures.put(id, b.btcFuture)
            if (b.btcOptions != null && b.btcOptions.length() > 0) btcOptions.put(id, b.btcOptions)
            for (gf in b.goldFutures) if (gf.optDouble("oiUsd", 0.0) > 0) goldFutures.put(gf)
            if (b.btcBasisPct != null) btcBasisPct = b.btcBasisPct
            if (b.btcWhaleRatio != null) btcWhaleRatio = b.btcWhaleRatio
            if (b.goldBasisPct != null) goldBasisPct = b.goldBasisPct
            if (b.goldWhaleRatio != null) goldWhaleRatio = b.goldWhaleRatio
        }

        if (spots.isEmpty() && goldFutures.length() == 0) return@coroutineScope null

        val btcSpot = if (spots.isNotEmpty()) spots.average() else 0.0
        var goldSum = 0.0
        for (i in 0 until goldFutures.length()) {
            goldSum += goldFutures.getJSONObject(i).optDouble("price", 0.0)
        }
        val goldSpot = if (goldFutures.length() > 0) goldSum / goldFutures.length() else 0.0

        JSONObject().apply {
            put("timestamp", isoFmt.format(now))
            put("label", labelFmt.format(now))
            put("source", "bg_native")
            put("btc", JSONObject().apply {
                put("spot", btcSpot)
                if (btcBasisPct != null) put("basisPct", btcBasisPct)
                if (btcWhaleRatio != null) put("whaleRatio", btcWhaleRatio)
                put("futures", btcFutures)
                put("options", btcOptions)
            })
            put("gold", JSONObject().apply {
                put("spot", goldSpot)
                if (goldBasisPct != null) put("basisPct", goldBasisPct)
                if (goldWhaleRatio != null) put("whaleRatio", goldWhaleRatio)
                put("futures", goldFutures)
                put("options", JSONArray())
            })
        }
    }
}
