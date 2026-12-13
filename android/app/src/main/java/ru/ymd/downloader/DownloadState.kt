package ru.ymd.downloader

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Общее состояние фоновой загрузки, синхронизированное с интерфейсом. */
object DownloadState {

    private val mainHandler = Handler(Looper.getMainLooper())

    var busy by mutableStateOf(false)
    var paused by mutableStateOf(false)
    var waitingForWifi by mutableStateOf(false)
    var status by mutableStateOf("Готов к работе")
    var progress by mutableFloatStateOf(0f)

    val log = mutableStateListOf<LogEntry>()
    val failedTracks = mutableStateListOf<Track>()

    @Volatile
    var isPausedFlag: Boolean = false

    @Volatile
    var isCancelledFlag: Boolean = false

    // Очередь треков для запуска сервиса
    @Volatile
    var queueTracks: List<Track> = emptyList()

    @Volatile
    var queueTitle: String = ""

    @Volatile
    var queueIsCollection: Boolean = false

    @Volatile
    var queueIsRetry: Boolean = false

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

    fun markTrackSuccess(track: Track) {
        runOnMain {
            failedTracks.removeAll { it.trackId == track.trackId }
        }
    }

    fun markTrackFailed(track: Track) {
        runOnMain {
            if (failedTracks.none { it.trackId == track.trackId }) {
                failedTracks.add(track)
            }
        }
    }

    fun prepareQueue(batch: TrackBatch, isRetry: Boolean) {
        queueTracks = batch.tracks
        queueTitle = batch.title
        queueIsCollection = batch.isCollection
        queueIsRetry = isRetry
        isPausedFlag = false
        isCancelledFlag = false
        runOnMain {
            busy = true
            paused = false
            waitingForWifi = false
            progress = 0f
            if (!isRetry) {
                log.clear()
                failedTracks.clear()
            } else {
                log.add(LogEntry("── Повторная загрузка (${batch.tracks.size} шт.) ──", isError = false))
            }
        }
    }

    fun finishQueue(finalStatus: String) {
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
