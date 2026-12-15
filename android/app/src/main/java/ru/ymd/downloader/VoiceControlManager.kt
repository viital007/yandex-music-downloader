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
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat

/** Непрерывное голосовое управление плеером без необходимости касаться экрана в поездке. */
object VoiceControlManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var appContext: Context? = null
    private var restartRunnable: Runnable? = null
    private var commandHandledInSession = false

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

        startListeningInternal(appCtx)
    }

    fun onHostResume(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (isEnabled && hasMicPermission(appCtx) && !isListening) {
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
            return
        }
        val r = Runnable {
            if (isEnabled && AudioPlayerManager.isPlayerScreenOpen) {
                startListeningInternal(appCtx)
            }
        }
        restartRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun startListeningInternal(appCtx: Context) {
        mainHandler.post {
            if (!isEnabled || !AudioPlayerManager.isPlayerScreenOpen) {
                isListening = false
                return@post
            }
            if (!hasMicPermission(appCtx)) {
                isEnabled = false
                isListening = false
                voiceError = "Нет доступа к микрофону"
                return@post
            }

            stopAndDestroy()
            commandHandledInSession = false

            // Кратковременно приглушаем системный звук «пиканья» при старте микрофона (музыку не трогаем)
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
                        if (!isEnabled) return
                        when (error) {
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                isEnabled = false
                                voiceError = "Разрешите доступ к микрофону"
                            }
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                                scheduleRestart(appCtx, 1100L)
                            }
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                                voiceError = "Нет сети (включите офлайн-пакет речи в настройках)"
                                scheduleRestart(appCtx, 1800L)
                            }
                            else -> {
                                // ERROR_NO_MATCH, ERROR_SPEECH_TIMEOUT и др. — перезапускаем прослушивание
                                scheduleRestart(appCtx, 400L)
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
                                scheduleRestart(appCtx, 650L)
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
                        scheduleRestart(appCtx, 450L)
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
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                }

                speechRecognizer = recognizer
                recognizer.startListening(intent)
                isListening = true
            } catch (e: Throwable) {
                isListening = false
                voiceError = "Ошибка микрофона"
                scheduleRestart(appCtx, 1500L)
            } finally {
                if (mutedNotif && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && am != null) {
                    mainHandler.postDelayed({
                        try {
                            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
                        } catch (_: Throwable) {}
                    }, 350L)
                }
            }
        }
    }

    private enum class VoiceCommand(val label: String) {
        NEXT("Следующий трек"),
        PREV("Предыдущий трек"),
        PAUSE("Пауза"),
        PLAY("Воспроизведение"),
        DELETE("Удаление трека"),
        CANCEL_DELETE("Отмена удаления"),
        NEXT_FOLDER("Следующая папка"),
        PREV_FOLDER("Предыдущая папка")
    }

    private fun tryProcessSpokenText(appCtx: Context, rawText: String, isFinal: Boolean): Boolean {
        val clean = rawText.trim().lowercase().replace('ё', 'е')
        if (clean.isEmpty()) return false

        // Фильтр от фоновых слов из текста песни: голосовая команда всегда короткая (1–4 слова)
        val words = clean.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size > 4) return false

        val cmd = matchCommand(clean) ?: return false
        lastHeardText = "«$rawText» → ${cmd.label}"

        when (cmd) {
            VoiceCommand.NEXT -> AudioPlayerManager.next(appCtx)
            VoiceCommand.PREV -> AudioPlayerManager.prev(appCtx)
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

    private fun matchCommand(text: String): VoiceCommand? {
        // 1. Сначала проверяем отмену удаления (если прямо сейчас идёт 4-сек таймер)
        if (AudioPlayerManager.pendingDeleteTrack != null) {
            if (text.contains("отмен") ||
                text.contains("не удал") ||
                text.contains("остав") ||
                text.contains("верн") ||
                text == "стой" ||
                text == "нет"
            ) {
                return VoiceCommand.CANCEL_DELETE
            }
        }

        // 2. Переключение папок / альбомов
        if (text.contains("папк") || text.contains("альбом")) {
            return if (text.contains("назад") || text.contains("предыдущ")) {
                VoiceCommand.PREV_FOLDER
            } else {
                VoiceCommand.NEXT_FOLDER
            }
        }

        // 3. Удаление песни
        if (text.contains("удал") ||
            text.contains("мусор") ||
            text.contains("корзин") ||
            text.contains("черн") ||
            text.contains("плох") ||
            text.contains("убер") ||
            text.contains("убрат") ||
            text.contains("сотри") ||
            text.contains("стерет")
        ) {
            return VoiceCommand.DELETE
        }

        // 4. Пауза / стоп
        if (text.contains("пауз") ||
            text == "стоп" ||
            text == "стой" ||
            text.contains("останов") ||
            text.contains("тих") ||
            text.contains("хватит") ||
            text.contains("подожд") ||
            text.contains("замр")
        ) {
            return VoiceCommand.PAUSE
        }

        // 5. Воспроизведение / продолжить
        if (text.contains("игра") ||
            text.contains("продолж") ||
            text == "пуск" ||
            text.contains("включ") ||
            text.contains("поехал") ||
            text.contains("возобнов")
        ) {
            return VoiceCommand.PLAY
        }

        // 6. Следующий трек
        if (text.contains("дальш") ||
            text.contains("следующ") ||
            text.contains("вперед") ||
            text.contains("пропуст") ||
            text.contains("скип") ||
            text.contains("переключ") ||
            text == "другую" ||
            text == "другой"
        ) {
            return VoiceCommand.NEXT
        }

        // 7. Предыдущий трек
        if (text.contains("назад") ||
            text.contains("предыдущ") ||
            text.contains("сначал") ||
            text.contains("повтор") ||
            text == "еще раз"
        ) {
            return VoiceCommand.PREV
        }

        return null
    }
}
