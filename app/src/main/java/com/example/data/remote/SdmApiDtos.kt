package com.example.data.remote

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class OAuthTokenResponse(
    @Json(name = "access_token") val accessToken: String,
    @Json(name = "expires_in") val expiresInSeconds: Long,
    @Json(name = "refresh_token") val refreshToken: String? = null,
    @Json(name = "token_type") val tokenType: String? = null,
    @Json(name = "scope") val scope: String? = null,
)

@JsonClass(generateAdapter = true)
data class SdmDevicesResponse(
    @Json(name = "devices") val devices: List<SdmDeviceDto>? = null,
)

@JsonClass(generateAdapter = true)
data class SdmDeviceDto(
    @Json(name = "name") val name: String,
    @Json(name = "type") val type: String,
    @Json(name = "traits") val traits: Map<String, Map<String, Any>>? = null,
    @Json(name = "parentRelations") val parentRelations: List<SdmParentRelationDto>? = null,
)

@JsonClass(generateAdapter = true)
data class SdmParentRelationDto(
    @Json(name = "parent") val parent: String? = null,
    @Json(name = "displayName") val displayName: String? = null,
)

@JsonClass(generateAdapter = true)
data class ExecuteCommandRequest(
    @Json(name = "command") val command: String,
    @Json(name = "params") val params: Map<String, Any> = emptyMap(),
)

@JsonClass(generateAdapter = true)
data class ExecuteCommandResponse(
    @Json(name = "results") val results: Map<String, Any>? = null,
)

@JsonClass(generateAdapter = true)
data class PubSubPullRequest(
    @Json(name = "maxMessages") val maxMessages: Int = 10,
    @Json(name = "returnImmediately") val returnImmediately: Boolean = false,
)

@JsonClass(generateAdapter = true)
data class PubSubAckRequest(
    @Json(name = "ackIds") val ackIds: List<String>,
)

@JsonClass(generateAdapter = true)
data class PubSubPullResponse(
    @Json(name = "receivedMessages") val receivedMessages: List<PubSubReceivedMessageDto>? = null,
)

@JsonClass(generateAdapter = true)
data class PubSubReceivedMessageDto(
    @Json(name = "ackId") val ackId: String? = null,
    @Json(name = "message") val message: PubSubMessageDto? = null,
)

@JsonClass(generateAdapter = true)
data class PubSubMessageDto(
    @Json(name = "data") val data: String? = null,
    @Json(name = "messageId") val messageId: String? = null,
    @Json(name = "publishTime") val publishTime: String? = null,
)

