package com.serban.hearthlauncher.data

import android.content.Context
import com.serban.hearthlauncher.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

data class WeatherDayForecast(
    val dayLabel: String,
    val weatherCode: Int,
    val tempMaxC: Int,
    val tempMinC: Int,
    val precipProb: Int,
)

data class WeatherSnapshot(
    val tempC: Int,
    val feelsLikeC: Int,
    val weatherCode: Int,
    val conditionLabel: String,
    val windKmh: Int,
    val isDay: Boolean,
    val city: String,
    val highC: Int,
    val lowC: Int,
    val precipProb: Int,
    val daily: List<WeatherDayForecast>,
    val fetchedAt: Long,
)

data class GeoLocationResult(
    val name: String,
    val country: String,
    val admin1: String,
    val lat: Double,
    val lon: Double,
) {
    fun displayLabel(): String {
        return listOf(name, admin1, country)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
    }
}

class WeatherRepository(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getCachedTemp(): String? {
        getCachedSnapshot()?.let { return "${it.tempC}°" }
        return prefs.getString(KEY_TEMP, null)?.takeIf { it.isNotBlank() }
    }

    fun getCustomCityName(): String? {
        return prefs.getString(KEY_CUSTOM_CITY, null)?.takeIf { it.isNotBlank() }
    }

    fun setCustomLocation(name: String, lat: Double, lon: Double) {
        prefs.edit()
            .putString(KEY_CUSTOM_CITY, name.trim())
            .putString(KEY_CUSTOM_LAT, lat.toString())
            .putString(KEY_CUSTOM_LON, lon.toString())
            .putLong(KEY_TS, 0L)
            .apply()
    }

    fun clearCustomLocation() {
        prefs.edit()
            .remove(KEY_CUSTOM_CITY)
            .remove(KEY_CUSTOM_LAT)
            .remove(KEY_CUSTOM_LON)
            .putLong(KEY_TS, 0L)
            .apply()
    }

    fun getCachedSnapshot(): WeatherSnapshot? {
        val raw = prefs.getString(KEY_SNAPSHOT_JSON, null) ?: return null
        return runCatching { parseSnapshotJson(JSONObject(raw)) }.getOrNull()
    }

    suspend fun refreshIfStale(force: Boolean = false): String? {
        val snapshot = refreshSnapshot(force = force)
        return snapshot?.let { "${it.tempC}°" } ?: getCachedTemp()
    }

    suspend fun refreshSnapshot(force: Boolean = false): WeatherSnapshot? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val lastFetch = prefs.getLong(KEY_TS, 0L)
        val cached = getCachedSnapshot()
        if (!force && cached != null && (now - lastFetch) < TTL_MS) {
            return@withContext cached
        }

        val customCity = getCustomCityName()
        val customLat = prefs.getString(KEY_CUSTOM_LAT, null)?.toDoubleOrNull()
        val customLon = prefs.getString(KEY_CUSTOM_LON, null)?.toDoubleOrNull()

        val resolvedLoc = if (customCity != null && customLat != null && customLon != null) {
            Triple(customLat, customLon, customCity)
        } else {
            fetchApproxLocation() ?: return@withContext cached
        }

        val snapshot = fetchWeather(
            lat = resolvedLoc.first,
            lon = resolvedLoc.second,
            city = resolvedLoc.third,
            fetchedAt = now,
        ) ?: return@withContext cached

        prefs.edit()
            .putString(KEY_SNAPSHOT_JSON, serializeSnapshot(snapshot).toString())
            .putString(KEY_TEMP, "${snapshot.tempC}°")
            .putLong(KEY_TS, now)
            .apply()

        snapshot
    }

    suspend fun searchCities(query: String): List<GeoLocationResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withContext emptyList()
        runCatching {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            val url = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=5&language=en&format=json"
            val json = httpGet(url) ?: return@withContext emptyList()
            val results = JSONObject(json).optJSONArray("results") ?: return@withContext emptyList()
            val out = mutableListOf<GeoLocationResult>()
            for (i in 0 until results.length()) {
                val obj = results.optJSONObject(i) ?: continue
                val name = obj.optString("name").trim()
                val lat = obj.optDouble("latitude", Double.NaN)
                val lon = obj.optDouble("longitude", Double.NaN)
                if (name.isBlank() || lat.isNaN() || lon.isNaN()) continue
                out.add(
                    GeoLocationResult(
                        name = name,
                        country = obj.optString("country").trim(),
                        admin1 = obj.optString("admin1").trim(),
                        lat = lat,
                        lon = lon,
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun fetchApproxLocation(): Triple<Double, Double, String>? {
        runCatching {
            val json = httpGet("https://ipwho.is/")
            if (json != null) {
                val obj = JSONObject(json)
                if (obj.optBoolean("success", true)) {
                    val lat = obj.optDouble("latitude", Double.NaN)
                    val lon = obj.optDouble("longitude", Double.NaN)
                    val city = obj.optString("city").trim().ifBlank { "Local" }
                    if (!lat.isNaN() && !lon.isNaN()) return Triple(lat, lon, city)
                }
            }
        }
        runCatching {
            val json = httpGet("https://ipapi.co/json/")
            if (json != null) {
                val obj = JSONObject(json)
                if (!obj.optBoolean("error", false)) {
                    val lat = obj.optDouble("latitude", Double.NaN)
                    val lon = obj.optDouble("longitude", Double.NaN)
                    val city = obj.optString("city").trim().ifBlank { "Local" }
                    if (!lat.isNaN() && !lon.isNaN()) return Triple(lat, lon, city)
                }
            }
        }
        runCatching {
            val json = httpGet("https://freeipapi.com/api/json")
            if (json != null) {
                val obj = JSONObject(json)
                val lat = obj.optDouble("latitude", Double.NaN)
                val lon = obj.optDouble("longitude", Double.NaN)
                val city = obj.optString("cityName").trim().ifBlank { "Local" }
                if (!lat.isNaN() && !lon.isNaN()) return Triple(lat, lon, city)
            }
        }
        return null
    }

    private fun fetchWeather(lat: Double, lon: Double, city: String, fetchedAt: Long): WeatherSnapshot? {
        return runCatching {
            val url =
                "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m,is_day" +
                    "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                    "&forecast_days=4&timezone=auto"
            val json = httpGet(url) ?: return null
            val root = JSONObject(json)
            val current = root.optJSONObject("current") ?: return null
            val tempC = current.optDouble("temperature_2m", Double.NaN).takeIf { !it.isNaN() }?.roundToInt()
                ?: return null
            val feelsLikeC = current.optDouble("apparent_temperature", tempC.toDouble()).roundToInt()
            val weatherCode = current.optInt("weather_code", 0)
            val windKmh = current.optDouble("wind_speed_10m", 0.0).roundToInt()
            val isDay = current.optInt("is_day", 1) == 1

            val dailyObj = root.optJSONObject("daily")
            val times = dailyObj?.optJSONArray("time")
            val codes = dailyObj?.optJSONArray("weather_code")
            val maxArr = dailyObj?.optJSONArray("temperature_2m_max")
            val minArr = dailyObj?.optJSONArray("temperature_2m_min")
            val precipArr = dailyObj?.optJSONArray("precipitation_probability_max")

            val today = LocalDate.now()
            val dayFmt = DateTimeFormatter.ofPattern("EEE", Locale.getDefault())
            val dailyList = mutableListOf<WeatherDayForecast>()
            val count = times?.length() ?: 0
            for (i in 0 until minOf(count, 4)) {
                val dateStr = times?.optString(i).orEmpty()
                val label = runCatching {
                    val d = LocalDate.parse(dateStr)
                    when {
                        d == today -> "Today"
                        d == today.plusDays(1) -> "Tomorrow"
                        else -> d.format(dayFmt)
                    }
                }.getOrDefault(if (i == 0) "Today" else "Day ${i + 1}")

                dailyList.add(
                    WeatherDayForecast(
                        dayLabel = label,
                        weatherCode = codes?.optInt(i, weatherCode) ?: weatherCode,
                        tempMaxC = maxArr?.optDouble(i, tempC.toDouble())?.roundToInt() ?: tempC,
                        tempMinC = minArr?.optDouble(i, tempC.toDouble())?.roundToInt() ?: tempC,
                        precipProb = precipArr?.optInt(i, 0) ?: 0,
                    )
                )
            }

            val todayForecast = dailyList.firstOrNull()
            WeatherSnapshot(
                tempC = tempC,
                feelsLikeC = feelsLikeC,
                weatherCode = weatherCode,
                conditionLabel = mapWmoCondition(weatherCode),
                windKmh = windKmh,
                isDay = isDay,
                city = city,
                highC = todayForecast?.tempMaxC ?: tempC,
                lowC = todayForecast?.tempMinC ?: tempC,
                precipProb = todayForecast?.precipProb ?: 0,
                daily = dailyList,
                fetchedAt = fetchedAt,
            )
        }.getOrNull()
    }

    private fun serializeSnapshot(s: WeatherSnapshot): JSONObject {
        val dailyArr = JSONArray()
        s.daily.forEach { d ->
            dailyArr.put(
                JSONObject().apply {
                    put("dayLabel", d.dayLabel)
                    put("weatherCode", d.weatherCode)
                    put("tempMaxC", d.tempMaxC)
                    put("tempMinC", d.tempMinC)
                    put("precipProb", d.precipProb)
                }
            )
        }
        return JSONObject().apply {
            put("tempC", s.tempC)
            put("feelsLikeC", s.feelsLikeC)
            put("weatherCode", s.weatherCode)
            put("conditionLabel", s.conditionLabel)
            put("windKmh", s.windKmh)
            put("isDay", s.isDay)
            put("city", s.city)
            put("highC", s.highC)
            put("lowC", s.lowC)
            put("precipProb", s.precipProb)
            put("daily", dailyArr)
            put("fetchedAt", s.fetchedAt)
        }
    }

    private fun parseSnapshotJson(obj: JSONObject): WeatherSnapshot {
        val dailyArr = obj.optJSONArray("daily") ?: JSONArray()
        val daily = mutableListOf<WeatherDayForecast>()
        for (i in 0 until dailyArr.length()) {
            val d = dailyArr.optJSONObject(i) ?: continue
            daily.add(
                WeatherDayForecast(
                    dayLabel = d.optString("dayLabel", "Day"),
                    weatherCode = d.optInt("weatherCode", 0),
                    tempMaxC = d.optInt("tempMaxC", 0),
                    tempMinC = d.optInt("tempMinC", 0),
                    precipProb = d.optInt("precipProb", 0),
                )
            )
        }
        return WeatherSnapshot(
            tempC = obj.optInt("tempC", 0),
            feelsLikeC = obj.optInt("feelsLikeC", 0),
            weatherCode = obj.optInt("weatherCode", 0),
            conditionLabel = obj.optString("conditionLabel", "Clear"),
            windKmh = obj.optInt("windKmh", 0),
            isDay = obj.optBoolean("isDay", true),
            city = obj.optString("city", "Local"),
            highC = obj.optInt("highC", 0),
            lowC = obj.optInt("lowC", 0),
            precipProb = obj.optInt("precipProb", 0),
            daily = daily,
            fetchedAt = obj.optLong("fetchedAt", 0L),
        )
    }

    private fun httpGet(urlString: String): String? {
        val conn = (URL(urlString).openConnection() as? HttpURLConnection) ?: return null
        return try {
            conn.connectTimeout = 4500
            conn.readTimeout = 4500
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "HearthTVLauncher/4.0")
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val PREFS_NAME = "hearth_weather_prefs"
        private const val KEY_TEMP = "cached_temp"
        private const val KEY_SNAPSHOT_JSON = "cached_snapshot_json"
        private const val KEY_TS = "cached_ts"
        private const val KEY_CUSTOM_CITY = "custom_city_name"
        private const val KEY_CUSTOM_LAT = "custom_city_lat"
        private const val KEY_CUSTOM_LON = "custom_city_lon"
        private const val TTL_MS = 30 * 60 * 1000L

        fun mapWmoCondition(code: Int): String = when (code) {
            0 -> "Clear"
            1 -> "Mostly clear"
            2 -> "Partly cloudy"
            3 -> "Overcast"
            45, 48 -> "Fog"
            51, 53, 55 -> "Drizzle"
            56, 57 -> "Freezing drizzle"
            61, 63, 65 -> "Rain"
            66, 67 -> "Freezing rain"
            71, 73, 75, 77 -> "Snow"
            80, 81, 82 -> "Showers"
            85, 86 -> "Snow showers"
            95, 96, 99 -> "Thunderstorm"
            else -> "Fair"
        }

        fun mapWmoIconRes(code: Int, isDay: Boolean): Int = when (code) {
            0, 1 -> if (isDay) R.drawable.ic_weather_clear else R.drawable.ic_weather_night
            2 -> R.drawable.ic_weather_partly_cloudy
            3 -> R.drawable.ic_weather_cloudy
            45, 48 -> R.drawable.ic_weather_fog
            51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82 -> R.drawable.ic_weather_rain
            71, 73, 75, 77, 85, 86 -> R.drawable.ic_weather_snow
            95, 96, 99 -> R.drawable.ic_weather_storm
            else -> if (isDay) R.drawable.ic_weather_partly_cloudy else R.drawable.ic_weather_night
        }
    }
}
