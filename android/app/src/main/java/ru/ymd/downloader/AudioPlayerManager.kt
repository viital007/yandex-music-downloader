package ru.ymd.downloader

import android.app.RecoverableSecurityException
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.util.Locale

data class LocalAudioTrack(
    val mediaId: Long,
    val uri: Uri,
    val filePath: String,
    val fileName: String,
    val title: String,
    val artist: String,
    val folderName: String,
    val durationMs: Long,
) {
    /** Полное имя для отображения и чёрного списка («Исполнитель - Название»). */
    fun displayFullName(): String {
        val noExt = fileName.replace(Regex("\\.(flac|mp3|m4a|ogg|wav)$", RegexOption.IGNORE_CASE), "")
        if (noExt.contains(" - ")) return noExt
        return if (artist.isNotBlank() && title.isNotBlank()) "$artist - $title"
        else title.ifBlank { noExt }
    }
}

/** Встроенный проигрыватель треков из папки Music/MusicDownloader с голосовым и системным управлением. */
object AudioPlayerManager {

    const val ALL_FOLDERS = "Все папки"
    const val ROOT_FOLDER = "Общая папка"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var appContext: Context? = null
    private var noisyReceiverRegistered = false
    private var audioFocusRequest: AudioFocusRequest? = null
    private var mediaSession: MediaSession? = null
    private var pausedByTransientFocus = false

    val allTracks = mutableStateListOf<LocalAudioTrack>()
    val folders = mutableStateListOf<String>()
    val currentPlaylist = mutableStateListOf<LocalAudioTrack>()

    var isPlayerScreenOpen by mutableStateOf(false)
    var selectedFolder by mutableStateOf(ALL_FOLDERS)
    var currentIndex by mutableIntStateOf(-1)
    var isPlaying by mutableStateOf(false)
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var playerNotice by mutableStateOf("")

    var coverBitmap by mutableStateOf<ImageBitmap?>(null)
    var ambientColor by mutableStateOf(Color(0xFF1C1C34))

    // Состояние отложенного удаления (4 секунды на отмену, пока уже играет следующий трек)
    var pendingDeleteTrack by mutableStateOf<LocalAudioTrack?>(null)
    var deleteCountdownSec by mutableIntStateOf(0)
    private var pendingDeleteOriginalIndex: Int = -1
    private var pendingDeleteFolder: String = ALL_FOLDERS

    // Резервный системный запрос, если пользователь ещё не выдал постоянный доступ к файлам
    var pendingSystemDeleteSender by mutableStateOf<IntentSender?>(null)
    private var pendingSystemDeleteTrack: LocalAudioTrack? = null

    private var deleteTimerRunnable: Runnable? = null
    private var lastLoadedArtUri: String = ""

