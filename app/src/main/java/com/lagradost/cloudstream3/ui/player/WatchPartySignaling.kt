package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.serialization.Serializable

/** Base URL of the Cloudflare Worker used as Watch Party signaling server. */
const val WATCH_PARTY_SIGNALING_URL = "https://party-p2p.diegon7771.workers.dev/"

/** Information about the media currently playing, shared between Host and Guest. */
@Serializable
data class MediaInfo(
    val url: String,
    val title: String? = null,
    val position: Long = 0L,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val quality: Int = 0,
    val type: String? = null,
)

/** Serializable representation of an ICE candidate (kept as data for the signaling worker). */
@Serializable
data class IceCandidateData(
    val sdpMid: String? = null,
    val sdpMLineIndex: Int = 0,
    val sdp: String,
)

@Serializable
data class CreateRoomRequest(
    val sdpOffer: String,
    val iceCandidates: List<IceCandidateData> = emptyList(),
    val mediaInfo: MediaInfo? = null,
)

@Serializable
data class CreateRoomResponse(
    val success: Boolean = false,
    val pin: String? = null,
    val error: String? = null,
)

@Serializable
data class JoinRoomRequest(val pin: String)

@Serializable
data class JoinRoomResponse(
    val success: Boolean = false,
    val sdpOffer: String? = null,
    val iceCandidates: List<IceCandidateData> = emptyList(),
    val mediaInfo: MediaInfo? = null,
    val error: String? = null,
)

@Serializable
data class SendAnswerRequest(
    val pin: String,
    val sdpAnswer: String,
    val iceCandidates: List<IceCandidateData> = emptyList(),
)

@Serializable
data class PollAnswerResponse(
    val success: Boolean = false,
    val sdpAnswer: String? = null,
    val iceCandidates: List<IceCandidateData> = emptyList(),
    val waiting: Boolean? = null,
    val error: String? = null,
)

@Serializable
data class AddIceRequest(
    val pin: String,
    val from: String,
    val iceCandidates: List<IceCandidateData> = emptyList(),
)

@Serializable
data class PollIceResponse(
    val success: Boolean = false,
    val iceCandidates: List<IceCandidateData> = emptyList(),
    val error: String? = null,
)

@Serializable
data class SimpleResponse(
    val success: Boolean = false,
    val error: String? = null,
)

/**
 * Minimal HTTP client for the Watch Party signaling worker.
 * Uses the app-wide NiceHttp client ([app]).
 */
object WatchPartySignaling {

    private const val POLL_TIMEOUT_SECONDS = 15L

    suspend fun createRoom(
        offer: String,
        candidates: List<IceCandidateData>,
        mediaInfo: MediaInfo?,
    ): CreateRoomResponse {
        return runCatching {
            app.post(
                url = "$WATCH_PARTY_SIGNALING_URL/create-room",
                json = CreateRoomRequest(offer, candidates, mediaInfo),
                timeout = POLL_TIMEOUT_SECONDS,
            ).parsedSafe<CreateRoomResponse>()
        }.getOrNull() ?: CreateRoomResponse()
    }

    suspend fun joinRoom(pin: String): JoinRoomResponse {
        return runCatching {
            app.post(
                url = "$WATCH_PARTY_SIGNALING_URL/join-room",
                json = JoinRoomRequest(pin),
                timeout = POLL_TIMEOUT_SECONDS,
            ).parsedSafe<JoinRoomResponse>()
        }.getOrNull() ?: JoinRoomResponse()
    }

    suspend fun sendAnswer(pin: String, answer: String, candidates: List<IceCandidateData>): Boolean {
        return runCatching {
            app.post(
                url = "$WATCH_PARTY_SIGNALING_URL/send-answer",
                json = SendAnswerRequest(pin, answer, candidates),
                timeout = POLL_TIMEOUT_SECONDS,
            ).parsedSafe<SimpleResponse>()?.success == true
        }.getOrDefault(false)
    }

    suspend fun pollAnswer(pin: String): PollAnswerResponse {
        return runCatching {
            app.get(
                url = "$WATCH_PARTY_SIGNALING_URL/poll-answer?pin=$pin",
                timeout = POLL_TIMEOUT_SECONDS,
            ).parsedSafe<PollAnswerResponse>()
        }.getOrNull() ?: PollAnswerResponse()
    }

    suspend fun addIce(pin: String, from: String, candidates: List<IceCandidateData>): Boolean {
        if (candidates.isEmpty()) return true
        return runCatching {
            app.post(
                url = "$WATCH_PARTY_SIGNALING_URL/add-ice",
                json = AddIceRequest(pin, from, candidates),
                timeout = POLL_TIMEOUT_SECONDS,
            ).parsedSafe<SimpleResponse>()?.success == true
        }.getOrDefault(false)
    }

    suspend fun pollIce(pin: String, from: String): List<IceCandidateData> {
        return runCatching {
            app.get(
                url = "$WATCH_PARTY_SIGNALING_URL/poll-ice?pin=$pin&from=$from",
                timeout = POLL_TIMEOUT_SECONDS,
            ).parsedSafe<PollIceResponse>()?.iceCandidates
        }.getOrNull() ?: emptyList()
    }

    suspend fun closeRoom(pin: String) {
        runCatching {
            app.post(
                url = "$WATCH_PARTY_SIGNALING_URL/close-room",
                json = mapOf("pin" to pin),
                timeout = POLL_TIMEOUT_SECONDS,
            )
        }.onFailure { logError(it) }
    }
}
