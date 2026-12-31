package com.jarvis.assistant

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.roundToInt

object JarvisWeather {
    private const val PREFS = "jarvis_v3_weather"
    private const val KEY_CITY = "city"

    fun getCity(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CITY, "İstanbul")?.trim().orEmpty().ifEmpty { "İstanbul" }

    fun setCity(ctx: Context, city: String) {
        val clean = city.trim().ifEmpty { "İstanbul" }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_CITY, clean).apply()
    }

    private fun httpGet(urlStr: String): JSONObject? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6000
            readTimeout = 8000
        }
        return try {
            if (conn.responseCode !in 200..299) null
            else {
                val raw = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                if (raw.isBlank()) null else JSONObject(raw)
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun fetchSummary(ctx: Context, cityOverride: String? = null, shortMode: Boolean = false): String {
        val city = cityOverride?.trim().takeUnless { it.isNullOrEmpty() } ?: getCity(ctx)
        val enc = URLEncoder.encode(city, "UTF-8")
        val geo = httpGet("https://geocoding-api.open-meteo.com/v1/search?name=$enc&count=1&language=tr&format=json")
            ?: return "Hava durumu sunucusuna şu an ulaşılamıyor."
        val results = geo.optJSONArray("results")
        if (results == null || results.length() == 0) {
            return "\"$city\" şehri bulunamadı. Şehir adını tekrar deneyin."
        }
        val loc = results.getJSONObject(0)
        val lat = loc.optDouble("latitude")
        val lon = loc.optDouble("longitude")
        val label = loc.optString("name", city)
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=1"
        val data = httpGet(url) ?: return "$label için hava verisi alınamadı."
        val cur = data.optJSONObject("current") ?: return "$label için anlık veri eksik."
        val temp = cur.optDouble("temperature_2m").roundToInt()
        val feel = cur.optDouble("apparent_temperature").roundToInt()
        val hum = cur.optInt("relative_humidity_2m")
        val wind = cur.optDouble("wind_speed_10m").roundToInt()
        val code = cur.optInt("weather_code", -1)
        val desc = wmoText(code)

        val daily = data.optJSONObject("daily")
        val tMax = daily?.optJSONArray("temperature_2m_max")?.optDouble(0)?.roundToInt()
        val tMin = daily?.optJSONArray("temperature_2m_min")?.optDouble(0)?.roundToInt()
        val rainProb = daily?.optJSONArray("precipitation_probability_max")?.optInt(0) ?: 0
        val wetCode = code in 51..67 || code in 71..86 || code >= 95
        val umbrella = if (rainProb >= 40 || wetCode) " Şemsiye almanız iyi olur." else " Şemsiye gerekmiyor."

        if (shortMode) {
            return "$label: $temp°C, $desc, yağış ihtimali %$rainProb.$umbrella"
        }
        val range = if (tMin != null && tMax != null) " Gün içi $tMin°C / $tMax°C." else ""
        return "$label şu an $temp°C (hissedilen $feel°C), $desc. Nem %$hum, rüzgar $wind km/s.$range Yağış ihtimali %$rainProb.$umbrella"
    }

    private fun wmoText(code: Int): String = when (code) {
        0 -> "açık"
        1 -> "az bulutlu"
        2 -> "parçalı bulutlu"
        3 -> "kapalı"
        45, 48 -> "sisli"
        51, 53, 55, 56, 57 -> "çisenti"
        61, 63, 65, 66, 67 -> "yağmurlu"
        71, 73, 75, 77 -> "karlı"
        80, 81, 82 -> "sağanak yağışlı"
        85, 86 -> "kar sağanağı"
        95, 96, 99 -> "gök gürültülü fırtına"
        else -> "değişken"
    }
}
