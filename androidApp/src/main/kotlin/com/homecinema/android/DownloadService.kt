package com.homecinema.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.homecinema.core.notification.DownloadNotificationContent
import com.homecinema.core.notification.downloadNotificationContent
import com.homecinema.core.notification.downloadsChannelName
import com.homecinema.domain.DownloadState
import com.homecinema.domain.DownloadTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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

    /** False once stopping, so a late progress update cannot re-post the removed notification. */
    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        val graph = AppGraphHolder.getOrCreate()
        createNotificationChannel(runBlocking { downloadsChannelName() })
        graph.queue.tasks
            .map { downloadNotificationContent(it, APP_NAME) }
            .distinctUntilChanged()
            .onEach {
                updateNotification(it)
                // Progress ticks many times a second; the StateFlow conflates them while this waits, and Android
                // drops notification updates posted faster than this anyway.
                delay(UPDATE_INTERVAL_MS)
            }
            .launchIn(serviceScope)
    }

    /** Every start (from [startWhenActive]) re-promotes to foreground, as startForegroundService requires. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val tasks = AppGraphHolder.getOrCreate().queue.tasks
        // startForeground must run synchronously, so resolve the (small, bundled) strings blocking.
        val content = runBlocking { downloadNotificationContent(tasks.value, APP_NAME) }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(content),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) or exhausted dataSync time: give up quietly.
            Log.w(TAG, "startForeground refused: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        foreground = true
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
        foreground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    /** Stops unless a newer start arrived meanwhile (then that start re-arms the watcher). */
    private fun stopWhenIdle() {
        foreground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelfResult(lastStartId)
    }

    private fun createNotificationChannel(name: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: DownloadNotificationContent) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            // Android 12+ otherwise may hold a new foreground-service notification back for up to 10 s.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                content.progressPercent?.let { setProgress(100, it, content.indeterminate) }
                if (content.lines.isNotEmpty()) {
                    val style = NotificationCompat.InboxStyle().setBigContentTitle(content.title)
                    content.lines.forEach(style::addLine)
                    if (content.text.isNotEmpty()) style.setSummaryText(content.text)
                    setStyle(style)
                }
            }
            .build()

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun updateNotification(content: DownloadNotificationContent) {
        if (!foreground) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(content))
    }

    companion object {
        private const val TAG = "DownloadService"
        private const val CHANNEL_ID = "homecinema_downloads"
        private const val NOTIFICATION_ID = 1
        private const val APP_NAME = "GrabThatVideo"
        private const val UPDATE_INTERVAL_MS = 1_000L

        /** Running, queued, or waiting for the network to come back (the service must outlive the outage). */
        private fun DownloadTask.isActive() =
            state == DownloadState.DOWNLOADING || state == DownloadState.QUEUED || waitingForNetwork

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
