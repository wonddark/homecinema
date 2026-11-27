package com.homecinema.core.notification

import com.homecinema.domain.DownloadState
import com.homecinema.domain.DownloadTask
import homecinema.shared.generated.resources.Res
import homecinema.shared.generated.resources.notif_channel_name
import homecinema.shared.generated.resources.notif_downloading
import homecinema.shared.generated.resources.notif_idle
import homecinema.shared.generated.resources.notif_paused
import homecinema.shared.generated.resources.notif_queued
import homecinema.shared.generated.resources.notif_waiting_count
import homecinema.shared.generated.resources.notif_waiting_network
import org.jetbrains.compose.resources.getString
import kotlin.math.roundToInt

/** [paused] counts user pauses only; network pauses are [waiting]. */
data class NotificationCounts(val downloading: Int, val queued: Int, val paused: Int, val waiting: Int = 0)

fun notificationCounts(tasks: List<DownloadTask>): NotificationCounts =
    NotificationCounts(
        downloading = tasks.count { it.state == DownloadState.DOWNLOADING },
        queued = tasks.count { it.state == DownloadState.QUEUED },
        paused = tasks.count { it.state == DownloadState.PAUSED && !it.waitingForNetwork },
        waiting = tasks.count { it.state == DownloadState.PAUSED && it.waitingForNetwork },
    )

/** e.g. "Downloading 2 · 1 queued · 1 paused", or the idle text when nothing is active. */
suspend fun notificationText(counts: NotificationCounts): String {
    val parts = buildList {
        if (counts.downloading > 0) add(getString(Res.string.notif_downloading, counts.downloading))
        addAll(otherParts(counts))
    }
    if (parts.isEmpty()) return getString(Res.string.notif_idle)
    return parts.joinToString(" · ")
}

private suspend fun otherParts(counts: NotificationCounts): List<String> = buildList {
    if (counts.queued > 0) add(getString(Res.string.notif_queued, counts.queued))
    if (counts.waiting > 0) add(getString(Res.string.notif_waiting_count, counts.waiting))
    if (counts.paused > 0) add(getString(Res.string.notif_paused, counts.paused))
}

/**
 * What the download notification shows. [progressPercent] null means no progress bar; [lines] (one per running
 * download) are shown expanded when more than one download runs.
 */
data class DownloadNotificationContent(
    val title: String,
    val text: String,
    val progressPercent: Int? = null,
    val indeterminate: Boolean = false,
    val lines: List<String> = emptyList(),
)

/**
 * One download: its title, "45% · 2 queued" and its progress. Several: "Downloading 3", a line per download and
 * their average progress. None running but some waiting for network: "Waiting for network". Otherwise the counts.
 */
suspend fun downloadNotificationContent(tasks: List<DownloadTask>, appName: String): DownloadNotificationContent {
    val counts = notificationCounts(tasks)
    val running = tasks.filter { it.state == DownloadState.DOWNLOADING }
    val rest = otherParts(counts)
    return when {
        running.size == 1 -> {
            val task = running.single()
            val percent = percentOf(task)
            DownloadNotificationContent(
                title = titleOf(task),
                text = (listOf("$percent%") + rest).joinToString(" · "),
                progressPercent = percent,
                indeterminate = task.progress <= 0f,
            )
        }
        running.size > 1 -> DownloadNotificationContent(
            title = getString(Res.string.notif_downloading, running.size),
            text = rest.joinToString(" · "),
            progressPercent = running.sumOf(::percentOf) / running.size,
            lines = running.map { "${percentOf(it)}% · ${titleOf(it)}" },
        )
        counts.waiting > 0 -> DownloadNotificationContent(
            title = getString(Res.string.notif_waiting_network),
            text = tasks.filter { it.waitingForNetwork }.joinToString(", ", transform = ::titleOf),
        )
        else -> DownloadNotificationContent(title = appName, text = notificationText(counts))
    }
}

private fun percentOf(task: DownloadTask): Int = (task.progress.coerceIn(0f, 1f) * 100).roundToInt()

private fun titleOf(task: DownloadTask): String = task.videoInfo?.title?.takeIf { it.isNotBlank() } ?: task.url

suspend fun downloadsChannelName(): String = getString(Res.string.notif_channel_name)
