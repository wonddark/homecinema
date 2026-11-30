package com.homecinema.core.downloader

import kotlinx.serialization.Serializable

@Serializable
enum class FailureReason { BLOCKED, CONNECTION_LOST, UNAVAILABLE, UNSUPPORTED, GENERIC }

fun mapFailureReason(message: String?): FailureReason {
    val text = message.orEmpty()
    return when {
        text.contains("HTTP Error 403") -> FailureReason.BLOCKED
        NetworkErrorMarkers.any { text.contains(it) } ->
            FailureReason.CONNECTION_LOST
        listOf("Private video", "unavailable", "removed").any { text.contains(it) } -> FailureReason.UNAVAILABLE
        text.contains("Unsupported URL") -> FailureReason.UNSUPPORTED
        else -> FailureReason.GENERIC
    }
}

/** yt-dlp / Python socket errors that mean the network, not the video, is the problem (DNS failures included). */
private val NetworkErrorMarkers = listOf(
    "Unable to download",
    "timed out",
    "Connection",
    "Network",
    "No address associated with hostname",
    "Name or service not known",
    "Temporary failure in name resolution",
    "Errno 7]",
    "Errno 101]",
    "Errno -2]",
    "Errno -3]",
)
