package exocortex.app.watch

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.roundToInt

/**
 * Weather for the watch from Open-Meteo (free, no account). Only the place's coordinates,
 * rounded to about a kilometre, are sent; at most once an hour, when weather is on.
 */
object OpenMeteo {
    class Place(val name: String, val detail: String, val lat: Double, val lon: Double)

    private fun get(url: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000; c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", "Exocortex/0.1 (personal Android app)")
        try {
            if (c.responseCode >= 300) throw java.io.IOException("Open-Meteo answered ${c.responseCode}")
            return JSONObject(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
        } finally {
            c.disconnect()
        }
    }

    private fun round(v: Double) = "%.2f".format(java.util.Locale.ROOT, v)

    /** Places matching a name, for choosing the weather location. */
    fun search(name: String): List<Place> {
        val j = get("https://geocoding-api.open-meteo.com/v1/search?count=6&format=json&name=" + URLEncoder.encode(name, "UTF-8"))
        val r = j.optJSONArray("results") ?: return emptyList()
        return (0 until r.length()).map { i ->
            val p = r.getJSONObject(i)
            Place(p.getString("name"), listOfNotNull(p.optString("admin1").ifBlank { null }, p.optString("country").ifBlank { null })
                .joinToString(", "), p.getDouble("latitude"), p.getDouble("longitude"))
        }
    }

    fun forecast(lat: Double, lon: Double, place: String): Forecast {
        val j = get("https://api.open-meteo.com/v1/forecast?latitude=${round(lat)}&longitude=${round(lon)}" +
            "&current=temperature_2m,relative_humidity_2m,weather_code&hourly=temperature_2m,weather_code" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset,uv_index_max,wind_speed_10m_max,relative_humidity_2m_mean" +
            "&timezone=auto&timeformat=unixtime&forecast_days=7")
        val cur = j.getJSONObject("current")
        val d = j.getJSONObject("daily")
        val h = j.getJSONObject("hourly")
        fun num(o: JSONObject, k: String, i: Int) = o.optJSONArray(k)?.optDouble(i)?.takeUnless { it.isNaN() } ?: 0.0
        val days = (0 until d.getJSONArray("time").length()).map { i ->
            Forecast.Day(num(d, "weather_code", i).toInt(), num(d, "temperature_2m_max", i).roundToInt(),
                num(d, "temperature_2m_min", i).roundToInt(), num(d, "relative_humidity_2m_mean", i).roundToInt(),
                num(d, "uv_index_max", i).roundToInt(), num(d, "wind_speed_10m_max", i).roundToInt(),
                d.getJSONArray("sunrise").getLong(i), d.getJSONArray("sunset").getLong(i))
        }
        val hours = (0 until h.getJSONArray("time").length()).map { i ->
            Triple(h.getJSONArray("time").getLong(i), num(h, "temperature_2m", i).roundToInt(), num(h, "weather_code", i).toInt())
        }
        return Forecast(place, System.currentTimeMillis() / 1000, days, cur.getDouble("temperature_2m").roundToInt(),
            cur.getInt("weather_code"), cur.optDouble("relative_humidity_2m", 0.0).roundToInt(), hours)
    }
}
