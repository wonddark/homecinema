package com.homecinema.android

import com.homecinema.core.appContext
import com.homecinema.core.appStorageDir
import com.homecinema.core.downloader.createDownloaderEngine
import com.homecinema.core.platformDownloadDir
import com.homecinema.ui.AppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The process-wide [AppGraph], created on first use (by [MainActivity]) and kept for the process lifetime.
 * It is not tied to [DownloadService], which comes and goes with active downloads; on creation it starts
 * watching the queue so the service runs whenever there is work.
 */
object AppGraphHolder {
    private var graph: AppGraph? = null

    @Synchronized
    fun getOrCreate(): AppGraph =
        graph ?: AppGraph(
            engine = createDownloaderEngine(),
            storageDir = appStorageDir(),
            downloadDir = platformDownloadDir(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            networkAvailable = networkAvailability(appContext),
        ).also {
            graph = it
            DownloadService.startWhenActive(appContext, it.scope)
        }
}
