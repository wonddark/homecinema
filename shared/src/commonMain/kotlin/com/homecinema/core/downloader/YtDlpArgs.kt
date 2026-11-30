package com.homecinema.core.downloader

import com.homecinema.domain.DownloadTask
import com.homecinema.domain.MediaKind

/** Options only; the URL is added by the caller. */
fun buildDownloadArgs(
    task: DownloadTask,
    outputDir: String,
    ffmpegAvailable: Boolean,
): List<String> {
    val format = task.format ?: "best"
    val args = mutableListOf<String>()
    if (task.kind == MediaKind.VIDEO && ffmpegAvailable) {
        args += listOf("-f", "$format+bestaudio/$format/best", "--merge-output-format", "mp4")
    } else {
        args += listOf("-f", format)
    }
    args += listOf("-o", outputTemplate(task, outputDir), "--continue", "--newline", "--no-playlist", "--no-mtime")
    return args
}

fun outputTemplate(
    task: DownloadTask,
    outputDir: String,
): String = "$outputDir/%(title)s [%(id)s] ${task.qualityLabel}.%(ext)s"

/** "[<id>] <quality label>" then an optional ".f<format>" and the media extension before ".part"/".ytdl". */
private val ownPartialFile =
    Regex("""\[[^\]]+] (\d+p|4K|2K|Best|\d+kbps|[A-Z0-9]{2,5})(\.f\d+)?\.[A-Za-z0-9]+\.(part|ytdl)$""")

/**
 * True for a partial-download file produced from [outputTemplate] (the "[<id>] <quality>" signature,
 * including yt-dlp's ".f<id>.<ext>.part" forms). Anything else in the folder belongs to someone else.
 */
fun isOwnPartialFile(fileName: String): Boolean = ownPartialFile.containsMatchIn(fileName)

/** True for a partial-download file (.part / .ytdl) that belongs to [task]. */
fun isPartialFileOf(
    fileName: String,
    task: DownloadTask,
): Boolean {
    val id = task.videoInfo?.id ?: return false
    val isPartial = fileName.endsWith(".part") || fileName.endsWith(".ytdl")
    return isPartial && fileName.contains("[$id] ${task.qualityLabel}")
}

fun parseFinalPath(outputLines: Sequence<String>): String {
    var path = ""
    for (line in outputLines) {
        if (line.startsWith("[download] Destination: ")) {
            path = line.removePrefix("[download] Destination: ").trim()
        }
        if (line.contains("has already been downloaded")) {
            val already =
                line
                    .removePrefix("[download] ")
                    .removeSuffix(" has already been downloaded")
                    .trim()
            if (path.isEmpty()) path = already
        }
        if (line.startsWith("[Merger] Merging formats into ")) {
            path =
                line
                    .removePrefix("[Merger] Merging formats into \"")
                    .trimEnd('"')
                    .trim()
        }
    }
    return path
}

/**
 * The last yt-dlp "ERROR:" line, else the last non-blank line. Lines are split on '\n' only: yt-dlp writes
 * carriage returns inside a line (e.g. "ERROR: \r[download] Got error: ..."), which are dropped, not split on.
 */
fun lastErrorLine(output: String): String {
    val lines = output.split('\n').map { it.replace("\r", "").trim() }.filter { it.isNotEmpty() }
    return lines.lastOrNull { it.startsWith("ERROR") } ?: lines.lastOrNull().orEmpty()
}
