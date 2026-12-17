package ru.ymd.downloader

import android.content.Context
import android.media.audiofx.Equalizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class EqPreset(val title: String, val shortHint: String) {
    FLAT("Обычный", "Стандартный режим без коррекции (по умолчанию)"),
    SONY_RG475("Sony RG475", "Режим под музыкальный центр Sony MHC-RG475S (AUDIO IN)"),
    VOCAL_POP("Чёткий голос", "Акцент на вокал и разборчивость"),
    CLUB_DRIVE("Клуб / Драйв", "Плотный низ и читаемые верха"),
    ROCK_DETAIL("Рок / Детали", "Упругий бас и выразительная середина")
}

/** Эквалайзер плеера: по умолчанию «Обычный», включается при необходимости. */
object EqualizerManager {

    private const val PREFS_NAME = "ymd_eq_prefs"
    private const val KEY_PRESET = "eq_preset"

    private var equalizer: Equalizer? = null
    private var attachedSessionId: Int = 0
    private var prefsLoaded = false

    var currentPreset by mutableStateOf(EqPreset.FLAT)
        private set

    var isSupported by mutableStateOf(true)
        private set

    var statusNote by mutableStateOf(EqPreset.FLAT.shortHint)
        private set

    fun ensureLoaded(context: Context) {
        if (prefsLoaded) return
        prefsLoaded = true
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedName = prefs.getString(KEY_PRESET, EqPreset.FLAT.name).orEmpty()
        currentPreset = EqPreset.entries.firstOrNull { it.name == savedName } ?: EqPreset.FLAT
        statusNote = currentPreset.shortHint
    }

    fun selectPreset(context: Context, preset: EqPreset) {
        ensureLoaded(context)
        currentPreset = preset
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PRESET, preset.name)
            .apply()
        applyCurrentPreset()
    }

    fun attachToSession(context: Context, audioSessionId: Int) {
        ensureLoaded(context)
        if (audioSessionId <= 0) return

        if (equalizer != null && attachedSessionId == audioSessionId) {
            applyCurrentPreset()
            return
        }

        release()

        try {
            val eq = Equalizer(0, audioSessionId).apply {
                enabled = currentPreset != EqPreset.FLAT
            }
            equalizer = eq
            attachedSessionId = audioSessionId
            isSupported = true
            applyCurrentPreset()
        } catch (_: Throwable) {
            isSupported = false
            statusNote = "Эквалайзер недоступен на этом устройстве"
        }
    }

    fun release() {
        try {
            equalizer?.enabled = false
        } catch (_: Throwable) {}
        try {
            equalizer?.release()
        } catch (_: Throwable) {}
        equalizer = null
        attachedSessionId = 0
    }

    private fun applyCurrentPreset() {
        val eq = equalizer
        if (eq == null) {
            statusNote = currentPreset.shortHint
            return
        }

        try {
            val bands = eq.numberOfBands.toInt()
            if (bands <= 0) {
                statusNote = currentPreset.shortHint
                return
            }

            if (currentPreset == EqPreset.FLAT) {
                eq.enabled = false
                statusNote = currentPreset.shortHint
                return
            }

            val range = eq.bandLevelRange
            val minMb = range[0].toInt()
            val maxMb = range[1].toInt()
            eq.enabled = true

            for (band in 0 until bands) {
                val freqHz = eq.getCenterFreq(band.toShort()) / 1000.0
                val targetDb = targetGainDbForBand(currentPreset, freqHz)
                val millibels = (targetDb * 100.0).toInt().coerceIn(minMb, maxMb)
                eq.setBandLevel(band.toShort(), millibels.toShort())
            }
            statusNote = currentPreset.shortHint
        } catch (_: Throwable) {
            statusNote = "Не удалось применить полосы эквалайзера"
        }
    }

    private fun targetGainDbForBand(preset: EqPreset, freqHz: Double): Double {
        return when (preset) {
            EqPreset.FLAT -> 0.0
            EqPreset.SONY_RG475 -> when {
                freqHz < 110.0 -> 1.5
                freqHz < 380.0 -> -3.5
                freqHz < 1500.0 -> 2.0
                freqHz < 6000.0 -> 3.0
                else -> 2.5
            }
            EqPreset.VOCAL_POP -> when {
                freqHz < 110.0 -> 0.5
                freqHz < 380.0 -> -1.5
                freqHz < 1500.0 -> 3.5
                freqHz < 6000.0 -> 3.0
                else -> 1.5
            }
            EqPreset.CLUB_DRIVE -> when {
                freqHz < 110.0 -> 4.0
                freqHz < 380.0 -> -1.0
                freqHz < 1500.0 -> 0.5
                freqHz < 6000.0 -> 2.5
                else -> 3.5
            }
            EqPreset.ROCK_DETAIL -> when {
                freqHz < 110.0 -> 2.5
                freqHz < 380.0 -> -1.0
                freqHz < 1500.0 -> 2.5
                freqHz < 6000.0 -> 3.5
                else -> 3.0
            }
        }
    }
}
