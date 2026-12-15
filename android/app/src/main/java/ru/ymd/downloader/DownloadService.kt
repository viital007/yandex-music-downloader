package ru.ymd.downloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Фоновая служба загрузки музыки со шкалой прогресса в шторке уведомлений. */
class DownloadService : Service() {

    companion object {
        const val ACTION_START = "ru.ymd.downloader.ACTION_START"
        const val ACTION_TOGGLE_PAUSE = "ru.ymd.downloader.ACTION_TOGGLE_PAUSE"
        const val ACTION_STOP = "ru.ymd.downloader.ACTION_STOP"
        const val ACTION_UPDATE_NOTIF = "ru.ymd.downloader.ACTION_UPDATE_NOTIF"

        private const val CHANNEL_ID = "ymd_download_channel"
        private const val NOTIF_ID = 1001
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloadJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var currentTitle: String = "Подготовка…"
    private var currentProgressPercent: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DeletedTracksManager.ensureLoaded(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PAUSE -> {
                val nextPaused = !DownloadState.isPausedFlag
                DownloadState.setPausedState(nextPaused)
                updateNotification()
            }
            ACTION_STOP -> {
                DownloadState.isCancelledFlag = true
                DownloadState.setPausedState(false)
                DownloadState.updateStatus("Останавливаю…")
                updateNotification()
            }
            ACTION_UPDATE_NOTIF -> {
                updateNotification()
            }
            ACTION_START -> {
                startForegroundSafe()
                if (downloadJob?.isActive != true) {
                    downloadJob = scope.launch {
                        runServiceWork()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundSafe() {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ymd:DownloadWakeLock")?.apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ymd:DownloadWifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
        wifiLock = null
    }

    private fun isWifiConnected(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private suspend fun waitIfPausedOrNoWifi(prefix: String, label: String) {
        val settings = Settings(this)
        while (!DownloadState.isCancelledFlag) {
            val paused = DownloadState.isPausedFlag
            val noWifi = settings.wifiOnly && !isWifiConnected()
            if (!paused && !noWifi) {
                if (DownloadState.waitingForWifi) {
                    DownloadState.setWaitingWifiState(false)
                }
                break
            }
            DownloadState.setWaitingWifiState(noWifi && !paused)
            val msg = if (paused) {
                "Пауза ($prefix): $label"
            } else {
                "Ожидание Wi-Fi ($prefix): $label"
            }
            currentTitle = msg
            DownloadState.updateStatus(msg)
            updateNotification()
            delay(500)
        }
    }

    private fun formatSkipReason(foundFolder: String, targetFolder: String): String {
        return when {
            foundFolder == targetFolder -> "уже в этой папке"
            foundFolder.isEmpty() -> "уже в общей папке"
            else -> "уже в папке «$foundFolder»"
        }
    }

    private suspend fun runServiceWork() {
        acquireLocks()
        val settings = Settings(this)
        try {
            if (DownloadState.isRetryMode) {
                runRetryQueue(settings, DownloadState.retryEntries)
            } else {
                runLinkQueue(settings)
            }
        } finally {
            AudioPlayerManager.refreshLibrary(this, keepCurrentTrack = true)
            releaseLocks()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun runLinkQueue(settings: Settings) {
        val token = settings.token
        val quality = settings.quality
        val nativeFlac = settings.nativeFlac
        val lyrics = settings.lyrics
        val fastSkip = settings.fastSkip
        val createM3u = settings.createM3u

        val downloader = Downloader(this)
        var batchesProcessed = 0
        var totalNewAll = 0
        var totalSkippedAll = 0
        var totalFailedAll = 0

        while (!DownloadState.isCancelledFlag) {
            val popped = DownloadState.popNextLink() ?: break
            val next = popped.first
            val remainingAfter = popped.second
            batchesProcessed++
            val queueTag = if (batchesProcessed > 1 || remainingAfter > 0) {
                "[Сборка #$batchesProcessed] "
            } else ""

            val fetchMsg = "${queueTag}Получаю список: ${next.label}…"
            currentTitle = fetchMsg
            DownloadState.updateStatus(fetchMsg)
            DownloadState.updateProgress(0f)
            currentProgressPercent = 0
            updateNotification()

            val batch = try {
                if (!YandexMusic.isYandexUrl(next.url)) {
                    throw Exception("Некорректная ссылка Яндекс.Музыки")
                }
                val parsed = YandexMusic.parseUrl(next.url)
                    ?: throw Exception("Не удалось разобрать ссылку")
                val b = YandexMusic.fetchBatch(parsed, token)
                if (b.tracks.isEmpty()) throw Exception("Треки не найдены")
                b
            } catch (e: Exception) {
                totalFailedAll++
                DownloadState.addLog(
                    "✗ ${queueTag}Ошибка списка (${next.label}): ${e.message}",
                    isError = true
                )
                continue
            }

            HistoryManager.record(
                context = this,
                url = next.url,
                title = batch.title,
                isCollection = batch.isCollection,
                quality = quality,
                summary = "В процессе (${batch.tracks.size} треков)…"
            )

            val targetFolder = if (batch.isCollection) TrackBatch.sanitizeFolder(batch.title) else ""
            DownloadState.updateStatus("${queueTag}Проверяю дубли по папкам…")
            downloader.refreshIndex()

            if (targetFolder.isNotEmpty()) {
                DownloadState.addLog("📁 ${queueTag}Папка: MusicDownloader/$targetFolder")
            }

            val savedPathsForM3u = mutableListOf<String>()
            var batchDone = 0
            var batchSkipped = 0
            var batchFailed = 0
            var lastNotifMs = 0L

            for ((index, track) in batch.tracks.withIndex()) {
                val label = track.baseName()
                val posPrefix = "$queueTag${index + 1} из ${batch.tracks.size}"

                waitIfPausedOrNoWifi(posPrefix, label)
                if (DownloadState.isCancelledFlag) break

                // 0. Проверка чёрного списка удалённых песен
                if (DeletedTracksManager.isDeleted(track)) {
                    batchDone++
                    batchSkipped++
                    DownloadState.markTrackSuccess(track)
                    DownloadState.addLog("⛔ $label (удалена ранее)")
                    val p = (index + 1).toFloat() / batch.tracks.size
                    DownloadState.updateProgress(p)
                    currentProgressPercent = (p * 100).toInt()
                    continue
                }

                // 1. Быстрый пропуск по всем папкам
                if (fastSkip) {
                    val existing = downloader.findExistingTrackAnywhere(track, quality)
                    if (existing != null) {
                        batchDone++
                        batchSkipped++
                        savedPathsForM3u.add(existing.relativePath)
                        DownloadState.markTrackSuccess(track)
                        val reason = formatSkipReason(existing.existingFolder ?: "", targetFolder)
                        DownloadState.addLog("↷ ${existing.fileName} ($reason)")
                        val p = (index + 1).toFloat() / batch.tracks.size
                        DownloadState.updateProgress(p)
                        currentProgressPercent = (p * 100).toInt()
                        continue
                    }
                }

                // 2. Скачивание уникального трека (до 3 попыток)
                var downloaded = false
                var lastError = ""
                var attempt = 0
                val maxAttempts = 3

                while (attempt < maxAttempts && !downloaded && !DownloadState.isCancelledFlag) {
                    waitIfPausedOrNoWifi(posPrefix, label)
                    if (DownloadState.isCancelledFlag) break

                    attempt++
                    val attemptSuffix = if (attempt > 1) " (попытка $attempt/$maxAttempts)" else ""
                    val st = "$posPrefix: $label$attemptSuffix"
                    currentTitle = st
                    DownloadState.updateStatus(st)

                    val now = System.currentTimeMillis()
                    if (now - lastNotifMs > 700) {
                        lastNotifMs = now
                        updateNotification()
                    }

                    try {
                        val res = downloader.downloadTrack(
                            track = track,
                            token = token,
                            quality = quality,
                            wantNativeFlac = nativeFlac,
                            wantLyrics = lyrics,
                            targetFolder = targetFolder,
                            onBytes = { read, totalBytes ->
                                val base = index.toFloat() / batch.tracks.size
                                val step = if (totalBytes > 0) (read.toFloat() / totalBytes) / batch.tracks.size else 0f
                                val p = base + step
                                DownloadState.updateProgress(p)
                                currentProgressPercent = (p * 100).toInt()
                                val t = System.currentTimeMillis()
                                if (t - lastNotifMs > 1000) {
                                    lastNotifMs = t
                                    updateNotification()
                                }
                            }
                        )
                        downloaded = true
                        batchDone++
                        savedPathsForM3u.add(res.relativePath)
                        DownloadState.markTrackSuccess(track)
                        if (res.existingFolder != null) {
                            batchSkipped++
                            val reason = formatSkipReason(res.existingFolder, targetFolder)
                            DownloadState.addLog("↷ ${res.fileName} ($reason)")
                        } else {
                            DownloadState.addLog("✓ ${res.fileName}")
                        }
                    } catch (e: OutOfMemoryError) {
                        lastError = "не хватило памяти телефона"
                        break
                    } catch (e: Exception) {
                        lastError = e.message ?: e.toString()
                        val interruptedByUser = DownloadState.isPausedFlag ||
                                (settings.wifiOnly && !isWifiConnected())
                        if (interruptedByUser) {
                            attempt--
                            waitIfPausedOrNoWifi(posPrefix, label)
                        } else if (attempt < maxAttempts && !DownloadState.isCancelledFlag) {
                            delay(1500)
                        }
                    }
                }

                if (DownloadState.isCancelledFlag) break

                if (!downloaded) {
                    batchFailed++
                    DownloadState.markTrackFailed(
                        FailedTrackEntry(
                            track = track,
                            batchTitle = batch.title,
                            isCollection = batch.isCollection,
                            sourceUrl = next.url
                        )
                    )
                    DownloadState.addLog("✗ $label — $lastError", isError = true)
                }

                val p = (index + 1).toFloat() / batch.tracks.size
                DownloadState.updateProgress(p)
                currentProgressPercent = (p * 100).toInt()
            }

            if (createM3u && batch.isCollection && savedPathsForM3u.isNotEmpty()) {
                val m3u = downloader.saveM3uPlaylist(batch.title, savedPathsForM3u)
                if (m3u != null) {
                    DownloadState.addLog("♫ Создан плейлист: $m3u")
                }
            }

            val batchNew = batchDone - batchSkipped
            totalNewAll += batchNew
            totalSkippedAll += batchSkipped
            totalFailedAll += batchFailed

            val batchSummary = when {
                DownloadState.isCancelledFlag ->
                    "Остановлено: новых $batchNew, пропущено $batchSkipped из ${batch.tracks.size}"
                batchFailed == 0 && batchSkipped > 0 ->
                    "Готово: новых $batchNew, пропущено $batchSkipped"
                batchFailed == 0 ->
                    "Готово: скачано $batchNew из ${batch.tracks.size}"
                else ->
                    "Готово: новых $batchNew, пропущено $batchSkipped, ошибок: $batchFailed"
            }

            HistoryManager.record(
                context = this,
                url = next.url,
                title = batch.title,
                isCollection = batch.isCollection,
                quality = quality,
                summary = batchSummary
            )
        }

        val finalSummary = when {
            DownloadState.isCancelledFlag ->
                "Остановлено: новых $totalNewAll, пропущено $totalSkippedAll"
            batchesProcessed > 1 ->
                "Очередь завершена ($batchesProcessed сб.): новых $totalNewAll, пропущено $totalSkippedAll, ошибок: $totalFailedAll"
            totalFailedAll == 0 && totalSkippedAll > 0 ->
                "Готово: новых $totalNewAll, пропущено $totalSkippedAll"
            totalFailedAll == 0 ->
                "Готово: скачано $totalNewAll"
            else ->
                "Готово: новых $totalNewAll, пропущено $totalSkippedAll, ошибок: $totalFailedAll"
        }

        DownloadState.finishSession(finalSummary)
        if (!DownloadState.isCancelledFlag && settings.vibrateOnFinish) {
            vibrateDone()
        }
    }

    private suspend fun runRetryQueue(settings: Settings, entries: List<FailedTrackEntry>) {
        val token = settings.token
        val quality = settings.quality
        val nativeFlac = settings.nativeFlac
        val lyrics = settings.lyrics

        val downloader = Downloader(this)
        downloader.refreshIndex()

        var done = 0
        var failed = 0
        var lastNotifMs = 0L

        for ((index, entry) in entries.withIndex()) {
            val track = entry.track
            val label = track.baseName()
            val targetFolder = if (entry.isCollection) TrackBatch.sanitizeFolder(entry.batchTitle) else ""
            val posPrefix = "Повтор ${index + 1} из ${entries.size}"

            waitIfPausedOrNoWifi(posPrefix, label)
            if (DownloadState.isCancelledFlag) break

            var downloaded = false
            var lastError = ""
            var attempt = 0
            val maxAttempts = 3

            while (attempt < maxAttempts && !downloaded && !DownloadState.isCancelledFlag) {
                waitIfPausedOrNoWifi(posPrefix, label)
                if (DownloadState.isCancelledFlag) break

                attempt++
                val attemptSuffix = if (attempt > 1) " (попытка $attempt/$maxAttempts)" else ""
                val st = "$posPrefix: $label$attemptSuffix"
                currentTitle = st
                DownloadState.updateStatus(st)

                val now = System.currentTimeMillis()
                if (now - lastNotifMs > 700) {
                    lastNotifMs = now
                    updateNotification()
                }

                try {
                    val res = downloader.downloadTrack(
                        track = track,
                        token = token,
                        quality = quality,
                        wantNativeFlac = nativeFlac,
                        wantLyrics = lyrics,
                        targetFolder = targetFolder,
                        onBytes = { read, totalBytes ->
                            val base = index.toFloat() / entries.size
                            val step = if (totalBytes > 0) (read.toFloat() / totalBytes) / entries.size else 0f
                            val p = base + step
                            DownloadState.updateProgress(p)
                            currentProgressPercent = (p * 100).toInt()
                            val t = System.currentTimeMillis()
                            if (t - lastNotifMs > 1000) {
                                lastNotifMs = t
                                updateNotification()
                            }
                        }
                    )
                    downloaded = true
                    done++
                    DownloadState.markTrackSuccess(track)
                    DownloadState.addLog("✓ ${res.fileName}")
                } catch (e: OutOfMemoryError) {
                    lastError = "не хватило памяти телефона"
                    break
                } catch (e: Exception) {
                    lastError = e.message ?: e.toString()
                    val interruptedByUser = DownloadState.isPausedFlag ||
                            (settings.wifiOnly && !isWifiConnected())
                    if (interruptedByUser) {
                        attempt--
                        waitIfPausedOrNoWifi(posPrefix, label)
                    } else if (attempt < maxAttempts && !DownloadState.isCancelledFlag) {
                        delay(1500)
                    }
                }
            }

            if (DownloadState.isCancelledFlag) break

            if (!downloaded) {
                failed++
                DownloadState.markTrackFailed(entry)
                DownloadState.addLog("✗ $label — $lastError", isError = true)
            }

            val p = (index + 1).toFloat() / entries.size
            DownloadState.updateProgress(p)
            currentProgressPercent = (p * 100).toInt()
        }

        val finalSummary = when {
            DownloadState.isCancelledFlag ->
                "Повтор остановлен: докачано $done из ${entries.size}"
            failed == 0 ->
                "Готово: докачаны все $done треков"
            else ->
                "Докачано $done из ${entries.size}, осталось ошибок: $failed"
        }

        DownloadState.finishSession(finalSummary)
        if (!DownloadState.isCancelledFlag && settings.vibrateOnFinish) {
            vibrateDone()
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Загрузка музыки",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Фоновое скачивание треков из Яндекс.Музыки"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, DownloadService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isPaused = DownloadState.isPausedFlag
        val pauseLabel = if (isPaused) "Продолжить" else "Пауза"
        val title = when {
            isPaused -> "На паузе ($currentProgressPercent%)"
            DownloadState.waitingForWifi -> "Ожидание Wi-Fi ($currentProgressPercent%)"
            else -> "Скачивание ($currentProgressPercent%)"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(
                if (isPaused) android.R.drawable.stat_sys_download_done
                else android.R.drawable.stat_sys_download
            )
            .setContentTitle(title)
            .setContentText(currentTitle)
            .setProgress(100, currentProgressPercent, currentProgressPercent == 0)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, pauseLabel, pauseIntent)
            .addAction(0, "Стоп", stopIntent)
            .build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {}
    }

    private fun vibrateDone() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(300)
                }
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }
}
