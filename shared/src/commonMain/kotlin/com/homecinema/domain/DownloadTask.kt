package com.homecinema.domain

import com.homecinema.core.downloader.FailureReason
import kotlinx.serialization.Serializable

@Serializable
data class DownloadTask(
    val id: String,
    val url: String,
    val videoInfo: VideoInfo? = null,
    val format: String? = null,
    val state: DownloadState = DownloadState.QUEUED,
    val progress: Float = 0f,
    val outputPath: String? = null,
    val kind: MediaKind = MediaKind.VIDEO,
    val qualityLabel: String = "",
    val sizeBytes: Long? = null,
    val addedAt: Long = 0L,
    val failure: FailureReason? = null,
    /** PAUSED by the queue because the network dropped (not by the user); resumes when it is back. */
    val waitingForNetwork: Boolean = false,
)
