// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.providers

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.User
import com.pairspace.app.domain.WeatherSnapshot

/**
 * Capability interfaces. Feature code depends only on these; swapping a provider
 * never requires touching a screen or a repository.
 */
interface AuthProvider {
    val id: String
    fun register(email: String, password: String, nickname: String): Outcome<User>
    fun login(email: String, password: String): Outcome<User>
    fun signOut()
}

interface BackendProvider {
    val id: String
    val displayName: String
    fun isConfigured(): Boolean
    fun pushLocation(point: LocationPoint): Outcome<Unit>
    fun fetchPartnerLocation(): Outcome<LocationPoint?>
    fun healthCheck(): Outcome<String>
}

interface WeatherProvider {
    val id: String
    fun current(latitude: Double, longitude: Double, label: String): Outcome<WeatherSnapshot>
}

interface MapTileProvider {
    val id: String
    fun isConfigured(): Boolean
    fun tileUrl(zoom: Int, x: Int, y: Int): String?
    val attribution: String
}

interface StorageProvider {
    val id: String
    fun saveImage(bytes: ByteArray, extension: String = "jpg"): Outcome<String>
    fun readImage(path: String): ByteArray?
    fun delete(path: String): Boolean
}

interface AnalyticsProvider {
    val id: String
    fun event(name: String, properties: Map<String, String> = emptyMap())
    fun error(message: String, throwable: Throwable? = null)
}

interface Notifier {
    fun ensureChannels()
    fun placeAlert(placeName: String, body: String)
    fun checkInReminder()
}


