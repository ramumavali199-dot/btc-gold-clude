package com.pravesh.btcgoldoi

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

object SnapshotParser {
    private fun parseTime(ts: String): Long? {
        for (pattern in arrayOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US)
                format.timeZone = TimeZone.getTimeZone("UTC")
                return format.parse(ts)?.time ?: continue
            } catch (_: Exception) {}
        }
        return null
    }

    private fun fut(o: JSONObject) = Fut(o.optDouble("price", 0.0), o.optDouble("oiUsd", 0.0))

    fun parse(snapshot: JSONObject): Snap? {
        val time = parseTime(snapshot.optString("timestamp")) ?: return null
        val btc = HashMap<String, Fut>()
        val gold = HashMap<String, Fut>()
        val options = ArrayList<Opt>()

        snapshot.optJSONObject("btc")?.let { b ->
            b.optJSONObject("futures")?.let { futures ->
                val ids = futures.keys()
                while (ids.hasNext()) {
                    val id = ids.next().toString()
                    futures.optJSONObject(id)?.let { btc[id] = fut(it) }
                }
            }
            b.optJSONObject("options")?.let { byExchange ->
                val ids = byExchange.keys()
                while (ids.hasNext()) {
                    val id = ids.next().toString()
                    val rows = byExchange.optJSONArray(id) ?: continue
                    for (i in 0 until rows.length()) {
                        val r = rows.optJSONArray(i) ?: continue
                        options.add(Opt(id, r.optDouble(0), r.optString(1), r.optDouble(2), r.optDouble(3)))
                    }
                }
            }
        }
        snapshot.optJSONObject("gold")?.optJSONArray("futures")?.let { list ->
            for (i in 0 until list.length()) {
                val g = list.optJSONObject(i) ?: continue
                gold[g.optString("id")] = fut(g)
            }
        }
        return Snap(time, btc, gold, options)
    }
}
