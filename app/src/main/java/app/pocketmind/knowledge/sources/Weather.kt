package app.pocketmind.knowledge.sources

import app.pocketmind.knowledge.Http
import app.pocketmind.knowledge.Http.Companion.enc
import app.pocketmind.knowledge.KnowledgeException
import app.pocketmind.knowledge.KnowledgeSource
import org.json.JSONObject

/** Open-Meteo (keyless): geocode a place name, then current conditions + 3-day forecast. */
class WeatherSource(private val http: Http) : KnowledgeSource {
    override val id = "weather"
    override val name = "Open-Meteo weather"
    override val description = "Current weather and 3-day forecast for a place. query = place name."
    override val homepage = "https://open-meteo.com"
    override val terms = "CC BY 4.0"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val place = query.replace(Regex("(?i)\\b(weather|forecast|temperature|rain|in|for|today|tomorrow|this week)\\b"), " ").trim().ifBlank { query }
        val geo = JSONObject(http.get("https://geocoding-api.open-meteo.com/v1/search?name=${enc(place)}&count=1&language=${enc(lang.ifBlank { "en" })}", ttlMs = Http.DAY))
        val r = geo.optJSONArray("results")?.optJSONObject(0) ?: throw KnowledgeException("no place called \"$place\"")
        val lat = r.getDouble("latitude"); val lon = r.getDouble("longitude")
        val w = JSONObject(http.get(
            "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m" +
                "&daily=temperature_2m_max,temperature_2m_min,precipitation_sum,precipitation_probability_max&forecast_days=3&timezone=auto",
            ttlMs = 30 * 60_000L))
        val cur = w.optJSONObject("current")
        val d = w.optJSONObject("daily")
        return buildString {
            appendLine("${r.optString("name")}, ${r.optString("admin1")}, ${r.optString("country")} (lat $lat, lon $lon, timezone ${w.optString("timezone")})")
            cur?.let { appendLine("Now (${it.optString("time")}): ${it.optDouble("temperature_2m")} °C, feels ${it.optDouble("apparent_temperature")} °C, precipitation ${it.optDouble("precipitation")} mm, wind ${it.optDouble("wind_speed_10m")} km/h, WMO code ${it.optInt("weather_code")}") }
            d?.let {
                val days = it.optJSONArray("time")
                for (i in 0 until (days?.length() ?: 0)) {
                    appendLine("${days!!.getString(i)}: ${it.optJSONArray("temperature_2m_min")?.optDouble(i)}–${it.optJSONArray("temperature_2m_max")?.optDouble(i)} °C, " +
                        "rain ${it.optJSONArray("precipitation_sum")?.optDouble(i)} mm (${it.optJSONArray("precipitation_probability_max")?.optInt(i)}%)")
                }
            }
            appendLine("Source: Open-Meteo.com (CC BY 4.0)")
        }
    }
}