    /** Слушатель отключения AUX, наушников или Bluetooth-гарнитуры. */
    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (AudioPlayerManager.isPlaying) {
                    pause()
                    playerNotice = "Пауза: отключён AUX / наушники"
                }
            }
        }
    }

    /**
     * Слушатель аудиофокуса:
     * - При запуске Яндекс.Музыки / YouTube (AUDIOFOCUS_LOSS) сразу ставит на паузу.
     * - При подсказках навигатора слегка приглушает громкость и возвращает обратно.
     * - Игнорирует локальный перехват фокуса нашим же голосовым распознавателем, чтобы «дальше» не ставило паузу.
     */
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausedByTransientFocus = false
                if (AudioPlayerManager.isPlaying) {
                    pause()
                    playerNotice = "Пауза: звук перехватило другое приложение"
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (!VoiceControlManager.isSessionActive && AudioPlayerManager.isPlaying) {
                    try {
                        mediaPlayer?.pause()
                        AudioPlayerManager.isPlaying = false
                        pausedByTransientFocus = true
                        updateMediaSessionState()
                    } catch (_: Exception) {}
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (!VoiceControlManager.isSessionActive) {
                    try {
                        mediaPlayer?.setVolume(0.28f, 0.28f)
                    } catch (_: Exception) {}
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try {
                    mediaPlayer?.setVolume(1.0f, 1.0f)
                } catch (_: Exception) {}
                if (pausedByTransientFocus) {
                    pausedByTransientFocus = false
                    try {
                        mediaPlayer?.start()
                        AudioPlayerManager.isPlaying = true
                        updateMediaSessionState()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (mp != null && AudioPlayerManager.isPlaying) {
                try {
                    positionMs = mp.currentPosition.toLong().coerceAtLeast(0L)
                    val d = mp.duration.toLong()
                    if (d > 0) durationMs = d
                } catch (_: Exception) {}
            }
            mainHandler.postDelayed(this, 250L)
        }
    }

    init {
        mainHandler.postDelayed(progressTicker, 250L)
    }

    /** Проверяет, выдано ли постоянное разрешение на удаление файлов без запросов Android. */
    fun hasAllFilesPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun initSystemHooks(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (!noisyReceiverRegistered) {
            try {
                val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                appCtx.registerReceiver(becomingNoisyReceiver, filter)
                noisyReceiverRegistered = true
            } catch (_: Exception) {}
        }
        ensureMediaSession(appCtx)
    }

    private fun ensureMediaSession(appCtx: Context) {
        if (mediaSession != null) return
        try {
            val session = MediaSession(appCtx, "YmdCarAudioPlayer")
            session.setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    if (!AudioPlayerManager.isPlaying) {
                        togglePlayPause(appCtx)
                    }
                }

                override fun onPause() {
                    pause()
                }

                override fun onSkipToNext() {
                    next(appCtx)
                }

                override fun onSkipToPrevious() {
                    prev(appCtx)
                }

                override fun onStop() {
                    pause()
                }

                override fun onSeekTo(pos: Long) {
                    seekTo(pos)
                }
            })
            session.isActive = true
            mediaSession = session
        } catch (_: Throwable) {}
    }

    private fun updateMediaSessionState() {
        val session = mediaSession ?: return
        try {
            val track = currentTrack()
            if (track != null) {
                val meta = MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist.ifBlank { "MusicDownloader" })
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, track.folderName)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                    .build()
                session.setMetadata(meta)
            }

            val stateCode = if (AudioPlayerManager.isPlaying) {
                PlaybackState.STATE_PLAYING
            } else if (track != null) {
                PlaybackState.STATE_PAUSED
            } else {
                PlaybackState.STATE_STOPPED
            }

            val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_STOP

            val playbackState = PlaybackState.Builder()
                .setActions(actions)
                .setState(stateCode, positionMs, if (AudioPlayerManager.isPlaying) 1.0f else 0f)
                .build()
            session.setPlaybackState(playbackState)
        } catch (_: Throwable) {}
    }

    private fun requestAudioFocus(context: Context): Boolean {
        initSystemHooks(context)
        val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return true

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(audioFocusChangeListener, mainHandler)
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun abandonAudioFocus() {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(audioFocusChangeListener)
            }
        } catch (_: Exception) {}
    }

    fun currentTrack(): LocalAudioTrack? {
        return currentPlaylist.getOrNull(currentIndex)
    }

    /** Сканирует только папку Music/MusicDownloader и её подпапки. */
    fun refreshLibrary(context: Context, keepCurrentTrack: Boolean = true) {
        initSystemHooks(context)
        val appCtx = context.applicationContext
        val previousUri = if (keepCurrentTrack) currentTrack()?.uri?.toString() else null
        val pendingUri = pendingDeleteTrack?.uri?.toString()

        Thread {
            val found = scanMusicDownloaderOnly(appCtx).filter { it.uri.toString() != pendingUri }
            val folderNames = buildList {
                add(ALL_FOLDERS)
                val distinct = found.map { it.folderName }.distinct().sortedWith(
                    compareBy<String> { it == ROOT_FOLDER }.thenBy { it.lowercase() }
                )
                addAll(distinct)
            }

            mainHandler.post {
                allTracks.clear()
                allTracks.addAll(found)

                folders.clear()
                folders.addAll(folderNames)

                if (selectedFolder !in folderNames) {
                    selectedFolder = ALL_FOLDERS
                }
                rebuildPlaylist(previousUri, autoPlayIfChanged = false, context = appCtx)
            }
        }.start()
    }

    fun selectFolder(context: Context, folderName: String) {
        commitPendingDeleteImmediately(context)
        if (selectedFolder == folderName && currentPlaylist.isNotEmpty()) return
        selectedFolder = folderName
        rebuildPlaylist(keepUri = null, autoPlayIfChanged = AudioPlayerManager.isPlaying, context = context)
    }

    fun nextFolder(context: Context) {
        if (folders.size <= 1) return
        val idx = folders.indexOf(selectedFolder).coerceAtLeast(0)
        val next = folders[(idx + 1) % folders.size]
        selectFolder(context, next)
    }

    fun prevFolder(context: Context) {
        if (folders.size <= 1) return
        val idx = folders.indexOf(selectedFolder).coerceAtLeast(0)
        val prev = folders[(idx - 1 + folders.size) % folders.size]
        selectFolder(context, prev)
    }

    private fun rebuildPlaylist(keepUri: String?, autoPlayIfChanged: Boolean, context: Context) {
        val filtered = if (selectedFolder == ALL_FOLDERS) {
            allTracks.toList()
        } else {
            allTracks.filter { it.folderName == selectedFolder }
        }

        currentPlaylist.clear()
        currentPlaylist.addAll(filtered)

        if (filtered.isEmpty()) {
            stopPlayback()
            currentIndex = -1
            coverBitmap = null
            ambientColor = Color(0xFF1C1C34)
            lastLoadedArtUri = ""
            updateMediaSessionState()
            return
        }

        val keptIndex = if (keepUri != null) {
            filtered.indexOfFirst { it.uri.toString() == keepUri }
        } else -1

        if (keptIndex >= 0) {
            currentIndex = keptIndex
            loadArtworkAsync(context, filtered[keptIndex])
            updateMediaSessionState()
        } else {
            currentIndex = 0
            if (autoPlayIfChanged) {
                playAt(context, 0, commitDelete = false)
            } else {
                stopPlayback()
                positionMs = 0L
                durationMs = filtered[0].durationMs
                loadArtworkAsync(context, filtered[0])
                updateMediaSessionState()
            }
        }
    }

    fun playAt(context: Context, index: Int, commitDelete: Boolean = true) {
        initSystemHooks(context)
        if (commitDelete) {
            commitPendingDeleteImmediately(context)
        }
        if (index !in currentPlaylist.indices) return

        if (!requestAudioFocus(context)) {
            AudioPlayerManager.isPlaying = false
            playerNotice = "Аудиоканал занят (идёт звонок)"
            updateMediaSessionState()
            return
        }

        val track = currentPlaylist[index]
        currentIndex = index
        pausedByTransientFocus = false
        playerNotice = ""
        loadArtworkAsync(context, track)

        releasePlayer()
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setDataSource(context.applicationContext, track.uri)
            mp.setOnPreparedListener { player ->
                durationMs = player.duration.toLong().coerceAtLeast(track.durationMs)
                positionMs = 0L
                player.start()
                AudioPlayerManager.isPlaying = true
                updateMediaSessionState()
            }
            mp.setOnCompletionListener {
                next(context)
            }
            mp.setOnErrorListener { _, _, _ ->
                AudioPlayerManager.isPlaying = false
                playerNotice = "Ошибка файла: ${track.fileName}"
                updateMediaSessionState()
                true
            }
            mp.prepareAsync()
            mediaPlayer = mp
            updateMediaSessionState()
        } catch (_: Exception) {
            AudioPlayerManager.isPlaying = false
            playerNotice = "Не удалось открыть трек"
            updateMediaSessionState()
        }
    }

    fun togglePlayPause(context: Context) {
        initSystemHooks(context)
        val mp = mediaPlayer
        if (mp != null) {
            try {
                if (mp.isPlaying) {
                    mp.pause()
                    AudioPlayerManager.isPlaying = false
                    pausedByTransientFocus = false
                    abandonAudioFocus()
                } else {
                    if (requestAudioFocus(context)) {
                        mp.start()
                        AudioPlayerManager.isPlaying = true
                        pausedByTransientFocus = false
                        playerNotice = ""
                    } else {
                        playerNotice = "Аудиоканал занят (идёт звонок)"
                    }
                }
                updateMediaSessionState()
                return
            } catch (_: Exception) {}
        }
        if (currentPlaylist.isNotEmpty()) {
            val targetIdx = if (currentIndex in currentPlaylist.indices) currentIndex else 0
            playAt(context, targetIdx)
        }
    }

    fun pause() {
        try {
            if (mediaPlayer?.isPlaying == true) {
                mediaPlayer?.pause()
            }
        } catch (_: Exception) {}
        AudioPlayerManager.isPlaying = false
        pausedByTransientFocus = false
        abandonAudioFocus()
        updateMediaSessionState()
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceIn(0L, durationMs.coerceAtLeast(1L))
        positionMs = target
        try {
            mediaPlayer?.seekTo(target.toInt())
        } catch (_: Exception) {}
        updateMediaSessionState()
    }

    /** Возвращает размер следующего умного шага перемотки в секундах (20 -> 20 -> 10). */
    fun nextSmartSeekStepSec(): Int {
        return when {
            positionMs < 18_000L -> 20
            positionMs < 38_000L -> 20
            else -> 10
        }
    }

    /**
     * Умная промотка для быстрой оценки трека:
     * 1-я промотка (начало трека): +20 сек (к началу куплета)
     * 2-я промотка (до 38-й сек): +20 сек (к припеву)
     * Далее: по +10 сек
     */
    fun smartForwardSeek(context: Context) {
        if (currentTrack() == null) return
        val total = durationMs.coerceAtLeast(1L)
        if (total <= 5_000L) {
            next(context)
            return
        }

        val stepSec = nextSmartSeekStepSec()
        val target = positionMs + stepSec * 1000L

        if (target >= total - 4_000L) {
            if (positionMs >= total - 6_000L) {
                next(context)
            } else {
                val endTarget = (total - 4_000L).coerceAtLeast(0L)
                seekTo(endTarget)
                playerNotice = "⏩ Конец трека → ${formatMinSec(endTarget)}"
            }
        } else {
            seekTo(target)
            playerNotice = "⏩ +${stepSec}с → ${formatMinSec(target)}"
        }
    }

    private fun formatMinSec(ms: Long): String {
        val s = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d", s / 60L, s % 60L)
    }

    fun next(context: Context) {
        commitPendingDeleteImmediately(context)
        if (currentPlaylist.isEmpty()) return
        val nextIdx = if (currentIndex + 1 < currentPlaylist.size) currentIndex + 1 else 0
        playAt(context, nextIdx)
    }

    fun prev(context: Context) {
        commitPendingDeleteImmediately(context)
        if (currentPlaylist.isEmpty()) return
        if (positionMs > 4000L && mediaPlayer != null) {
            seekTo(0L)
            return
        }
        val prevIdx = if (currentIndex - 1 >= 0) currentIndex - 1 else currentPlaylist.lastIndex
        playAt(context, prevIdx)
    }

    /**
     * Нажатие на большую кнопку «Удалить» (или голосовая команда «удали» / «отмена»):
     * 1) Сразу переключает плеер на следующую песню.
     * 2) Запускает 4-секундный таймер отмены (при отмене возвращает удаляемую песню).
     */
    fun onDeleteButtonClicked(context: Context) {
        initSystemHooks(context)
        val appCtx = context.applicationContext

        val existingPending = pendingDeleteTrack
        if (existingPending != null) {
            val restoreIdx = pendingDeleteOriginalIndex
            val restoreFolder = pendingDeleteFolder
            cancelPendingDelete()

            if (allTracks.none { it.uri == existingPending.uri }) {
                allTracks.add(0, existingPending)
            }
            if (selectedFolder == restoreFolder || selectedFolder == ALL_FOLDERS) {
                if (currentPlaylist.none { it.uri == existingPending.uri }) {
                    val insertPos = restoreIdx.coerceIn(0, currentPlaylist.size)
                    currentPlaylist.add(insertPos, existingPending)
                    playAt(appCtx, insertPos, commitDelete = false)
                }
            }
            playerNotice = "Удаление отменено: ${existingPending.title}"
            return
        }

        val current = currentTrack() ?: return
        val oldIdx = currentIndex
        val oldFolder = selectedFolder

        pendingDeleteTrack = current
        pendingDeleteOriginalIndex = oldIdx
        pendingDeleteFolder = oldFolder
        deleteCountdownSec = 4

        allTracks.removeAll { it.uri == current.uri }
        currentPlaylist.removeAll { it.uri == current.uri }

        if (currentPlaylist.isEmpty()) {
            stopPlayback()
            currentIndex = -1
            coverBitmap = null
            ambientColor = Color(0xFF1C1C34)
            lastLoadedArtUri = ""
            updateMediaSessionState()
        } else {
            val nextIdx = oldIdx.coerceIn(0, currentPlaylist.lastIndex)
            playAt(appCtx, nextIdx, commitDelete = false)
        }

        scheduleNextCountdownTick(appCtx)
    }

    fun cancelPendingDelete() {
        deleteTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        deleteTimerRunnable = null
        pendingDeleteTrack = null
        pendingDeleteOriginalIndex = -1
        deleteCountdownSec = 0
    }

    private fun scheduleNextCountdownTick(appCtx: Context) {
        deleteTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            val target = pendingDeleteTrack ?: return@Runnable
            if (deleteCountdownSec > 1) {
                deleteCountdownSec -= 1
                scheduleNextCountdownTick(appCtx)
            } else {
                cancelPendingDelete()
                executePhysicalDelete(appCtx, target)
            }
        }
        deleteTimerRunnable = r
        mainHandler.postDelayed(r, 1000L)
    }

    /** Если пользователь переключил трек во время обратного отсчёта — удаляем сразу. */
    fun commitPendingDeleteImmediately(context: Context) {
        val target = pendingDeleteTrack ?: return
        cancelPendingDelete()
        executePhysicalDelete(context.applicationContext, target)
    }

    private fun executePhysicalDelete(appCtx: Context, track: LocalAudioTrack) {
        DeletedTracksManager.addDeleted(
            context = appCtx,
            displayTitle = track.displayFullName(),
            folder = track.folderName
        )

        var deletedOk = false

        if (hasAllFilesPermission() && track.filePath.isNotBlank()) {
            try {
                val f = File(track.filePath)
                if (!f.exists() || f.delete()) {
                    deletedOk = true
                    try {
                        MediaScannerConnection.scanFile(appCtx, arrayOf(track.filePath), null, null)
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }

        try {
            val rows = appCtx.contentResolver.delete(track.uri, null, null)
            if (rows > 0) deletedOk = true
        } catch (securityEx: SecurityException) {
            if (!deletedOk) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        val pi = MediaStore.createDeleteRequest(appCtx.contentResolver, listOf(track.uri))
                        pendingSystemDeleteTrack = track
                        pendingSystemDeleteSender = pi.intentSender
                        return
                    } catch (_: Exception) {}
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && securityEx is RecoverableSecurityException) {
                    pendingSystemDeleteTrack = track
                    pendingSystemDeleteSender = securityEx.userAction.actionIntent.intentSender
                    return
                }
            }
        } catch (_: Exception) {}

        if (!deletedOk && track.filePath.isNotBlank()) {
            try {
                val f = File(track.filePath)
                if (!f.exists() || f.delete()) {
                    deletedOk = true
                }
            } catch (_: Exception) {}
        }

        playerNotice = "Удалено: ${track.displayFullName()}"
    }

    fun onSystemDeleteResult(context: Context, granted: Boolean) {
        pendingSystemDeleteSender = null
        val track = pendingSystemDeleteTrack ?: return
        pendingSystemDeleteTrack = null
        if (granted) {
            playerNotice = "Удалено: ${track.displayFullName()}"
        } else {
            playerNotice = "Добавлено в ЧС (выдайте доступ к файлам для удаления)"
            refreshLibrary(context.applicationContext, keepCurrentTrack = true)
        }
    }

    private fun stopPlayback() {
        releasePlayer()
        AudioPlayerManager.isPlaying = false
        pausedByTransientFocus = false
        positionMs = 0L
        abandonAudioFocus()
        updateMediaSessionState()
    }

    private fun releasePlayer() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {}
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
    }

    /** Извлекает обложку и средний цвет превьюшки в фоновом потоке. */
    private fun loadArtworkAsync(context: Context, track: LocalAudioTrack) {
        val uriKey = track.uri.toString()
        if (uriKey == lastLoadedArtUri) return
        lastLoadedArtUri = uriKey

        val appCtx = context.applicationContext
        Thread {
            var decodedBmp: Bitmap? = null
            var computedColor = Color(0xFF1C1C34)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(appCtx, track.uri)
                val artBytes = retriever.embeddedPicture
                if (artBytes != null && artBytes.isNotEmpty()) {
                    decodedBmp = BitmapFactory.decodeByteArray(artBytes, 0, artBytes.size)
                    if (decodedBmp != null) {
                        computedColor = computeAverageAmbientColor(decodedBmp)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try { retriever.release() } catch (_: Throwable) {}
            }

            val imgBmp = decodedBmp?.asImageBitmap()
            mainHandler.post {
                if (lastLoadedArtUri == uriKey) {
                    coverBitmap = imgBmp
                    ambientColor = computedColor
                }
            }
        }.start()
    }

    /** Быстро считает средний цвет по сетке 16x16 и слегка приглушает для читаемости текста. */
    private fun computeAverageAmbientColor(src: Bitmap): Color {
        return try {
            val tiny = Bitmap.createScaledBitmap(src, 16, 16, true)
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var count = 0L
            for (y in 0 until tiny.height) {
                for (x in 0 until tiny.width) {
                    val px = tiny.getPixel(x, y)
                    rSum += (px shr 16) and 0xFF
                    gSum += (px shr 8) and 0xFF
                    bSum += px and 0xFF
                    count++
                }
            }
            if (tiny !== src) tiny.recycle()
            if (count == 0L) return Color(0xFF1C1C34)

            val r = ((rSum / count) * 0.48f).toInt().coerceIn(18, 125)
            val g = ((gSum / count) * 0.48f).toInt().coerceIn(18, 125)
            val b = ((bSum / count) * 0.48f).toInt().coerceIn(26, 135)
            Color(red = r, green = g, blue = b)
        } catch (_: Throwable) {
            Color(0xFF1C1C34)
        }
    }

    private fun scanMusicDownloaderOnly(context: Context): List<LocalAudioTrack> {
        val result = mutableListOf<LocalAudioTrack>()
        val seenPaths = HashSet<String>()

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

        val projection = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATA
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            }
        }.toTypedArray()

        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
        } else {
            "${MediaStore.Audio.Media.DATA} LIKE ?"
        }
        val selectionArgs = arrayOf("%MusicDownloader%")

        try {
            context.contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val durCol = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                } else -1

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val fileName = cursor.getString(nameCol) ?: continue
                    if (!fileName.matches(Regex(".*\\.(flac|mp3|m4a|ogg|wav)$", RegexOption.IGNORE_CASE))) {
                        continue
                    }

                    val dataPath = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                    if (dataPath.isNotEmpty() && !File(dataPath).exists()) {
                        continue
                    }
                    val relPath = if (relCol >= 0) cursor.getString(relCol).orEmpty() else ""
                    val folder = extractSubfolderName(relPath, dataPath)

                    val rawArtist = if (artistCol >= 0) cursor.getString(artistCol).orEmpty() else ""
                    val cleanArtist = if (rawArtist.equals("<unknown>", ignoreCase = true)) "" else rawArtist.trim()
                    val rawTitle = if (titleCol >= 0) cursor.getString(titleCol).orEmpty().trim() else ""
                    val dur = if (durCol >= 0) cursor.getLong(durCol).coerceAtLeast(0L) else 0L

                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    if (dataPath.isNotEmpty()) seenPaths.add(dataPath)

                    result.add(
                        LocalAudioTrack(
                            mediaId = id,
                            uri = uri,
                            filePath = dataPath,
                            fileName = fileName,
                            title = rawTitle.ifEmpty {
                                fileName.replace(Regex("\\.(flac|mp3|m4a|ogg|wav)$", RegexOption.IGNORE_CASE), "")
                            },
                            artist = cleanArtist,
                            folderName = folder,
                            durationMs = dur,
                        )
                    )
                }
            }
        } catch (_: Exception) {}

        // Резервный прямой обход Music/MusicDownloader для только что скачанных файлов
        try {
            @Suppress("DEPRECATION")
            val rootDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                "MusicDownloader"
            )
            if (rootDir.exists() && rootDir.isDirectory) {
                rootDir.walkTopDown().forEach { file ->
                    if (file.isFile &&
                        file.name.matches(Regex(".*\\.(flac|mp3|m4a|ogg|wav)$", RegexOption.IGNORE_CASE)) &&
                        file.absolutePath !in seenPaths
                    ) {
                        val parentName = file.parentFile?.name ?: ROOT_FOLDER
                        val folder = if (parentName.equals("MusicDownloader", ignoreCase = true)) {
                            ROOT_FOLDER
                        } else parentName

                        val base = file.nameWithoutExtension
                        val parts = base.split(" - ", limit = 2)
                        val artist = if (parts.size == 2) parts[0].trim() else ""
                        val title = if (parts.size == 2) parts[1].trim() else base

                        result.add(
                            LocalAudioTrack(
                                mediaId = -1L,
                                uri = Uri.fromFile(file),
                                filePath = file.absolutePath,
                                fileName = file.name,
                                title = title,
                                artist = artist,
                                folderName = folder,
                                durationMs = 0L,
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {}

        return result
    }

    private fun extractSubfolderName(relPath: String, dataPath: String): String {
        val source = relPath.ifBlank { dataPath }.replace('\\', '/')
        val marker = "MusicDownloader/"
        val idx = source.indexOf(marker, ignoreCase = true)
        if (idx < 0) return ROOT_FOLDER
        val after = source.substring(idx + marker.length).trim('/')
        if (after.isEmpty()) return ROOT_FOLDER
        val parts = after.split('/')
        return if (relPath.isBlank() && parts.size <= 1) {
            ROOT_FOLDER
        } else {
            parts.first().ifEmpty { ROOT_FOLDER }
        }
    }
}
