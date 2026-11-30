package com.homecinema.core.usecase

import com.homecinema.core.downloader.DownloaderEngine
import com.homecinema.core.downloader.isOwnPartialFile
import com.homecinema.core.downloader.isPartialFileOf
import com.homecinema.core.downloader.FailureReason
import com.homecinema.core.downloader.mapFailureReason
import com.homecinema.core.history.HistoryRepository
import com.homecinema.core.storage.FileIO
import com.homecinema.core.storage.JsonFileStore
import com.homecinema.domain.DownloadState
import com.homecinema.domain.DownloadTask
import com.homecinema.domain.HistoryEntry
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Persistent download queue running up to [maxConcurrent] downloads at once.
 *
 * Every mutation of the task list (and every call into [history]) happens under [mutex]. Public calls lock
 * with an UNDISPATCHED launch: uncontended they apply synchronously, contended they queue FIFO on the mutex,
 * so calls keep their order.
 *
 * Each started download gets a run token in [activeRuns]. pause/remove drop the token, so when the killed
 * process makes engine.download() throw, the outcome is recognised as stale and never marks the task FAILED.
 */
class DownloadQueueManager(
    private val engine: DownloaderEngine,
    private val history: HistoryRepository,
    private val store: JsonFileStore<List<DownloadTask>>,
    private val thumbnails: ThumbnailSaver,
    private val io: FileIO,
    private val downloadDir: String,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val maxConcurrent: Int = 4,
    private val connectionLossGraceMs: Long = 5_000,
) : DownloadQueue {
    private val mutex = Mutex()
    private val activeRuns = mutableMapOf<String, Any>()

    @Volatile
    private var closed = false

    /** Only touched under [mutex]. While false nothing starts, and failures count as network pauses. */
    private var networkAvailable = true
    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())

    /** Non-completed tasks in insertion order. */
    override val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    /** Loads queue.json, turns DOWNLOADING into PAUSED, deletes our own orphan partial files, then starts queued tasks. */
    fun restore() =
        locked {
            _tasks.value =
                store
                    .load()
                    .filter { it.state != DownloadState.COMPLETED }
                    .map {
                        when {
                            it.state == DownloadState.DOWNLOADING -> it.copy(state = DownloadState.PAUSED)
                            it.waitingForNetwork -> it.copy(state = DownloadState.QUEUED, waitingForNetwork = false)
                            else -> it
                        }
                    }
            persist()
            sweepOrphanPartials()
            pump()
        }

    override fun enqueue(task: DownloadTask) =
        locked {
            if (_tasks.value.none { it.id == task.id || it.sameOutputAs(task) }) {
                _tasks.value += task.copy(state = DownloadState.QUEUED, addedAt = clock())
                persist()
                pump()
            }
        }

    /**
     * Call before the engine kills its processes on app exit. Afterwards a failing download is not marked
     * FAILED and nothing new starts, so queue.json keeps DOWNLOADING and the next [restore] makes it PAUSED.
     */
    fun shutdown() {
        closed = true
    }

    override fun pause(id: String) =
        locked {
            val task = find(id) ?: return@locked
            val pausable = task.state == DownloadState.DOWNLOADING || task.state == DownloadState.QUEUED
            // Pausing a network-paused task turns it into a user pause, so it no longer resumes on its own.
            if (!pausable && !task.waitingForNetwork) return@locked
            val wasRunning = activeRuns.remove(id) != null
            transition(id) { it.copy(state = DownloadState.PAUSED, waitingForNetwork = false) }
            if (wasRunning) scope.launch { engine.pause(id) }
            pump()
        }

    override fun resume(id: String) = requeue(id, DownloadState.PAUSED)

    /**
     * Network went away: running downloads are killed and marked PAUSED + [DownloadTask.waitingForNetwork],
     * queued ones simply wait. Network back: those network-paused tasks are requeued. User pauses are untouched.
     */
    fun setNetworkAvailable(available: Boolean) =
        locked {
            if (networkAvailable == available) return@locked
            networkAvailable = available
            if (available) {
                _tasks.value.filter { it.waitingForNetwork }.forEach { task ->
                    transition(task.id) { it.copy(state = DownloadState.QUEUED, waitingForNetwork = false) }
                }
                pump()
            } else {
                _tasks.value.filter { it.state == DownloadState.DOWNLOADING }.forEach { task ->
                    activeRuns.remove(task.id)
                    transition(task.id) { it.copy(state = DownloadState.PAUSED, waitingForNetwork = true) }
                    scope.launch { engine.pause(task.id) }
                }
                // A connection failure that beat the offline callback is a network pause too.
                _tasks.value
                    .filter { it.state == DownloadState.FAILED && it.failure == FailureReason.CONNECTION_LOST }
                    .forEach { task ->
                        transition(task.id) {
                            it.copy(state = DownloadState.PAUSED, failure = null, waitingForNetwork = true)
                        }
                    }
            }
        }

    override fun retry(id: String) = requeue(id, DownloadState.FAILED)

    override fun remove(id: String) =
        locked {
            if (find(id) == null) return@locked
            activeRuns.remove(id)
            _tasks.value = _tasks.value.filter { it.id != id }
            persist()
            scope.launch { engine.cancel(id) }
            pump()
        }

    private fun requeue(
        id: String,
        from: DownloadState,
    ) = locked {
        if (find(id)?.state != from) return@locked
        transition(id) { it.copy(state = DownloadState.QUEUED, failure = null, waitingForNetwork = false) }
        pump()
    }

    // --- Everything below runs under [mutex]. ---

    private fun pump() {
        if (closed || !networkAvailable) return
        var running = _tasks.value.count { it.state == DownloadState.DOWNLOADING }
        while (running < maxConcurrent) {
            val next = _tasks.value.firstOrNull { it.state == DownloadState.QUEUED } ?: return
            start(next)
            running++
        }
    }

    private fun start(task: DownloadTask) {
        val token = Any()
        activeRuns[task.id] = token
        transition(task.id) { it.copy(state = DownloadState.DOWNLOADING) }
        val started = find(task.id) ?: return
        scope.launch { run(started, token) }
    }

    private suspend fun run(
        task: DownloadTask,
        token: Any,
    ) {
        val path =
            try {
                engine.download(task, downloadDir) { progress -> onProgress(task.id, token, progress) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(task.id, token, mapFailureReason(e.message))
                return
            }
        // A blank path means the file cannot be located, so it must not reach history.
        if (path.isBlank()) {
            fail(task.id, token, mapFailureReason(null))
            return
        }
        val thumbnailPath = task.videoInfo?.thumbnailUrl?.let { thumbnails.save(it, task.id) }
        mutex.withLock {
            if (activeRuns[task.id] !== token) return
            activeRuns.remove(task.id)
            history.add(historyEntry(task, path, thumbnailPath))
            _tasks.value = _tasks.value.filter { it.id != task.id }
            persist()
            pump()
        }
    }

    private suspend fun fail(
        id: String,
        token: Any,
        reason: FailureReason,
    ) = mutex.withLock {
        // Paused, removed or shutting down: the kill is not a failure.
        if (closed || activeRuns[id] !== token) return@withLock
        activeRuns.remove(id)
        if (!networkAvailable) {
            // The process died because the network went away: not a failure.
            transition(id) { it.copy(state = DownloadState.PAUSED, waitingForNetwork = true) }
            return@withLock
        }
        if (reason == FailureReason.CONNECTION_LOST) {
            // yt-dlp usually gives up before the platform reports the outage. Wait for it instead of flashing
            // FAILED; if the network never goes away, it was a real connection failure after all.
            transition(id) { it.copy(state = DownloadState.PAUSED, waitingForNetwork = true) }
            scope.launch { confirmConnectionLoss(id) }
            pump()
            return@withLock
        }
        transition(id) { it.copy(state = DownloadState.FAILED, failure = reason) }
        pump()
    }

    /** Still waiting with the network up after the grace period: the connection failure was real. */
    private suspend fun confirmConnectionLoss(id: String) {
        delay(connectionLossGraceMs)
        mutex.withLock {
            val task = find(id) ?: return@withLock
            if (!networkAvailable || !task.waitingForNetwork) return@withLock
            transition(id) {
                it.copy(state = DownloadState.FAILED, failure = FailureReason.CONNECTION_LOST, waitingForNetwork = false)
            }
        }
    }

    /** Progress only updates memory; queue.json is written on state transitions. */
    private fun onProgress(
        id: String,
        token: Any,
        progress: Float,
    ) = locked {
        if (activeRuns[id] === token) {
            _tasks.value = _tasks.value.map { if (it.id == id) it.copy(progress = progress) else it }
        }
    }

    private fun historyEntry(
        task: DownloadTask,
        path: String,
        thumbnailPath: String?,
    ) = HistoryEntry(
        id = task.id,
        title = task.videoInfo?.title ?: path.substringAfterLast('/'),
        url = task.url,
        filePath = path,
        kind = task.kind,
        ext = path.substringAfterLast('.', ""),
        qualityLabel = task.qualityLabel,
        sizeBytes = task.sizeBytes,
        durationSeconds = task.videoInfo?.duration ?: 0L,
        extractor = task.videoInfo?.extractor,
        thumbnailPath = thumbnailPath,
        completedAt = clock(),
    )

    private fun sweepOrphanPartials() {
        val tasks = _tasks.value
        io
            .list(downloadDir)
            .map { it.substringAfterLast('/').substringAfterLast('\\') to it }
            .filter { (name, _) -> isOwnPartialFile(name) }
            .filter { (name, _) -> tasks.none { isPartialFileOf(name, it) } }
            .forEach { (_, path) -> io.delete(path) }
    }

    /** An unfinished task writing the same file (same video, quality and kind) would share its .part. */
    private fun DownloadTask.sameOutputAs(other: DownloadTask): Boolean {
        val videoId = videoInfo?.id ?: return false
        return videoId == other.videoInfo?.id && qualityLabel == other.qualityLabel && kind == other.kind
    }

    private fun find(id: String) = _tasks.value.firstOrNull { it.id == id }

    private fun transition(
        id: String,
        change: (DownloadTask) -> DownloadTask,
    ) {
        _tasks.value = _tasks.value.map { if (it.id == id) change(it) else it }
        persist()
    }

    private fun persist() = store.save(_tasks.value)

    private fun locked(block: () -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { mutex.withLock { block() } }
    }
}
