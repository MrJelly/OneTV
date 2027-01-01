package com.tvbridge.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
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

internal object HomeWeatherPolicy {
    const val RETRY_MS = 5 * 60_000L
    const val REFRESH_MS = 30 * 60_000L
    const val MAX_AGE_MS = 2 * 60 * 60_000L
    const val OBSERVATION_SKEW_MS = 15 * 60_000L
    fun shouldRefreshMissing(busy: Boolean, hasReading: Boolean, elapsed: Long, retryAfter: Long) =
        !busy && !hasReading && elapsed >= retryAfter
    fun useCachedForecast(force:Boolean,completeAndFresh:Boolean,fetched:Long,now:Long) =
        !force && completeAndFresh &&
            fetched>0 && now-fetched in 0L until REFRESH_MS
    fun freshObservation(observed: Long, now: Long) =
        observed > 0 && now - observed in -OBSERVATION_SKEW_MS until MAX_AGE_MS
    fun observationAnchor(observed:Long,now:Long,elapsed:Long):Long? =
        if(freshObservation(observed,now)) elapsed-(now-observed) else null
    fun freshReading(observed: Long, dayEnd: Long, now: Long) =
        freshObservation(observed, now) && (dayEnd == 0L || now < dayEnd)
    fun displayable(observed: Long, dayEnd: Long, now: Long) =
        observed > 0 && observed <= now + OBSERVATION_SKEW_MS &&
            (freshObservation(observed, now) || (dayEnd > 0 && now < dayEnd))
    fun nextDelay(now: Long, observed: Long, dayEnd: Long): Long {
        var delay = REFRESH_MS
        if (dayEnd > 0) delay = minOf(delay, dayEnd - now)
        val expiry = observed + MAX_AGE_MS - now
        if (expiry > 0) delay = minOf(delay, expiry)
        return delay.coerceAtLeast(0L)
    }
    fun failureReason(error: Throwable): String {
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        val names = chain.map { it.javaClass.simpleName }
        val messages = chain.mapNotNull { it.message }
        val text = messages.joinToString(" ")
        val http = Regex("HTTP (\\d{3})").find(text)?.groupValues?.get(1)
        return when {
            "Stale weather" in text -> "stale"
            http != null -> "http_$http"
            names.any { it == "SocketTimeoutException" || it == "InterruptedIOException" } -> "timeout"
            names.any { it.contains("SSL") || it.contains("Certificate") || it.contains("CertPath") } -> "tls"
            names.any { it == "UnknownHostException" } -> "dns"
            names.any { it == "ConnectException" || it == "SocketException" } -> "connect"
            text.contains("IP lookup failed") -> "location"
            names.any { it == "JSONException" || it == "NumberFormatException" || it == "ParseException" } -> "parse"
            messages.any {
                it.contains("Invalid") || it.contains("Unexpected") || it.contains("Missing") ||
                    it.contains("No forecast") || it.contains("Unknown wttr")
            } -> "parse"
            else -> "other"
        }
    }
}

class HomeWeather(private val activity: Activity, private val changed: (Reading?) -> Unit) {
    data class Reading(
        val temperature: Double, val code: Int, val day: Boolean?, val observed: Long,
        val high: Double? = null, val low: Double? = null, val dayEnd: Long = 0L,
        val city: String = ""
    )
    data class CityChoice(
        val name: String, val detail: String, val lat: Double, val lon: Double, val timezone: String? = null
    )

