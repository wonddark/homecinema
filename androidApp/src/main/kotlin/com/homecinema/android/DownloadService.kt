package com.homecinema.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.homecinema.core.notification.downloadsChannelName
import com.homecinema.core.notification.notificationCounts
import com.homecinema.core.notification.notificationText
import com.homecinema.domain.DownloadState
import com.homecinema.domain.DownloadTask
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Foreground service that keeps the process alive while downloads are queued or running. It only runs while
 * there is active work: it stops itself as soon as the queue goes idle, so it never burns the `dataSync`
 * foreground-service time limit (6 h / 24 h on Android 15+) while doing nothing. The [AppGraph][com.homecinema.ui.AppGraph]
 * lives in [AppGraphHolder] for the whole process, independent of this service.
 */
class DownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lastStartId = 0
    private var idleWatcher: Job? = null

    override fun onCreate() {
        super.onCreate()
        val graph = AppGraphHolder.getOrCreate()
        createNotificationChannel(runBlocking { downloadsChannelName() })
        graph.queue.tasks
            .map { notificationText(notificationCounts(it)) }
            .distinctUntilChanged()
            .onEach(::updateNotification)
            .launchIn(serviceScope)
    }

    /** Every start (from [startWhenActive]) re-promotes to foreground, as startForegroundService requires. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val tasks = AppGraphHolder.getOrCreate().queue.tasks
        // startForeground must run synchronously, so resolve the (small, bundled) string blocking.
        val text = runBlocking { notificationText(notificationCounts(tasks.value)) }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(text),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) or exhausted dataSync time: give up quietly.
            Log.w(TAG, "startForeground refused: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (idleWatcher?.isActive != true) {
            idleWatcher = serviceScope.launch {
                // Re-check after waking: work may have been re-added before this ran.
                do tasks.first { !hasActiveWork(it) } while (hasActiveWork(tasks.value))
                stopWhenIdle()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Android 15+: the `dataSync` time budget ran out. Pause everything and stop, or the system crashes the app. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "dataSync foreground time limit reached; pausing downloads")
        val queue = AppGraphHolder.getOrCreate().queue
        queue.tasks.value.filter { it.isActive() }.forEach { queue.pause(it.id) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    /** Stops unless a newer start arrived meanwhile (then that start re-arms the watcher). */
    private fun stopWhenIdle() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelfResult(lastStartId)
    }

    private fun createNotificationChannel(name: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("GrabThatVideo")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val TAG = "DownloadService"
        private const val CHANNEL_ID = "homecinema_downloads"
        private const val NOTIFICATION_ID = 1

        private fun DownloadTask.isActive() =
            state == DownloadState.DOWNLOADING || state == DownloadState.QUEUED

        private fun hasActiveWork(tasks: List<DownloadTask>) = tasks.any { it.isActive() }

        /**
         * Starts the service whenever the queue goes from idle to active. Call once from the foreground activity:
         * work only becomes active through user actions there (or the queue restore on graph creation), so the
         * start happens while the app is in the foreground, which Android 12+ requires.
         */
        fun startWhenActive(context: Context, scope: CoroutineScope) {
            val appContext = context.applicationContext
            AppGraphHolder.getOrCreate().queue.tasks
                .map(::hasActiveWork)
                .distinctUntilChanged()
                .filter { it }
                .onEach {
                    try {
                        ContextCompat.startForegroundService(appContext, Intent(appContext, DownloadService::class.java))
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "startForegroundService refused: ${e.message}")
                    }
                }
                .launchIn(scope)
        }
    }
}
