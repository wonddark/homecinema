package com.homecinema.core.notification

import com.homecinema.domain.DownloadState
import com.homecinema.domain.DownloadTask
import com.homecinema.domain.VideoInfo
import kotlinx.coroutines.test.runTest
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadNotificationContentTest {
    private lateinit var savedLocale: Locale

    @BeforeTest
    fun english() {
        savedLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
    }

    @AfterTest
    fun restore() = Locale.setDefault(savedLocale)

    private fun task(
        id: String,
        state: DownloadState,
        progress: Float = 0f,
        waiting: Boolean = false,
    ) = DownloadTask(
        id = id,
        url = "https://x/$id",
        videoInfo = VideoInfo(id = id, title = "Video $id", duration = 1L, formats = emptyList()),
        state = state,
        progress = progress,
        waitingForNetwork = waiting,
    )

    private suspend fun content(vararg tasks: DownloadTask) = downloadNotificationContent(tasks.toList(), "App")

    @Test
    fun `single download shows its title and percent`() = runTest {
        val c = content(task("a", DownloadState.DOWNLOADING, 0.456f), task("b", DownloadState.QUEUED))
        assertEquals("Video a", c.title)
        assertEquals("46% · 1 queued", c.text)
        assertEquals(46, c.progressPercent)
        assertEquals(false, c.indeterminate)
        assertTrue(c.lines.isEmpty())
    }

    @Test
    fun `single download at zero is indeterminate`() = runTest {
        val c = content(task("a", DownloadState.DOWNLOADING))
        assertTrue(c.indeterminate)
    }

    @Test
    fun `several downloads show a line each and the average`() = runTest {
        val c = content(task("a", DownloadState.DOWNLOADING, 0.2f), task("b", DownloadState.DOWNLOADING, 0.6f))
        assertEquals("Downloading 2", c.title)
        assertEquals(40, c.progressPercent)
        assertEquals(listOf("20% · Video a", "60% · Video b"), c.lines)
    }

    @Test
    fun `network-paused only shows waiting for network`() = runTest {
        val c = content(task("a", DownloadState.PAUSED, 0.3f, waiting = true), task("b", DownloadState.PAUSED))
        assertEquals("Waiting for network", c.title)
        assertEquals("Video a", c.text)
        assertNull(c.progressPercent)
    }

    @Test
    fun `waiting and user pauses are counted apart`() = runTest {
        val c = content(
            task("a", DownloadState.DOWNLOADING, 0.5f),
            task("b", DownloadState.PAUSED, waiting = true),
            task("c", DownloadState.PAUSED),
        )
        assertEquals("50% · 1 waiting for network · 1 paused", c.text)
    }
}
