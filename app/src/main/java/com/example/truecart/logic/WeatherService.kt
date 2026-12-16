package com.example.truecart.logic

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Result from a weather API call.
 */
data class WeatherData(
    /** True if it is currently raining or drizzling */
    val isRaining: Boolean,
    /** Rain volume in mm for the last hour (0 if no rain) */
    val rainMmPerHour: Double,
    /** Human-readable description, e.g. "light rain", "heavy rain" */
    val description: String,
    /** City name returned by the API */
    val cityName: String,
    /** OpenWeatherMap weather condition ID (5xx = rain, 2xx = thunderstorm, 3xx = drizzle) */
    val conditionId: Int
) {
    /**
     * Surge classification based on rain intensity.
     *   NONE    → no rain
     *   LIGHT   → drizzle / light rain (<2.5 mm/h)
     *   MODERATE→ moderate rain (2.5–7.5 mm/h)
     *   HEAVY   → heavy/thunderstorm (>7.5 mm/h)
     */
    val surgeCategory: RainSurgeCategory
        get() = when {
            !isRaining                -> RainSurgeCategory.NONE
            rainMmPerHour < 2.5      -> RainSurgeCategory.LIGHT
            rainMmPerHour < 7.5      -> RainSurgeCategory.MODERATE
            else                     -> RainSurgeCategory.HEAVY
        }
}

enum class RainSurgeCategory { NONE, LIGHT, MODERATE, HEAVY }

/**
 * Lightweight weather fetcher using OpenWeatherMap free-tier API.
 *
 * ⚠️  Replace [API_KEY] with your own key from https://openweathermap.org/api
 *     (Free plan: 1,000,000 calls/month — plenty for personal use)
 */
class WeatherService {

    companion object {
        val API_KEY: String
            get() = com.example.truecart.BuildConfig.OWM_API_KEY

        private const val TAG = "TrueCartWeather"
        /** Cache weather for 30 minutes to avoid hammering the API */
        private const val CACHE_DURATION_MS = 30 * 60 * 1000L
    }

    private var cachedData: WeatherData? = null
    private var lastFetchTime = 0L

    /** Returns cached data if fresh, otherwise fetches from network. */
    suspend fun getWeather(lat: Double, lon: Double): WeatherData? {
        val now = System.currentTimeMillis()
        if (cachedData != null && (now - lastFetchTime) < CACHE_DURATION_MS) {
            Log.d(TAG, "Returning cached weather: ${cachedData!!.description} in ${cachedData!!.cityName}")
            return cachedData
        }
        return fetchFromNetwork(lat, lon).also {
            if (it != null) {
                cachedData = it
                lastFetchTime = now
            }
        }
    }

    /** Returns cached data if fresh, otherwise fetches by city name. */
    suspend fun getWeatherByCity(city: String): WeatherData? {
        val now = System.currentTimeMillis()
        if (cachedData != null && (now - lastFetchTime) < CACHE_DURATION_MS) {
            return cachedData
        }
        return fetchFromNetworkByCity(city).also {
            if (it != null) {
                cachedData = it
                lastFetchTime = now
            }
        }
    }

    /** Immediately returns last cached data without network call (may be null or stale). */
    fun getCachedWeather(): WeatherData? = cachedData

    private suspend fun fetchFromNetwork(lat: Double, lon: Double): WeatherData? =
        withContext(Dispatchers.IO) {
            val key = API_KEY
            if (key.isBlank()) {
                Log.w(TAG, "OWM_API_KEY is blank — skipping weather fetch")
                return@withContext null
            }
            try {
                val urlStr = "https://api.openweathermap.org/data/2.5/weather" +
                        "?lat=$lat&lon=$lon&appid=$key&units=metric"
                parseResponse(fetch(urlStr))
            } catch (e: Exception) {
                Log.e(TAG, "Weather fetch failed (lat/lon)", e)
                null
            }
        }

    private suspend fun fetchFromNetworkByCity(city: String): WeatherData? =
        withContext(Dispatchers.IO) {
            val key = API_KEY
            if (key.isBlank()) {
                Log.w(TAG, "OWM_API_KEY is blank — skipping weather fetch")
                return@withContext null
            }
            try {
                val encoded = java.net.URLEncoder.encode(city, "UTF-8")
                val urlStr = "https://api.openweathermap.org/data/2.5/weather" +
                        "?q=$encoded&appid=$key&units=metric"
                parseResponse(fetch(urlStr))
            } catch (e: Exception) {
                Log.e(TAG, "Weather fetch failed (city)", e)
                null
            }
        }

    private fun fetch(urlStr: String): String? {
        val conn = URL(urlStr).openConnection() as HttpsURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout    = 5_000
        return try {
            if (conn.responseCode == 200) {
                conn.inputStream.bufferedReader().readText()
            } else {
                Log.w(TAG, "Weather API returned HTTP ${conn.responseCode}")
                null
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseResponse(json: String?): WeatherData? {
        if (json == null) return null
        return try {
            val root        = JSONObject(json)
            val weatherArr  = root.getJSONArray("weather")
            val weatherObj  = weatherArr.getJSONObject(0)
            val conditionId = weatherObj.getInt("id")
            val description = weatherObj.getString("description")
            val cityName    = root.optString("name", "Unknown")

            // Rain volume — OWM puts "rain" object with "1h" key only when raining
            val rainObj   = root.optJSONObject("rain")
            val rainMm    = rainObj?.optDouble("1h", 0.0) ?: 0.0

            // Condition IDs: 2xx=thunderstorm, 3xx=drizzle, 5xx=rain
            val isRaining = conditionId in 200..299 || conditionId in 300..399 || conditionId in 500..599

            Log.d(TAG, "Weather parsed: city=$cityName, id=$conditionId ($description), rain=${rainMm}mm/h, isRaining=$isRaining")

            WeatherData(
                isRaining     = isRaining,
                rainMmPerHour = rainMm,
                description   = description,
                cityName      = cityName,
                conditionId   = conditionId
            )
        } catch (e: Exception) {
            Log.e(TAG, "Weather JSON parse failed", e)
            null
        }
    }
}
