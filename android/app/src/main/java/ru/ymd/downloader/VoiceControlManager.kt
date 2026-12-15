package ru.ymd.downloader

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat

/** Непрерывное голосовое управление плеером с фильтрацией ложных срабатываний в машине. */
object VoiceControlManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var appContext: Context? = null
    private var restartRunnable: Runnable? = null
    private var commandHandledInSession = false
    private var lastCommandElapsedMs = 0L

    /** Флаг активной сессии распознавания, чтобы AudioPlayerManager не ставил паузу на локальный микрофон. */
    @Volatile
    var isSessionActive: Boolean = false

    var isEnabled by mutableStateOf(false)
    var isListening by mutableStateOf(false)
    var lastHeardText by mutableStateOf("")
    var voiceError by mutableStateOf("")

    fun hasMicPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val appCtx = context.applicationContext
        appContext = appCtx
        isEnabled = enabled
        voiceError = ""

        if (!enabled) {
            lastHeardText = ""
            stopAndDestroy()
            return
        }

        if (!hasMicPermission(appCtx)) {
            isEnabled = false
            voiceError = "Нет доступа к микрофону"
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(appCtx)) {
            isEnabled = false
            voiceError = "На телефоне не установлен голосовой сервис Google"
            return
        }

        isSessionActive = true
        startListeningInternal(appCtx)
    }

    fun onHostResume(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (isEnabled && hasMicPermission(appCtx) && !isListening) {
            isSessionActive = true
            startListeningInternal(appCtx)
        }
    }

    fun onHostPause() {
        stopAndDestroy()
    }

    private fun stopAndDestroy() {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        restartRunnable = null
        isListening = false
        isSessionActive = false
        try {
            speechRecognizer?.stopListening()
        } catch (_: Throwable) {}
        try {
            speechRecognizer?.cancel()
        } catch (_: Throwable) {}
        try {
            speechRecognizer?.destroy()
        } catch (_: Throwable) {}
        speechRecognizer = null
    }

    private fun scheduleRestart(appCtx: Context, delayMs: Long) {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        if (!isEnabled || !AudioPlayerManager.isPlayerScreenOpen) {
            isListening = false
            isSessionActive = false
            return
        }
        isSessionActive = true
        val r = Runnable {
            if (isEnabled && AudioPlayerManager.isPlayerScreenOpen) {
                startListeningInternal(appCtx)
            } else {
                isSessionActive = false
            }
        }
        restartRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun startListeningInternal(appCtx: Context) {
        mainHandler.post {
            if (!isEnabled || !AudioPlayerManager.isPlayerScreenOpen) {
                isListening = false
                isSessionActive = false
                return@post
            }
            if (!hasMicPermission(appCtx)) {
                isEnabled = false
                isListening = false
                isSessionActive = false
                voiceError = "Нет доступа к микрофону"
                return@post
            }

            restartRunnable?.let { mainHandler.removeCallbacks(it) }
            restartRunnable = null
            try { speechRecognizer?.cancel() } catch (_: Throwable) {}
            try { speechRecognizer?.destroy() } catch (_: Throwable) {}
            speechRecognizer = null

            isSessionActive = true
            commandHandledInSession = false

            // Кратковременно приглушаем системный звук старта микрофона (музыку не трогаем)
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            var mutedNotif = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && am != null) {
                try {
                    am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
                    mutedNotif = true
                } catch (_: Throwable) {}
            }

            try {
                val recognizer = SpeechRecognizer.createSpeechRecognizer(appCtx)
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        isListening = true
                        isSessionActive = true
                        voiceError = ""
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        isListening = false
                    }

                    override fun onError(error: Int) {
                        isListening = false
                        if (!isEnabled) {
                            isSessionActive = false
                            return
                        }
                        when (error) {
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                isEnabled = false
                                isSessionActive = false
                                voiceError = "Разрешите доступ к микрофону"
                            }
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                                scheduleRestart(appCtx, 950L)
                            }
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                                voiceError = "Нет сети (загрузите офлайн-пакет речи в Google)"
                                scheduleRestart(appCtx, 1600L)
                            }
                            else -> {
                                scheduleRestart(appCtx, 320L)
                            }
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (commandHandledInSession) return
                        val matches = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            .orEmpty()
                        for (phrase in matches) {
                            if (tryProcessSpokenText(appCtx, phrase, isFinal = false)) {
                                commandHandledInSession = true
                                scheduleRestart(appCtx, 550L)
                                return
                            }
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        isListening = false
                        val matches = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            .orEmpty()
                        if (!commandHandledInSession) {
                            for (phrase in matches) {
                                if (tryProcessSpokenText(appCtx, phrase, isFinal = true)) {
                                    commandHandledInSession = true
                                    break
                                }
                            }
                        }
                        scheduleRestart(appCtx, 350L)
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 750L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
                }

                speechRecognizer = recognizer
                recognizer.startListening(intent)
                isListening = true
            } catch (_: Throwable) {
                isListening = false
                voiceError = "Ошибка микрофона"
                scheduleRestart(appCtx, 1400L)
            } finally {
                if (mutedNotif && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && am != null) {
                    mainHandler.postDelayed({
                        try {
                            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
                        } catch (_: Throwable) {}
                    }, 300L)
                }
            }
        }
    }

    private enum class VoiceCommand(val label: String, val allowOnPartial: Boolean) {
        NEXT("Следующий трек", allowOnPartial = true),
        PREV("Предыдущий трек", allowOnPartial = true),
        SMART_SEEK("Пролистать трек", allowOnPartial = true),
        PLAY("Продолжить", allowOnPartial = true),
        CANCEL_DELETE("Отмена удаления", allowOnPartial = true),
        PAUSE("Пауза", allowOnPartial = false),
        DELETE("Удаление трека", allowOnPartial = false),
        NEXT_FOLDER("Следующая папка", allowOnPartial = false),
        PREV_FOLDER("Предыдущая папка", allowOnPartial = false)
    }

    private fun tryProcessSpokenText(appCtx: Context, rawText: String, isFinal: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastCommandElapsedMs < 900L) return false

        val clean = rawText.trim()
            .lowercase()
            .replace('ё', 'е')
            .replace(Regex("[^a-zа-я0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return false

        val words = clean.split(' ').filter { it.isNotBlank() }
        // На промежуточных гипотезах ждём чёткое слово (1–2 слова), на финальных допускаем до 3 слов.
        // Фразы из текста песни (4+ слов) отсеиваются полностью.
        val maxWords = if (isFinal) 3 else 2
        if (words.isEmpty() || words.size > maxWords) return false

        val cmd = matchCommand(clean, words) ?: return false
        if (!isFinal && !cmd.allowOnPartial) return false

        lastCommandElapsedMs = now
        lastHeardText = "«$rawText» → ${cmd.label}"

        when (cmd) {
            VoiceCommand.NEXT -> AudioPlayerManager.next(appCtx)
            VoiceCommand.PREV -> AudioPlayerManager.prev(appCtx)
            VoiceCommand.SMART_SEEK -> AudioPlayerManager.smartForwardSeek(appCtx)
            VoiceCommand.PAUSE -> {
                AudioPlayerManager.pause()
                AudioPlayerManager.playerNotice = "Голос: пауза"
            }
            VoiceCommand.PLAY -> {
                if (!AudioPlayerManager.isPlaying) {
                    AudioPlayerManager.togglePlayPause(appCtx)
                }
            }
            VoiceCommand.DELETE -> {
                if (AudioPlayerManager.pendingDeleteTrack == null) {
                    AudioPlayerManager.onDeleteButtonClicked(appCtx)
                }
            }
            VoiceCommand.CANCEL_DELETE -> {
                if (AudioPlayerManager.pendingDeleteTrack != null) {
                    AudioPlayerManager.onDeleteButtonClicked(appCtx)
                }
            }
            VoiceCommand.NEXT_FOLDER -> AudioPlayerManager.nextFolder(appCtx)
            VoiceCommand.PREV_FOLDER -> AudioPlayerManager.prevFolder(appCtx)
        }
        return true
    }

    private fun matchCommand(phrase: String, words: List<String>): VoiceCommand? {
        // 1. Отмена удаления (только когда активен 4-секундный таймер отмены)
        if (AudioPlayerManager.pendingDeleteTrack != null) {
            if (phrase in setOf("отмена", "отмени", "отменить", "не удаляй", "не удалять", "оставь", "оставить", "верни", "вернуть", "стой", "нет") ||
                words.any { it.startsWith("отмен") || it.startsWith("остав") || it.startsWith("верн") }
            ) {
                return VoiceCommand.CANCEL_DELETE
            }
        }

        // 2. Переключение папок / альбомов
        if (words.any { it.startsWith("папк") || it.startsWith("альбом") }) {
            return if (words.any { it == "назад" || it.startsWith("предыдущ") }) {
                VoiceCommand.PREV_FOLDER
            } else {
                VoiceCommand.NEXT_FOLDER
            }
        }

        // 3. Умная промотка («пролистай», «перелистни», «промотай», «перемотай»)
        if (words.any {
                it in setOf(
                    "пролистай", "пролистать", "пролистывай", "листай", "листать",
                    "перелистни", "перелистнуть", "перелистай", "перелистать",
                    "промотай", "промотать", "мотай", "мотать",
                    "перемотай", "перемотать", "прокрути", "прокрутить", "крути"
                )
            } || phrase in setOf("мотай вперед", "листай вперед", "промотай вперед", "пролистай вперед")
        ) {
            return VoiceCommand.SMART_SEEK
        }

        // 4. Удаление песни (только финальный результат, строго по целевым словам)
        if (words.any {
                it in setOf(
                    "удали", "удалить", "удаляй", "удаляем",
                    "убери", "убрать", "убирай",
                    "выкинь", "выкинуть", "сотри", "стереть",
                    "мусор", "корзина", "корзину"
                )
            } || phrase in setOf("в мусор", "в корзину", "в черный список", "черный список", "удали песню", "удали трек")
        ) {
            return VoiceCommand.DELETE
        }

        // 5. Пауза / стоп (только финальный результат, без ложных подстрок вроде «тих»)
        if (words.any {
                it in setOf(
                    "пауза", "паузу", "стоп", "стой",
                    "останови", "остановить", "остановись", "останавливай",
                    "тихо", "потише", "хватит", "подожди", "замри"
                )
            } || phrase in setOf("на паузу", "ставь паузу", "поставь паузу")
        ) {
            return VoiceCommand.PAUSE
        }

        // 6. Продолжить / включить воспроизведение
        if (words.any {
                it in setOf(
                    "продолжи", "продолжить", "продолжай",
                    "включи", "включить", "включай",
                    "играй", "играть", "пуск", "поехали",
                    "возобнови", "возобновить", "возобновляй"
                )
            }
        ) {
            return VoiceCommand.PLAY
        }

        // 7. Следующий трек
        if (words.any {
                it in setOf(
                    "дальше", "далее", "вперед",
                    "переключи", "переключить", "переключай",
                    "следующий", "следующая", "следующую", "следующее",
                    "пропусти", "пропустить", "пропускай",
                    "скип", "скипни", "другую", "другой"
                )
            } || phrase in setOf("следующий трек", "следующая песня", "другую песню")
        ) {
            return VoiceCommand.NEXT
        }

        // 8. Предыдущий трек
        if (words.any {
                it in setOf(
                    "назад", "сначала",
                    "предыдущий", "предыдущая", "предыдущую", "предыдущее",
                    "повтори", "повторить", "повторяй"
                )
            } || phrase in setOf("еще раз", "предыдущий трек", "предыдущая песня")
        ) {
            return VoiceCommand.PREV
        }

        return null
    }
}
