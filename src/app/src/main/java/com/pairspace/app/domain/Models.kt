// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.LocalDate

enum class Gender { FEMALE, MALE, UNSPECIFIED }

enum class RelationshipType { COUPLE, FRIENDS }

data class User(
    val id: String,
    val email: String,
    val nickname: String,
    val gender: Gender = Gender.UNSPECIFIED,
    val birthday: LocalDate? = null,
    val bio: String = "",
    val avatarHue: Int = 12,
    /** Absolute path of the cropped profile photo under app-private storage; null = monogram. */
    val avatarUri: String? = null,
    val createdAt: Long = 0L,
)

data class Partner(
    val id: String,
    val nickname: String,
    val avatarHue: Int,
    val online: Boolean = false,
    val lastSeenMs: Long = 0L,
)

data class Couple(
    val id: String,
    val inviteCode: String,
    val selfId: String,
    val partner: Partner?,
    val anniversary: LocalDate?,
    val relationshipType: RelationshipType = RelationshipType.COUPLE,
) {
    val bound: Boolean get() = partner != null
}

enum class MessageKind { TEXT, PHOTO, LOCATION, VOICE, STICKER, SYSTEM }

enum class MessageState { SENDING, SENT, READ, FAILED }

data class Message(
    val id: String,
    val threadId: String,
    val senderId: String,
    val kind: MessageKind = MessageKind.TEXT,
    val text: String = "",
    val createdAt: Long = 0L,
    val readAt: Long? = null,
    val state: MessageState = MessageState.SENT,
)

data class Memory(
    val id: String,
    val title: String,
    val note: String = "",
    val place: String = "",
    val date: LocalDate,
    val photoUris: List<String> = emptyList(),
    val authorId: String,
    val createdAt: Long = 0L,
)

data class Story(
    val id: String,
    val text: String,
    val backgroundIndex: Int = 0,
    val photoUri: String? = null,
    val authorId: String,
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
    val reaction: String? = null,
) {
    fun isActive(nowMs: Long): Boolean = nowMs < expiresAt
}

data class PlaceAlert(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val radiusMeters: Int = 200,
    val active: Boolean = true,
    val createdAt: Long = 0L,
)

data class LocationPoint(
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float = 0f,
    val batteryPercent: Int? = null,
    val createdAt: Long = 0L,
    val shared: Boolean = true,
)

data class CheckIn(
    val date: LocalDate,
    val userId: String,
    val value: String,
    val createdAt: Long = 0L,
)

data class WeatherSnapshot(
    val temperatureC: Int,
    val code: Int,
    val label: String,
    val locationLabel: String,
    val fetchedAt: Long,
)

enum class InboxKind { SYSTEM, CHECK_IN, PLACE, STORY, MEMORY }

data class InboxItem(
    val id: String,
    val title: String,
    val body: String,
    val kind: InboxKind = InboxKind.SYSTEM,
    val createdAt: Long = 0L,
    val read: Boolean = false,
)


