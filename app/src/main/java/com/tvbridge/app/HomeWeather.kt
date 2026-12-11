package com.tvbridge.app

import android.app.Activity
import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.cos
import kotlin.math.hypot

class HomeWeather(private val activity: Activity, private val changed: (Reading?) -> Unit) {
    data class Reading(
        val temperature: Double, val code: Int, val day: Boolean, val observed: Long,
        val high: Double? = null, val low: Double? = null, val dayEnd: Long = 0L,
        val city: String = ""
    )

    private val prefs = activity.getSharedPreferences("home_weather", 0)
    private var reading = loadCachedWeather()
    private var busy = false
    private var nextAttempt = 0L

    private fun loadCachedWeather(): Reading? {
        val cache = prefs.getString("cache", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val wasManual = prefs.contains("manual_place") || !cache?.optString("selection").isNullOrEmpty()
        if (wasManual || prefs.contains("selection_version") || prefs.contains("city")) {
            val edit = prefs.edit().remove("manual_place").remove("selection_version")
                .remove("city").remove("forecast").remove("forecastCity")
            if (wasManual) edit.remove("cache").remove("fetched").remove("auto_at")
            edit.apply()
        }
        return if (wasManual || cache == null) null else runCatching { parse(cache) }.getOrNull()
    }

    fun update() {
        changed(current())
        if (busy) return
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        if (elapsed < nextAttempt) return
        val fetched = prefs.getLong("fetched", 0)
        val city = prefs.getString("auto_city", null)
        val localize = !prefs.getBoolean("auto_city_localized", false)
        if (!localize && city != null && current()?.high != null && fresh(fetched, now, REFRESH)) return
        val autoLat = prefs.getString("auto_lat", null)?.toDoubleOrNull()
        val autoLon = prefs.getString("auto_lon", null)?.toDoubleOrNull()
        val locate = city == null || autoLat == null || autoLon == null ||
            !fresh(prefs.getLong("auto_at", 0), now, LOCATION_AGE)
        nextAttempt = elapsed + REFRESH
        busy = true
        AppThreads.onIo(onRejected = { busy = false; nextAttempt = 0 }) {
            val result = runCatching { fetch(locate, autoLat, autoLon, city.orEmpty(), localize) }
            activity.runOnUiThread {
                busy = false
                if (!alive()) return@runOnUiThread
                val error = result.exceptionOrNull()
                if (error != null) {
                    nextAttempt = SystemClock.elapsedRealtime() + RETRY
                    val failed = generateSequence(error) { it.cause }.last()
                    val stage = if (error.message == "IP lookup failed") "location" else "forecast"
                    CrashReporter.signal(activity, CrashReporter.Signal.WEATHER_FETCH_ERROR,
                        detail = "stage=$stage exception=${failed.javaClass.simpleName}")
                    return@runOnUiThread
                }
                val pair = result.getOrNull() ?: return@runOnUiThread
                reading = pair.first
                prefs.edit().putString("cache", pair.second.toString()).putLong("fetched", System.currentTimeMillis()).apply()
                nextAttempt = SystemClock.elapsedRealtime() +
                    (pair.first.dayEnd - System.currentTimeMillis()).coerceIn(0L, REFRESH)
                changed(current())
            }
        }
    }

    private fun alive() = !activity.isFinishing && !activity.isDestroyed
    private fun current(): Reading? {
        val now = System.currentTimeMillis()
        val cached = reading?.takeIf { freshObservation(it.observed, now) } ?: return null
        return if (cached.high != null && now >= cached.dayEnd) cached.copy(high = null, low = null) else cached
    }

    private fun fetch(locate: Boolean, autoLat: Double?, autoLon: Double?, city: String, localize: Boolean): Pair<Reading, JSONObject> {
        val cached = if (autoLat != null && autoLon != null) coordinates(autoLat, autoLon, city) else null
        val detected = if (locate) locate() else null
        val source = detected ?: cached ?: error("IP lookup failed")
        val localizedCity = if (detected != null || localize) cityInChinese(source) else source.city
        val place = source.copy(city = localizedCity ?: source.city)
        if (detected != null || localize) {
            val edit = prefs.edit().putString("auto_city", place.city).putBoolean("auto_city_localized", localizedCity != null)
            if (detected != null) edit.putString("auto_lat", place.lat.toString())
                .putString("auto_lon", place.lon.toString()).putLong("auto_at", System.currentTimeMillis())
            edit.apply()
        }
        return fetchForecast(place)
    }

    private fun fetchForecast(place: Coordinates): Pair<Reading, JSONObject> = try {
            openMeteo(place)
        } catch (primary: Exception) {
            try {
                wttr(place)
            } catch (fallback: Exception) {
                throw IllegalStateException("${primary.message}; wttr.in ${fallback.message}", fallback)
            }
        }

    private fun openMeteo(place: Coordinates): Pair<Reading, JSONObject> {
        val data = get("https://api.open-meteo.com/v1/forecast?latitude=${place.lat}&longitude=${place.lon}" +
            "&current=temperature_2m,weather_code,is_day&daily=temperature_2m_max,temperature_2m_min" +
            "&forecast_days=1&timezone=auto&timeformat=unixtime")
        val current = data.getJSONObject("current")
        if (data.getJSONObject("current_units").getString("temperature_2m") != "°C") error("Unexpected unit")
        val daily = data.getJSONObject("daily")
        val start = daily.getJSONArray("time").getLong(0) * 1000L
        val end = Calendar.getInstance(TimeZone.getTimeZone(data.getString("timezone"))).apply {
            timeInMillis = start
            add(Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
        val high = daily.getJSONArray("temperature_2m_max").getDouble(0)
        val low = daily.getJSONArray("temperature_2m_min").getDouble(0)
        val observed = current.getLong("time") * 1000L
        check(observed in start until end) { "Invalid daily weather date" }
        return forecast(place, current.getDouble("temperature_2m"), current.getInt("weather_code"),
            current.getInt("is_day") == 1, high, low, observed, end)
    }

    private fun wttr(place: Coordinates): Pair<Reading, JSONObject> {
        val data = get("https://wttr.in/${place.lat},${place.lon}?format=j1")
        val current = data.getJSONArray("current_condition").getJSONObject(0)
        val now = System.currentTimeMillis()
        val utc = TimeZone.getTimeZone("UTC")
        val utcDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = utc }.format(Date(now))
        val utcTime = SimpleDateFormat("yyyy-MM-dd hh:mm a", Locale.US).apply {
            timeZone = utc
            isLenient = false
        }
        val report = utcTime.parse("$utcDate ${current.getString("observation_time")}")?.time
            ?: error("Missing observation time")
        val dayMs = 24 * 60 * 60_000L
        val latest = now + OBSERVATION_SKEW
        val observed = when {
            report + dayMs <= latest -> report + dayMs
            report <= latest -> report
            else -> report - dayMs
        }

        val localDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
        val today = localDate.format(Date(now))
        val days = data.getJSONArray("weather")
        val daily = (0 until days.length()).asSequence().map(days::getJSONObject)
            .firstOrNull { it.optString("date") == today } ?: error("No forecast for today")
        val end = Calendar.getInstance(localDate.timeZone).apply {
            time = localDate.parse(today) ?: error("Invalid forecast date")
            add(Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
        val localTime = SimpleDateFormat("yyyy-MM-dd hh:mm a", Locale.US)
        val astronomy = daily.getJSONArray("astronomy").getJSONObject(0)
        val sunrise = runCatching { localTime.parse("$today ${astronomy.getString("sunrise")}")?.time }.getOrNull()
        val sunset = runCatching { localTime.parse("$today ${astronomy.getString("sunset")}")?.time }.getOrNull()
        val day = sunrise != null && sunset != null && now in sunrise until sunset
        return forecast(place, current.getDouble("temp_C"), wttrCode(current.getInt("weatherCode")), day,
            daily.getDouble("maxtempC"), daily.getDouble("mintempC"), observed, end)
    }

    private fun forecast(
        place: Coordinates, temperature: Double, code: Int, day: Boolean,
        high: Double, low: Double, observed: Long, end: Long
    ): Pair<Reading, JSONObject> {
        check(low in -100.0..high && high <= 70.0) { "Invalid daily weather" }
        val cache = JSONObject().put("high", high).put("low", low).put("day_end", end)
            .put("temperature", temperature).put("city", place.city).put("code", code).put("day", day)
            .put("observed", observed)
        val result = parse(cache)
        if (!freshObservation(result.observed, System.currentTimeMillis())) error("Stale weather")
        return result to cache
    }

    private fun locate(): Coordinates? = runCatching {
        val ip = get("https://free.freeipapi.com/api/v1/json")
        coordinates(ip.getDouble("latitude"), ip.getDouble("longitude"), ip.optString("cityName"))
    }.getOrNull() ?: runCatching {
        val ip = get("https://ipwho.is/")
        if (!ip.optBoolean("success", true)) error("ipwho failed")
        coordinates(ip.getDouble("latitude"), ip.getDouble("longitude"), ip.optString("city"))
    }.getOrNull() ?: runCatching {
        val ip = get("https://ipinfo.io/json")
        val loc = ip.getString("loc").split(',')
        coordinates(loc[0].toDouble(), loc[1].toDouble(), ip.optString("city"))
    }.getOrNull()

    private fun coordinates(lat: Double, lon: Double, city: String) =
        Coordinates(lat, lon, city.trim().take(36)).takeIf { lat in -90.0..90.0 && lon in -180.0..180.0 }

    private fun cityInChinese(place: Coordinates): String? {
        if (place.city.length < 2 || place.city.any { it in '一'..'鿿' }) return place.city
        return runCatching {
            val query = URLEncoder.encode(place.city, "UTF-8")
            val results = get("https://geocoding-api.open-meteo.com/v1/search?name=$query&count=10&language=zh")
                .optJSONArray("results") ?: return@runCatching place.city
            var nearest = 60.0
            var name = place.city
            val longitudeScale = 111 * cos(Math.toRadians(place.lat))
            for (i in 0 until results.length()) {
                val candidate = results.getJSONObject(i)
                val latitudeDelta = (candidate.getDouble("latitude") - place.lat) * 111
                val longitudeDelta = (candidate.getDouble("longitude") - place.lon) * longitudeScale
                val distance = hypot(latitudeDelta, longitudeDelta)
                if (distance < nearest) {
                    nearest = distance
                    name = candidate.getString("name")
                }
            }
            name
        }.getOrNull()
    }

    private fun parse(json: JSONObject): Reading {
        val temperature = json.getDouble("temperature")
        val code = json.getInt("code")
        if (!valid(temperature, code)) error("Invalid weather")
        return Reading(temperature, code, json.getBoolean("day"), json.getLong("observed"),
            json.optDouble("high").takeIf { it in -100.0..70.0 }, json.optDouble("low").takeIf { it in -100.0..70.0 },
            json.optLong("day_end"), json.optString("city"))
    }

    private fun get(url: String): JSONObject = try {
        JSONObject(getOnce(activity, url))
    } catch (e: Exception) {
        throw IllegalStateException("${URL(url).host} ${e.javaClass.simpleName}: ${e.message}", e)
    }

    private data class Coordinates(val lat: Double, val lon: Double, val city: String)

    companion object {
        private fun getOnce(context: android.content.Context, url: String): String {
            LegacyTls.install(context.applicationContext)
            val request = URL(url).openConnection() as HttpURLConnection
            try {
                LegacyTls.configure(request)
                request.instanceFollowRedirects = false
                request.setRequestProperty("User-Agent", "OneTV/Weather")
                    request.connectTimeout = 5_000
                request.readTimeout = 5_000
                val status = request.responseCode
                check(status == 200) { "HTTP $status" }
                val data = ByteArrayOutputStream()
                request.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        check(data.size() + count <= 262_144)
                        data.write(buffer, 0, count)
                    }
                }
                return data.toString("UTF-8")
            } finally {
                request.disconnect()
            }
        }

        private const val REFRESH = 30 * 60_000L
        private const val RETRY = 5 * 60_000L
        private const val MAX_AGE = 2 * 60 * 60_000L
        private const val LOCATION_AGE = 24 * 60 * 60_000L

        private const val OBSERVATION_SKEW = 15 * 60_000L
        private fun freshObservation(at: Long, now: Long) = at > 0 && now - at in -OBSERVATION_SKEW until MAX_AGE
        private fun fresh(at: Long, now: Long, age: Long) = at > 0 && now >= at && now - at < age
        private fun valid(temperature: Double, code: Int) =
            temperature.isFinite() && temperature in -100.0..70.0 && description(code).isNotEmpty()

        private fun wttrCode(code: Int) = when (code) {
            113 -> 0
            116 -> 2
            119, 122 -> 3
            143, 248, 260 -> 45
            176, 263, 266 -> 51
            185, 281, 284, 311, 314 -> 66
            293, 296, 353 -> 61
            299, 302, 356 -> 63
            305, 308, 359 -> 65
            179, 182, 317, 320, 323, 326, 362, 365, 368 -> 71
            329, 332, 371 -> 73
            227, 230, 335, 338 -> 75
            350, 374, 377 -> 77
            200, 386, 389, 392, 395 -> 95
            else -> error("Unknown wttr.in weather code")
        }

        fun icon(code: Int, day: Boolean) = when {
            code == 0 -> if (day) "sun" else "moon"
            code == 1 || code == 2 -> "partly"
            code == 3 -> "cloud"
            code == 45 || code == 48 -> "fog"
            code >= 95 -> "storm"
            code in 71..77 || code == 85 || code == 86 -> "snow"
            else -> "rain"
        }

        fun description(code: Int) = when (code) {
            0 -> "晴"
            1 -> "晴间多云"
            2 -> "多云"
            3 -> "阴"
            45, 48 -> "雾"
            51, 53, 55 -> "毛毛雨"
            56, 57, 66, 67 -> "冻雨"
            61 -> "小雨"
            63 -> "中雨"
            65 -> "大雨"
            71 -> "小雪"
            73 -> "中雪"
            75 -> "大雪"
            77 -> "雪粒"
            80, 81, 82 -> "阵雨"
            85, 86 -> "阵雪"
            95 -> "雷雨"
            96, 99 -> "雷雨冰雹"
            else -> ""
        }
    }
}
