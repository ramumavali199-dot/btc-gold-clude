package com.pravesh.btcgoldoi

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

/** Pure alert logic (no Android classes) so it can be unit tested. */
data class Fut(val price: Double, val oiUsd: Double)
data class Opt(val exchange: String, val strike: Double, val expiry: String, val call: Double, val put: Double)
data class Snap(
    val timeMs: Long,
    val btc: Map<String, Fut>,
    val gold: Map<String, Fut>,
    val options: List<Opt>
)
data class Alert(val key: String, val title: String, val text: String, val cooldownMin: Int)
data class AlertConfig(val btc: Boolean = true, val gold: Boolean = true, val level: String = "normal")
data class Move(val oiPct: Double, val pricePct: Double, val price: Double, val used: Int, val total: Int)

object AlertEngine {
    private const val MIN_AGE_MS = 810_000L   // 13.5 min
    private const val MAX_AGE_MS = 1_500_000L // 25 min
    private const val BTC_OI_PCT = 0.75
    private const val GOLD_OI_PCT = 1.5
    private const val OPT_OI_PCT = 1.5
    private const val PRICE_FLAT_PCT = 0.15
    private const val NEAR_WALL_PCT = 0.3

    /** Newest snapshot that is about 15 minutes older than [cur]; null after a data gap. */
    fun baseline(history: List<Snap>, cur: Snap): Snap? =
        history.filter { cur.timeMs - it.timeMs in MIN_AGE_MS..MAX_AGE_MS }.maxByOrNull { it.timeMs }

    /** OI change on venues present in both snapshots, with the price effect removed. */
    fun futuresMove(base: Map<String, Fut>, cur: Map<String, Fut>): Move? {
        var change = 0.0
        var oi = 0.0
        var priceMove = 0.0
        var price = 0.0
        var used = 0
        for ((id, c) in cur) {
            val b = base[id] ?: continue
            if (b.price <= 0 || c.price <= 0 || b.oiUsd <= 0 || c.oiUsd <= 0) continue
            // Deribit BTC perpetual is inverse (USD contracts); others are coin contracts
            val d = if (id == "deribit") c.oiUsd - b.oiUsd
            else (c.oiUsd / c.price - b.oiUsd / b.price) * c.price
            if (abs(d) > 0.30 * b.oiUsd) continue // bad tick from one venue
            change += d
            oi += c.oiUsd
            priceMove += (c.price - b.price) / b.price
            price += c.price
            used++
        }
        if (used < 2 || oi <= 0) return null // one venue alone is not reliable enough
        return Move(change / oi * 100, priceMove / used * 100, price / used, used, cur.size)
    }

    fun expiryMs(exchange: String, code: String): Long {
        if (code == "far") return Long.MAX_VALUE
        if (code.length != 6 || code.any { !it.isDigit() }) return 0L
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(
            2000 + code.substring(0, 2).toInt(), code.substring(2, 4).toInt() - 1,
            code.substring(4, 6).toInt(), if (exchange == "delta") 12 else 8, 0, 0
        )
        return cal.timeInMillis
    }

    /**
     * Rows of [snap] still alive at [now] whose exchange+expiry also exists in [other].
     * The "far" group is left out: an expiry moving out of it would look like unwinding.
     */
    private fun common(snap: Snap, other: Snap, now: Long): List<Opt> {
        val keys = other.options.mapTo(HashSet()) { it.exchange + "|" + it.expiry }
        return snap.options.filter {
            it.expiry != "far" && it.exchange + "|" + it.expiry in keys && expiryMs(it.exchange, it.expiry) > now
        }
    }

    fun evaluate(history: List<Snap>, cur: Snap, cfg: AlertConfig): List<Alert> {
        val base = baseline(history, cur) ?: return emptyList()
        val mins = ((cur.timeMs - base.timeMs) / 60_000.0).roundToInt()
        val factor = when (cfg.level) { "low" -> 1.6; "high" -> 0.6; else -> 1.0 }
        val out = mutableListOf<Alert>()

        if (cfg.btc) {
            val move = futuresMove(base.btc, cur.btc)
            if (move != null) {
                oiAlert("BTC", move, BTC_OI_PCT * factor, mins)?.let { out.add(it) }
                optionsAlert(base, cur, move.price, OPT_OI_PCT * factor, mins)?.let { out.add(it) }
                val basePrice = move.price / (1 + move.pricePct / 100)
                out.addAll(wallAlerts(base, cur, basePrice, move.price))
            }
        }
        if (cfg.gold) {
            futuresMove(base.gold, cur.gold)?.let { move ->
                oiAlert("GOLD", move, GOLD_OI_PCT * factor, mins)?.let { out.add(it) }
            }
        }
        return out
    }

