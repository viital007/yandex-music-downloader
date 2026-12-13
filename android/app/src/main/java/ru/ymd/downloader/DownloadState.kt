package ru.ymd.downloader

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.CountDownLatch

/** Общее состояние фоновой загрузки, синхронизированное с интерфейсом. */
object DownloadState {

    private val mainHandler = Handler(Looper.getMainLooper())

    var busy by mutableStateOf(false)
    var paused by mutableStateOf(false)
    var waitingForWifi by mutableStateOf(false)
    var status by mutableStateOf("Готов к работе")
    var progress by mutableFloatStateOf(0f)

    val log = mutableStateListOf<LogEntry>()
    val failedTracks = mutableStateListOf<FailedTrackEntry>()
    val linkQueue = mutableStateListOf<QueuedLink>()

    @Volatile
    var isPausedFlag: Boolean = false

    @Volatile
    var isCancelledFlag: Boolean = false

    @Volatile
    var isRetryMode: Boolean = false

    @Volatile
    var retryEntries: List<FailedTrackEntry> = emptyList()

    fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun addLog(text: String, isError: Boolean = false) {
        runOnMain {
            log.add(LogEntry(text, isError))
            if (log.size > 600) {
                log.removeAt(0)
            }
        }
    }

    fun updateStatus(text: String) {
        runOnMain { status = text }
    }

    fun updateProgress(value: Float) {
        runOnMain { progress = value.coerceIn(0f, 1f) }
    }

    fun setPausedState(value: Boolean) {
        isPausedFlag = value
        runOnMain { paused = value }
    }

    fun setWaitingWifiState(value: Boolean) {
        runOnMain { waitingForWifi = value }
    }

    /** Добавляет ссылку в очередь (вызывается из UI-потока). Возвращает false, если дубль. */
    fun enqueueLink(url: String, label: String): Boolean {
        val clean = url.trim()
        if (clean.isBlank()) return false
        if (linkQueue.any { it.url.equals(clean, ignoreCase = true) }) {
            return false
        }
        linkQueue.add(QueuedLink(clean, label.ifBlank { clean }))
        return true
    }

    fun removeQueuedLink(url: String) {
        linkQueue.removeAll { it.url.equals(url, ignoreCase = true) }
    }

    fun clearLinkQueue() {
        linkQueue.clear()
    }

    /** Безопасно забирает первую ссылку из очереди и возвращает её вместе с остатком. */
    fun popNextLink(): Pair<QueuedLink, Int>? {
        var result: Pair<QueuedLink, Int>? = null
        val latch = CountDownLatch(1)
        mainHandler.post {
            if (linkQueue.isNotEmpty()) {
                val item = linkQueue.removeAt(0)
                result = Pair(item, linkQueue.size)
            }
            latch.countDown()
        }
        try {
            latch.await()
        } catch (_: InterruptedException) {}
        return result
    }

    fun markTrackSuccess(track: Track) {
        runOnMain {
            failedTracks.removeAll { it.track.trackId == track.trackId }
        }
    }

    fun markTrackFailed(entry: FailedTrackEntry) {
        runOnMain {
            if (failedTracks.none { it.track.trackId == entry.track.trackId }) {
                failedTracks.add(entry)
            }
        }
    }

    fun startQueueSession() {
        isRetryMode = false
        retryEntries = emptyList()
        isPausedFlag = false
        isCancelledFlag = false
        runOnMain {
            busy = true
            paused = false
            waitingForWifi = false
            progress = 0f
            log.clear()
        }
    }

    fun startRetrySession(entries: List<FailedTrackEntry>) {
        isRetryMode = true
        retryEntries = entries
        isPausedFlag = false
        isCancelledFlag = false
        runOnMain {
            busy = true
            paused = false
            waitingForWifi = false
            progress = 0f
            log.add(LogEntry("── Повторная загрузка (${entries.size} шт.) ──", isError = false))
        }
    }

    fun finishSession(finalStatus: String) {
        isPausedFlag = false
        runOnMain {
            busy = false
            paused = false
            waitingForWifi = false
            status = finalStatus
            progress = 1f
        }
    }
}