    private val prefs = activity.getSharedPreferences("home_weather", 0)
    private var reading = loadCachedWeather()
    private var observedAtElapsed:Long? = null
    private var recoveryPending = false
    private var busy = false
    @Volatile private var selectionGeneration = 0L
    private var nextAttempt = 0L
    private var retryAfter = 0L
    private var consecutiveFailures = 0
    private var lastRecoveryAt = 0L
    private var networkCallback: Any? = null
    private val recoveryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            onEnvironmentRecovered()
        }
    }

    init {
        val filter = IntentFilter(Intent.ACTION_TIME_CHANGED)
        if (Build.VERSION.SDK_INT < 21) filter.addAction(ConnectivityManager.CONNECTIVITY_ACTION)
        runCatching { Receivers.register(activity, recoveryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }
        if (Build.VERSION.SDK_INT >= 21) {
            val manager = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    AppThreads.main.post { if (alive()) onEnvironmentRecovered() }
                }
            }
            networkCallback = callback
            runCatching {
                if (Build.VERSION.SDK_INT >= 24) manager?.registerDefaultNetworkCallback(callback)
                else manager?.registerNetworkCallback(
                    android.net.NetworkRequest.Builder()
                        .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback)
            }
        }
    }

    fun close() {
        runCatching { activity.unregisterReceiver(recoveryReceiver) }
        if (Build.VERSION.SDK_INT >= 21) {
            val manager = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val callback = networkCallback as? ConnectivityManager.NetworkCallback
            if (callback != null) runCatching { manager?.unregisterNetworkCallback(callback) }
        }
        networkCallback = null
    }

    private fun onEnvironmentRecovered(retryFailedRequest:Boolean=false) {
        if (busy) {
            recoveryPending = true
            return
        }
        if (!retryFailedRequest && hasFreshReading()) {
            changed(current())
            return
        }
        val elapsed = SystemClock.elapsedRealtime()
        if (!retryFailedRequest && elapsed - lastRecoveryAt < 3_000L) return
        lastRecoveryAt = elapsed
        retryAfter = 0L
        nextAttempt = 0L
        update(force=retryFailedRequest)
    }

    fun refreshIfMissing() {
        if (!HomeWeatherPolicy.shouldRefreshMissing(busy, hasFreshReading(), SystemClock.elapsedRealtime(), retryAfter)) return
        nextAttempt = 0
        update()
    }

    private fun loadCachedWeather(): Reading? {
        val cache = prefs.getString("cache", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val wasManual = prefs.contains("manual_place") || !cache?.optString("selection").isNullOrEmpty()
        if (wasManual || prefs.contains("selection_version") || prefs.contains("city")) {
            val edit = prefs.edit().remove("manual_place").remove("selection_version")
                .remove("city").remove("forecast").remove("forecastCity")
            if (wasManual) edit.remove("cache").remove("fetched").remove("auto_at")
            edit.apply()
        }
        if (wasManual || cache == null) return null
        val manual = manualPlace(prefs)
        if (manual == null && (prefs.contains("manual_city") || cache.has("manualLat"))) return null
        if (manual != null && (cache.optString("city") != manual.city ||
                cache.has("manualLat") && (cache.optDouble("manualLat")!=manual.lat || cache.optDouble("manualLon")!=manual.lon))) return null
        return runCatching { parse(cache) }.getOrNull()
    }

    fun reload() {
        selectionGeneration++
        reading = loadCachedWeather()
        observedAtElapsed = null
        recoveryPending = false
        nextAttempt = 0
        retryAfter = 0
        consecutiveFailures = 0
        update()
    }

    fun update(force:Boolean=false) {
        val cached=current()
        changed(cached)
        if (busy) return
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        if (elapsed < nextAttempt) return
        val manual = manualPlace(prefs)
        val generation = selectionGeneration
        val fetched = prefs.getLong("fetched", 0)
        val freshCache=HomeWeatherPolicy.useCachedForecast(force,cached?.high!=null&&hasFreshReading(),fetched,now)
        if (manual != null) {
            if (freshCache) return
            nextAttempt = elapsed + REFRESH
            busy = true
            AppThreads.onNet(onRejected = { busy = false; nextAttempt = 0 }) {
                val result = runCatching {
                    fetchForecast(manual).also { it.second.put("manualLat",manual.lat).put("manualLon",manual.lon) }
                }
                AppThreads.main.post {
                    busy = false
                    if (!alive()) return@post
                    if (generation != selectionGeneration) { update(); return@post }
                    applyResult(result, "forecast")
                }
            }
            return
        }
        val city = prefs.getString("auto_city", null)
        val localize = !prefs.getBoolean("auto_city_normalized", false)
        if (!localize && city != null && freshCache) return
        val autoLat = prefs.getString("auto_lat", null)?.toDoubleOrNull()
        val autoLon = prefs.getString("auto_lon", null)?.toDoubleOrNull()
        val locate = city == null || autoLat == null || autoLon == null ||
            !fresh(prefs.getLong("auto_at", 0), now, LOCATION_AGE)
        nextAttempt = elapsed + REFRESH
        busy = true
        AppThreads.onNet(onRejected = { busy = false; nextAttempt = 0 }) {
            val result = runCatching { fetch(locate, autoLat, autoLon, city.orEmpty(), localize, generation) }
            AppThreads.main.post {
                busy = false
                if (!alive()) return@post
                if (generation != selectionGeneration) { update(); return@post }
                val stage = if (result.exceptionOrNull()?.message == "IP lookup failed") "location" else "forecast"
                applyResult(result, stage)
            }
        }
    }

    private fun applyResult(result: Result<Pair<Reading, JSONObject>>, stage: String) {
        val recovered = recoveryPending
        recoveryPending = false
        val error = result.exceptionOrNull()
        if (error != null) {
            val backoff = when (++consecutiveFailures) {
                1 -> 15_000L
                2 -> 45_000L
                3 -> 120_000L
                else -> RETRY
            }
            retryAfter = SystemClock.elapsedRealtime() + backoff
            nextAttempt = retryAfter
            val failed = generateSequence(error) { it.cause }.last()
            CrashReporter.signal(activity, CrashReporter.Signal.WEATHER_FETCH_ERROR,
                detail = "stage=$stage reason=${HomeWeatherPolicy.failureReason(error)} " +
                    "exception=${failed.javaClass.simpleName}")
            changed(current())
            if(recovered)onEnvironmentRecovered(retryFailedRequest=true)
            return
        }
        val pair = result.getOrNull() ?: return
        consecutiveFailures = 0
        retryAfter = 0
        reading = pair.first
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        observedAtElapsed = HomeWeatherPolicy.observationAnchor(pair.first.observed,now,elapsed)
        val cache=prefs.edit().putString("cache", pair.second.toString()).putLong("fetched", now)
        zoneId(pair.second.optString("timezone"))?.let { id ->
            cache.putString(if(pair.second.has("manualLat"))"manual_zone" else "auto_zone",id)
        }
        cache.apply()
        nextAttempt = elapsed +
            HomeWeatherPolicy.nextDelay(now, pair.first.observed, pair.first.dayEnd)
        changed(current())
    }

    private fun alive() = !activity.isFinishing && !activity.isDestroyed
    private fun observationTime(cached:Reading,now:Long):Long {
        val elapsed = SystemClock.elapsedRealtime()
        val anchor = observedAtElapsed ?: HomeWeatherPolicy.observationAnchor(cached.observed,now,elapsed)
            ?.also { observedAtElapsed=it } ?: return cached.observed
        return now-(elapsed-anchor)
    }
    private fun hasFreshReading(): Boolean {
        val cached = reading ?: return false
        val now=System.currentTimeMillis()
        return HomeWeatherPolicy.freshReading(observationTime(cached,now),cached.dayEnd,now)
    }
    private fun current(): Reading? {
        val now = System.currentTimeMillis()
        val cached = reading?.takeIf {
            HomeWeatherPolicy.displayable(observationTime(it,now), it.dayEnd, now)
        } ?: return null
        return if (cached.high != null && cached.dayEnd > 0 && now >= cached.dayEnd) {
            cached.copy(high = null, low = null, day = null)
        } else cached
    }

    private fun fetch(locate: Boolean, autoLat: Double?, autoLon: Double?, city: String, localize: Boolean, generation: Long): Pair<Reading, JSONObject> {
        val cached = if (autoLat != null && autoLon != null) coordinates(autoLat, autoLon, city,prefs.getString("auto_zone",null)) else null
        val detected = if (locate) locate() else null
        val source = detected ?: cached ?: error("IP lookup failed")
        val localizedCity = if (detected != null || localize) cityInChinese(source) else source.city
        val place = source.copy(city = localizedCity ?: source.city)
        if ((detected != null || localize) && generation == selectionGeneration) {
            val edit = prefs.edit().putString("auto_city", place.city).putBoolean("auto_city_normalized", localizedCity != null)
            if (detected != null) edit.putString("auto_lat", place.lat.toString())
                .putString("auto_lon", place.lon.toString()).putString("auto_zone",place.timezone).putLong("auto_at", System.currentTimeMillis())
            activity.runOnUiThread { if (alive() && generation == selectionGeneration) edit.apply() }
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
        val zone=zoneId(data.getString("timezone"))?:error("Unknown forecast timezone")
        val end = Calendar.getInstance(TimeZone.getTimeZone(zone)).apply {
            timeInMillis = start
            add(Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
        val high = daily.getJSONArray("temperature_2m_max").getDouble(0)
        val low = daily.getJSONArray("temperature_2m_min").getDouble(0)
        val observed = current.getLong("time") * 1000L
        check(observed in start until end) { "Invalid daily weather date" }
        return forecast(place.copy(timezone=zone), current.getDouble("temperature_2m"), current.getInt("weather_code"),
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

        val local=localForecast(data.optJSONArray("weather"),place.timezone,now)
        return forecast(place, current.getDouble("temp_C"), wttrCode(current.getInt("weatherCode")), local?.day,
            local?.high, local?.low, observed, local?.end?:0L)
    }

    private fun forecast(
        place: Coordinates, temperature: Double, code: Int, day: Boolean?,
        high: Double?, low: Double?, observed: Long, end: Long
    ): Pair<Reading, JSONObject> {
        if(high!=null&&low!=null)check(low in -100.0..high && high <= 70.0) { "Invalid daily weather" }
        val cache = JSONObject().put("high", high).put("low", low).put("day_end", end)
            .put("temperature", temperature).put("city", place.city).put("code", code).put("day", day)
            .put("observed", observed).put("timezone",place.timezone)
        val result = parse(cache)
        if (!HomeWeatherPolicy.displayable(result.observed, result.dayEnd, System.currentTimeMillis())) error("Stale weather")
        return result to cache
    }

    private fun locate(): Coordinates? {
        val first = runCatching { get("https://free.freeipapi.com/api/v1/json") }.getOrNull()
        val initial = first?.let { runCatching { freeIpCoordinates(it) }.getOrNull() }
        if (initial != null && validIpv4(first?.optString("ipAddress").orEmpty())) return initial
        val ipv4 = lookupIpv4() ?: run { Thread.sleep(1500); lookupIpv4() }
        return ipv4?.let { address ->
            runCatching { freeIpCoordinates(get("https://free.freeipapi.com/api/v1/json/$address")) }.getOrNull()
        } ?: initial
    }

    private fun freeIpCoordinates(ip: JSONObject) =
        coordinates(ip.getDouble("latitude"), ip.getDouble("longitude"), ip.optString("cityName"),
            ip.optJSONArray("timeZones")?.takeIf{it.length()==1}?.optString(0)?:ip.optString("timeZone"))

    private fun lookupIpv4(): String? = runCatching {
        getOnce(activity, "https://ipv4.icanhazip.com").trim().takeIf(::validIpv4)
    }.getOrNull()

    private fun validIpv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all { it.length in 1..3 && it.all { c -> c in '0'..'9' } && (it.toIntOrNull() ?: -1) in 0..255 }
    }

    private fun cityInChinese(place: Coordinates): String? {
        if (place.city.length < 2) return place.city
        return runCatching {
            val query = URLEncoder.encode(place.city, "UTF-8")
            val results = get("https://geocoding-api.open-meteo.com/v1/search?name=$query&count=10&language=zh")
                .optJSONArray("results")
            localizedCityName(place.city, place.lat, place.lon, results)
        }.getOrNull()
    }

    private fun parse(json: JSONObject): Reading {
        val temperature = json.getDouble("temperature")
        val code = json.getInt("code")
        if (!valid(temperature, code)) error("Invalid weather")
        return Reading(temperature, code, json.opt("day") as? Boolean, json.getLong("observed"),
            json.optDouble("high").takeIf { it in -100.0..70.0 }, json.optDouble("low").takeIf { it in -100.0..70.0 },
            json.optLong("day_end"), json.optString("city"))
    }

    private fun get(url: String): JSONObject = try {
        JSONObject(getOnce(activity, url))
    } catch (e: Exception) {
        throw IllegalStateException("${URL(url).host} ${e.javaClass.simpleName}: ${e.message}", e)
    }

    private data class Coordinates(val lat: Double, val lon: Double, val city: String,val timezone:String?)

    companion object {
        internal fun localizedCityName(original: String, lat: Double, lon: Double, results: org.json.JSONArray?): String {
            if (results == null) return original
            var nearest = 60.0
            var chosen: JSONObject? = null
            val longitudeScale = 111 * cos(Math.toRadians(lat))
            for (i in 0 until results.length()) {
                val candidate = results.optJSONObject(i) ?: continue
                val candidateLat = candidate.optDouble("latitude", Double.NaN)
                val candidateLon = candidate.optDouble("longitude", Double.NaN)
                if (candidateLat !in -90.0..90.0 || candidateLon !in -180.0..180.0) continue
                val distance = hypot((candidateLat - lat) * 111, (candidateLon - lon) * longitudeScale)
                if (distance < nearest) {
                    nearest = distance
                    chosen = candidate
                }
            }
            val candidate = chosen ?: return original
            if (candidate.optString("country_code") != "CN") {
                return candidate.optString("name").trim().ifEmpty { original }
            }
            return candidate.optString("admin2").trim().ifEmpty { original }
        }

        internal fun zoneId(value: String?): String? {
            if (value.isNullOrBlank() || value.length > 80) return null
            // TimeZone silently maps unknown identifiers to GMT.
            return value.takeIf { TimeZone.getTimeZone(it).id == it }
        }

        internal data class LocalForecast(val high: Double, val low: Double, val end: Long, val day: Boolean?)
        internal fun localForecast(days: org.json.JSONArray?, zoneName: String?, now: Long): LocalForecast? {
            if (days == null) return null
            val zone = TimeZone.getTimeZone(zoneId(zoneName) ?: return null)
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = zone }.format(Date(now))
            val daily = (0 until days.length()).asSequence().mapNotNull { days.optJSONObject(it) }
                .firstOrNull { it.optString("date") == today } ?: return null
            val end = Calendar.getInstance(zone).apply {
                timeInMillis = now
                add(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            val clock = SimpleDateFormat("yyyy-MM-dd hh:mm a", Locale.US).apply {
                timeZone = zone
                isLenient = false
            }
            val astronomy = daily.optJSONArray("astronomy")?.optJSONObject(0)
            fun at(key: String) = runCatching { clock.parse("$today ${astronomy?.getString(key)}")?.time }.getOrNull()
            val rise = at("sunrise")
            val set = at("sunset")
            val day = if (rise != null && set != null && rise < set) now in rise until set else null
            val high = daily.optDouble("maxtempC")
            val low = daily.optDouble("mintempC")
            if (low !in -100.0..high || high > 70.0) return null
            return LocalForecast(high, low, end, day)
        }

        private fun coordinates(lat: Double, lon: Double, city: String, zone: String? = null) =
            Coordinates(lat, lon, city.trim().take(36), zoneId(zone)).takeIf { lat in -90.0..90.0 && lon in -180.0..180.0 }

        private fun manualPlace(prefs:android.content.SharedPreferences):Coordinates? {
            val name = prefs.getString("manual_city", null)?.takeIf { it.isNotBlank() } ?: return null
            val lat = prefs.getString("manual_lat", null)?.toDoubleOrNull() ?: return null
            val lon = prefs.getString("manual_lon", null)?.toDoubleOrNull() ?: return null
            return coordinates(lat, lon, name,prefs.getString("manual_zone",null))
        }

        fun manualLabel(context: android.content.Context): String =
            manualPlace(context.getSharedPreferences("home_weather", 0))?.city ?: "自动"

        fun setManual(context: android.content.Context, choice: CityChoice?) {
            val edit = context.getSharedPreferences("home_weather", 0).edit()
                .remove("cache").remove("fetched")
            if (choice == null) edit.remove("manual_city").remove("manual_lat").remove("manual_lon").remove("manual_zone").remove("auto_at")
            else edit.putString("manual_city", choice.name)
                .putString("manual_lat", choice.lat.toString())
                .putString("manual_lon", choice.lon.toString()).putString("manual_zone",zoneId(choice.timezone))
            edit.apply()
        }

        private data class ScoredCity(
            val choice: CityChoice,
            val tier: Int,
            val population: Long,
        ) {
            val isMajor: Boolean get() = tier >= 3 || population >= 50_000L
        }

        private fun adminTier(featureCode: String): Int = when (featureCode) {
            "PPLC" -> 6
            "PPLA" -> 5
            "PPLA2" -> 4
            "PPLA3" -> 3
            "PPLA4" -> 2
            "PPL", "PPLL", "PPLS" -> 1
            else -> 0
        }

        fun searchCities(context: android.content.Context, query: String): List<CityChoice> {
            val raw = query.trim()
            if (raw.isEmpty()) return emptyList()
            val local = runCatching {
                context.assets.open("weather-cities.dat").use { searchLocalCities(it, raw) }
            }.getOrDefault(emptyList())
            if (local.isNotEmpty()) return local
            return queryOpenMeteoCities(context, raw)
                .sortedWith(compareByDescending<ScoredCity> { it.isMajor }.thenByDescending { it.tier }.thenByDescending { it.population })
                .distinctBy { Math.round(it.choice.lat * 50.0) to Math.round(it.choice.lon * 50.0) }
                .take(10)
                .map { it.choice }
        }

        private fun stripCnSuffix(name: String): String {
            for (suffix in listOf("特别行政区", "维吾尔自治区", "壮族自治区", "回族自治区", "自治区", "自治县", "自治州", "地区", "省", "市", "区", "县", "旗")) {
                if (name.endsWith(suffix) && name.length - suffix.length >= 2) {
                    return name.dropLast(suffix.length)
                }
            }
            return name
        }

        private class LocalCityIndex(
            val count: Int,
            val parents: IntArray,
            val deeps: IntArray,
            val lats: DoubleArray,
            val lons: DoubleArray,
            val shortNames: List<String>,
            val suffixes: List<String>,
            val pinyins: List<String>
        )
        @Volatile private var cachedCityIndex: java.lang.ref.SoftReference<LocalCityIndex>? = null

        private fun loadLocalCityIndex(data: java.io.InputStream): LocalCityIndex? {
            java.io.DataInputStream(java.io.BufferedInputStream(java.util.zip.GZIPInputStream(data))).use { input ->
                val count = input.readUnsignedShort()
                val parents = IntArray(count) { input.readShort().toInt() }
                val deeps = IntArray(count) { input.readUnsignedByte() }
                val lats = DoubleArray(count) { input.readShort() / 100.0 }
                val lons = DoubleArray(count) { input.readShort() / 100.0 }
                val blocks = input.readBytes().toString(Charsets.UTF_8).split('\u0000')
                if (blocks.size != 3) return null
                val shortNames = blocks[0].split('\n')
                val suffixes = blocks[1].split('\n')
                val pinyins = blocks[2].split('\n')
                if (shortNames.size != count || suffixes.size != count || pinyins.size != count) return null
                return LocalCityIndex(count, parents, deeps, lats, lons, shortNames, suffixes, pinyins)
            }
        }

        internal fun searchLocalCities(data: ByteArray, query: String) =
            loadLocalCityIndex(data.inputStream())?.let { searchLocalIndex(it, query) }.orEmpty()

        private fun searchLocalCities(data: java.io.InputStream, query: String): List<CityChoice> = runCatching {
            val index = cachedCityIndex?.get() ?: loadLocalCityIndex(data)?.also {
                cachedCityIndex = java.lang.ref.SoftReference(it)
            } ?: return emptyList()
            searchLocalIndex(index, query)
        }.getOrDefault(emptyList())

        private fun searchLocalIndex(index: LocalCityIndex, query: String): List<CityChoice> {
            val q = query.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), "")
            if (q.isEmpty()) return emptyList()
            val hasCjk = q.any { it in '\u3400'..'\u9fff' }
            val isAscii = !hasCjk && q.all { it in 'a'..'z' }
            if (!hasCjk && !isAscii) return emptyList()
            val count = index.count
            val parents = index.parents
            val deeps = index.deeps
            val lats = index.lats
            val lons = index.lons
            val shortNames = index.shortNames
            val suffixes = index.suffixes
            val pinyins = index.pinyins

            fun fullNameOf(index: Int): String {
                val suf = suffixes[index]
                return if (suf.startsWith("=")) suf.substring(1) else shortNames[index] + suf
            }

            val qStripped = if (hasCjk) stripCnSuffix(q) else q
            data class Match(val index: Int, val score: Int, val levelRank: Int)
            val matches = ArrayList<Match>()

            for (i in 0 until count) {
                val shortName = shortNames[i]
                val fullName = fullNameOf(i)
                val score = if (hasCjk) {
                    val p1 = parents[i]
                    val p0 = if (p1 in 0 until count) parents[p1] else -1
                    val a0Full = if (p0 in 0 until count) fullNameOf(p0) else if (p1 in 0 until count) fullNameOf(p1) else ""
                    val a0Short = if (p0 in 0 until count) shortNames[p0] else if (p1 in 0 until count) shortNames[p1] else ""
                    val a1Full = if (p0 in 0 until count && p1 in 0 until count) fullNameOf(p1) else ""
                    val a1Short = if (p0 in 0 until count && p1 in 0 until count) shortNames[p1] else ""
                    when {
                        fullName == q -> 100
                        q == a0Full + a1Full + fullName || q == a0Short + a1Short + shortName ||
                            (a0Full.isNotEmpty() && (q == a0Full + fullName || q == a0Short + shortName || q == a0Short + fullName || q == a0Full + shortName)) ||
                            (a1Full.isNotEmpty() && (q == a1Full + fullName || q == a1Short + shortName || q == a1Short + fullName || q == a1Full + shortName)) -> 98
                        shortName == q -> 95
                        qStripped != q && (shortName == qStripped || fullName == qStripped) -> 90
                        q.length >= 2 && (fullName.startsWith(q) || shortName.startsWith(q)) -> 75
                        q.length >= 3 && ((a0Full + a1Full + fullName).contains(q) || (a0Short + a1Short + shortName).contains(q) || (a0Short + fullName).contains(q)) -> 70
                        else -> 0
                    }
                } else if (q.length >= 2) {
                    val syls = pinyins[i].split(' ')
                    val pyShort = syls.joinToString("")
                    val sufPy = when (suffixes[i]) {
                        "市" -> "shi"; "县" -> "xian"; "区" -> "qu"; "省" -> "sheng"; "旗" -> "qi"; else -> ""
                    }
                    val pyFull = if (sufPy.isNotEmpty()) pyShort + sufPy else pyShort
                    val pyInit = buildString(syls.size) { for (s in syls) if (s.isNotEmpty()) append(s[0]) }
                    when {
                        sufPy.isNotEmpty() && pyFull == q -> 96
                        pyShort == q -> 95
                        pyInit.length >= 2 && pyInit == q -> 80
                        q.length >= 3 && (pyShort.startsWith(q) || pyFull.startsWith(q)) -> 65
                        else -> 0
                    }
                } else 0

                if (score > 0) {
                    val levelRank = when (deeps[i]) { 1 -> 3; 2 -> 2; else -> 1 }
                    matches.add(Match(i, score, levelRank))
                }
            }

            matches.sortWith(compareByDescending<Match> { it.score }.thenByDescending { it.levelRank }.thenBy { it.index })
            return matches.take(10).map { m ->
                val i = m.index
                val fullName = fullNameOf(i)
                val p1 = parents[i]
                val p0 = if (p1 in 0 until count) parents[p1] else -1
                val detail = buildList {
                    if (p0 in 0 until count) add(fullNameOf(p0))
                    if (p1 in 0 until count) add(fullNameOf(p1))
                    add("中国")
                }.filter { it.isNotBlank() && it != fullName }.distinct().joinToString(" · ")
                CityChoice(fullName, detail, lats[i], lons[i],"Asia/Shanghai")
            }
        }

        private fun queryOpenMeteoCities(
            context: android.content.Context,
            term: String,
        ): List<ScoredCity> {
            val encoded = URLEncoder.encode(term, "UTF-8")
            val results = JSONObject(getOnce(context,
                "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=15&language=zh"))
                .optJSONArray("results") ?: return emptyList()
            val choices = mutableListOf<ScoredCity>()
            for (i in 0 until results.length()) {
                val item = results.getJSONObject(i)
                val lat = item.optDouble("latitude", Double.NaN)
                val lon = item.optDouble("longitude", Double.NaN)
                if (lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
                val displayName = item.optString("name").trim()
                if (displayName.isEmpty()) continue
                val detail = listOf(item.optString("admin1"), item.optString("admin2"), item.optString("country"))
                    .filter { it.isNotBlank() && it != displayName }.distinct().joinToString(" · ")
                val tier = adminTier(item.optString("feature_code"))
                val pop = item.optLong("population", 0L)
                choices.add(ScoredCity(CityChoice(displayName, detail, lat, lon,zoneId(item.optString("timezone"))), tier, pop))
            }
            return choices
        }

        private fun getOnce(context: android.content.Context, url: String): String {
            LegacyTls.install(context.applicationContext)
            val request = URL(url).openConnection() as HttpURLConnection
            try {
                LegacyTls.configure(request)
                request.instanceFollowRedirects = false
                request.setRequestProperty("User-Agent", "OneTV/Weather")
                request.connectTimeout = 8_000
                request.readTimeout = 8_000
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

        private const val REFRESH = HomeWeatherPolicy.REFRESH_MS
        private const val RETRY = HomeWeatherPolicy.RETRY_MS
        private const val LOCATION_AGE = 24 * 60 * 60_000L

        private const val OBSERVATION_SKEW = HomeWeatherPolicy.OBSERVATION_SKEW_MS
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

        fun icon(code: Int, day: Boolean?) = when {
            day == null && code in 0..2 -> ""
            code == 0 -> if (day==true) "sun" else "moon"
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