    private fun pct(v: Double) = String.format(Locale.US, "%+.2f%%", v)
    private fun usd(v: Double) = String.format(Locale.US, "$%,.0f", v)

    private fun oiAlert(asset: String, m: Move, threshold: Double, mins: Int): Alert? {
        if (abs(m.oiPct) < threshold) return null
        val regime = when {
            abs(m.pricePct) < PRICE_FLAT_PCT -> "OI spike, price flat (direction not clear)"
            m.oiPct > 0 && m.pricePct > 0 -> "Long Buildup"
            m.oiPct > 0 -> "Short Buildup"
            m.pricePct > 0 -> "Short Covering"
            else -> "Long Unwinding"
        }
        val note = if (asset == "GOLD") " (PAXG/XAUT token price, not XAUUSD)" else ""
        return Alert(
            "${asset}_OI_$regime",
            "$asset: $regime",
            "Price ${pct(m.pricePct)} at ${usd(m.price)}$note | Futures OI ${pct(m.oiPct)} | last $mins min | ${m.used}/${m.total} markets",
            30
        )
    }

    private fun optionsAlert(base: Snap, cur: Snap, price: Double, threshold: Double, mins: Int): Alert? {
        // Only strikes within 20% of price: far strikes enter/leave storage as price moves
        fun near(o: Opt) = abs(o.strike - price) / price <= 0.20
        val now = common(cur, base, cur.timeMs).filter(::near)
        val old = common(base, cur, cur.timeMs).filter(::near)
        val call = now.sumOf { it.call }
        val put = now.sumOf { it.put }
        if (call <= 0 || put <= 0 || old.isEmpty()) return null
        val callPct = (call - old.sumOf { it.call }) / call * 100
        val putPct = (put - old.sumOf { it.put }) / put * 100
        if (abs(callPct) < threshold && abs(putPct) < threshold) return null
        val side = if (abs(callPct) >= abs(putPct)) "Call" else "Put"
        val verb = if ((if (side == "Call") callPct else putPct) > 0) "added" else "reduced"
        return Alert(
            "BTC_OPT_${side}_$verb",
            "BTC: $side OI $verb",
            "Call OI ${pct(callPct)} | Put OI ${pct(putPct)} | price ${usd(price)} | last $mins min",
            30
        )
    }

    /** Walls are taken from the older snapshot so a broken wall is still known. */
    private fun wallAlerts(base: Snap, cur: Snap, basePrice: Double, price: Double): List<Alert> {
        val rows = base.options.filter { expiryMs(it.exchange, it.expiry) > cur.timeMs }
            .groupBy { (it.strike / 1000.0).roundToInt() * 1000.0 }
            .filterKeys { abs(it - basePrice) <= 10_000 }
        val callWall = rows.filterKeys { it >= basePrice }.maxByOrNull { e -> e.value.sumOf { it.call } }?.key
        val putWall = rows.filterKeys { it <= basePrice }.maxByOrNull { e -> e.value.sumOf { it.put } }?.key
        val out = mutableListOf<Alert>()
        fun add(kind: String, wall: Double, title: String, text: String) =
            out.add(Alert("BTC_WALL_${kind}_${wall.toLong()}", title, "$text | wall ${usd(wall)}, price ${usd(price)}", 60))

        if (callWall != null) {
            if (price > callWall * 1.001) add("CB", callWall, "BTC: Call wall broken", "Price is above resistance. Confirm with candle close")
            else if (price <= callWall && (callWall - price) / price * 100 <= NEAR_WALL_PCT)
                add("CN", callWall, "BTC: Near Call wall", "Resistance zone")
        }
        if (putWall != null) {
            if (price < putWall * 0.999) add("PB", putWall, "BTC: Put wall broken", "Price is below support. Confirm with candle close")
            else if (price >= putWall && (price - putWall) / price * 100 <= NEAR_WALL_PCT)
                add("PN", putWall, "BTC: Near Put wall", "Support zone")
        }
        return out
    }
}
