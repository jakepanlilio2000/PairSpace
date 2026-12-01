// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.providers

import com.pairspace.app.core.Clock
import com.pairspace.app.core.Logx
import com.pairspace.app.core.Outcome
import com.pairspace.app.data.SettingsStore
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.WeatherSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Minimal JSON-over-HTTP client used only for operator-configured endpoints.
 * No credentials are embedded; the token comes from app-private preferences.
 *
 * The path layout mirrors the contract observed in the original APK
 * (see REA_ANALYSIS/API_CONFIGURATION.md) so an operator can point this at a
 * compatible self-hosted service. The original vendor endpoint is NOT contacted
 * by default and is not required.
 */
object HttpJson {
    data class Response(val code: Int, val body: String)

    /** Hosts the shipped network-security-config allows over cleartext (emulator NAT + loopback). */
    private val CLEARTEXT_HOSTS = setOf("10.0.2.2", "localhost", "127.0.0.1", "::1")

    fun request(
        baseUrl: String,
        path: String,
        method: String,
        token: String,
        body: JSONObject? = null,
        timeoutMs: Int = 10_000,
    ): Outcome<Response> = requestText(baseUrl, path, method, token, body?.toString(), timeoutMs)

    /**
     * Prebuilt-body overload (`G §4.9`): the relay/sync request path must not build its body with
     * `org.json`, because the JVM test runtime cannot use that class. The body string is written
     * verbatim as UTF-8.
     */
    fun requestText(
        baseUrl: String,
        path: String,
        method: String,
        token: String,
        bodyText: String?,
        timeoutMs: Int = 10_000,
    ): Outcome<Response> {
        if (baseUrl.isBlank()) return Outcome.Err("unconfigured", "No server URL is configured.")
        val normalized = baseUrl.trimEnd('/')
        val url = runCatching { URL("$normalized$path") }.getOrElse {
            return Outcome.Err("bad_url", "The server URL is not valid.")
        }
        cleartextError(url)?.let { return it }
        var connection: HttpURLConnection? = null
        return try {
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                // SEC-11: never let the platform re-send Authorization to a redirect target.
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", "PairSpace/1.0")
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
                if (bodyText != null) doOutput = true
            }
            if (bodyText != null) {
                connection.outputStream.use { it.write(bodyText.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            if (code in 300..399) {
                return Outcome.Err(
                    "redirect",
                    "The server redirected (${code}); redirects are not followed.",
                )
            }
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
            } ?: ""
            Outcome.Ok(Response(code, text))
        } catch (e: Exception) {
            Logx.w("HTTP request failed: $path", e)
            Outcome.Err("network", e.message ?: "The request failed.")
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * SEC-10 / Q-22: refuse plain HTTP for a real (non-loopback) host before any request is
     * made. The shipped network-security-config already blocks it, but the platform error is
     * unreadable; this surfaces an actionable message instead of a raw cleartext exception.
     */
    private fun cleartextError(url: URL): Outcome<Response>? {
        if (!url.protocol.equals("http", ignoreCase = true)) return null
        val host = url.host.orEmpty().lowercase()
        if (host in CLEARTEXT_HOSTS) return null
        return Outcome.Err(
            "tls_required",
            "Plain HTTP is only allowed for localhost/emulator hosts. Use https:// for a real server.",
        )
    }
}

/**
 * Remote backend for operators running a compatible service.
 * Endpoint paths follow the observed contract; unsupported operations return a
 * clear "not configured" result rather than fabricating success.
 */
class HttpBackendProvider(private val settings: SettingsStore) : BackendProvider {
    override val id = "http"
    override val displayName = "Custom server (HTTP)"

    override fun isConfigured(): Boolean =
        settings.backendBaseUrl.isNotBlank() && settings.backendToken.isNotBlank()

    override fun pushLocation(point: LocationPoint): Outcome<Unit> {
        if (!isConfigured()) return Outcome.Err("unconfigured", "Add a server URL and token in Provider settings.")
        val payload = JSONObject().apply {
            put(
                "points",
                JSONArray().put(
                    JSONObject().apply {
                        put("latitude", point.latitude)
                        put("longitude", point.longitude)
                        put("accuracy", point.accuracyMeters)
                        put("battery", point.batteryPercent ?: JSONObject.NULL)
                        put("timestampMs", point.createdAt)
                    }
                )
            )
        }
        return when (val result = HttpJson.request(
            settings.backendBaseUrl,
            "/v1/location/point/report/",
            "POST",
            settings.backendToken,
            payload,
        )) {
            is Outcome.Err -> result
            is Outcome.Ok -> if (result.value.code in 200..299) {
                Outcome.Ok(Unit)
            } else {
                Outcome.Err("http_${result.value.code}", "Server returned ${result.value.code}.")
            }
        }
    }

    override fun fetchPartnerLocation(): Outcome<LocationPoint?> {
        if (!isConfigured()) return Outcome.Err("unconfigured", "Add a server URL and token in Provider settings.")
        return when (val result = HttpJson.request(
            settings.backendBaseUrl,
            "/v1/location/info/",
            "GET",
            settings.backendToken,
        )) {
            is Outcome.Err -> result
            is Outcome.Ok -> {
                if (result.value.code !in 200..299) {
                    Outcome.Err("http_${result.value.code}", "Server returned ${result.value.code}.")
                } else {
                    runCatching {
                        val json = JSONObject(result.value.body)
                        val data = json.optJSONObject("data") ?: json
                        val lat = data.optDouble("latitude", Double.NaN)
                        val lon = data.optDouble("longitude", Double.NaN)
                        if (lat.isNaN() || lon.isNaN()) null else LocationPoint(
                            id = "remote-partner",
                            latitude = lat,
                            longitude = lon,
                            createdAt = data.optLong("timestampMs", System.currentTimeMillis()),
                        )
                    }.fold(
                        onSuccess = { Outcome.Ok(it) },
                        onFailure = { Outcome.Err("parse", "The server response was not understood.") }
                    )
                }
            }
        }
    }

    override fun healthCheck(): Outcome<String> {
        if (!isConfigured()) return Outcome.Err("unconfigured", "Add a server URL and token in Provider settings.")
        return when (val result = HttpJson.request(
            settings.backendBaseUrl,
            "/v1/app_config/",
            "GET",
            settings.backendToken,
            timeoutMs = 6_000,
        )) {
            is Outcome.Err -> result
            is Outcome.Ok -> when {
                result.value.code in 200..299 -> Outcome.Ok("Server answered ${result.value.code}.")
                result.value.code == 401 || result.value.code == 403 ->
                    Outcome.Err("auth", "The server rejected the token (${result.value.code}).")
                else -> Outcome.Err("http_${result.value.code}", "Server answered ${result.value.code}.")
            }
        }
    }
}

/** Open-Meteo needs no key. Used only when the operator selects it. */
class OpenMeteoWeatherProvider(private val clock: Clock) : WeatherProvider {
    override val id = "open-meteo"

    override fun current(latitude: Double, longitude: Double, label: String): Outcome<WeatherSnapshot> {
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$latitude&longitude=$longitude" +
            "&current=temperature_2m,weather_code&timezone=auto"
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                // SEC-11: headers are never re-sent to a redirect target.
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                // Q-27: check the status before touching the body so a 4xx/5xx is reported as
                // an HTTP status instead of a raw IOException from inputStream.
                Outcome.Err("http_$code", "Weather service answered $code.")
            } else {
                val text = connection.inputStream.bufferedReader().use { it.readText() }
                val current = JSONObject(text).optJSONObject("current")
                    ?: return Outcome.Err("parse", "Weather response was empty.")
                val temperature = current.optDouble("temperature_2m", Double.NaN)
                val weatherCode = current.optInt("weather_code", -1)
                if (temperature.isNaN()) return Outcome.Err("parse", "Weather response had no temperature.")
                Outcome.Ok(
                    WeatherSnapshot(
                        temperatureC = Math.round(temperature).toInt(),
                        code = weatherCode,
                        label = wmoLabel(weatherCode),
                        locationLabel = label,
                        fetchedAt = clock.nowMs(),
                    )
                )
            }
        } catch (e: Exception) {
            Outcome.Err("network", e.message ?: "Weather is unavailable.")
        } finally {
            connection?.disconnect()
        }
    }

    private fun wmoLabel(code: Int): String = when (code) {
        0 -> "Clear"
        1, 2 -> "Mostly clear"
        3 -> "Overcast"
        45, 48 -> "Fog"
        in 51..57 -> "Drizzle"
        in 61..67 -> "Rain"
        in 71..77 -> "Snow"
        in 80..82 -> "Showers"
        in 85..86 -> "Snow showers"
        in 95..99 -> "Thunderstorm"
        else -> "Weather"
    }
}



