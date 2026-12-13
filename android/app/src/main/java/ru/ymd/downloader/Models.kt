package ru.ymd.downloader

/** Один трек (или эпизод подкаста) со всеми метаданными для тегов. */
data class Track(
    val trackId: String,
    val albumId: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtist: String = "",
    val year: String = "",
    val genre: String = "",
    val trackNum: Int = 0,
    val trackTotal: Int = 0,
    val discNum: Int = 0,
    val coverUri: String = "",
    var lyrics: String = "",
) {
    /** Имя файла без расширения: «Исполнитель - Название». */
    fun baseName(): String {
        val a = sanitize(artist)
        val t = sanitize(title).ifEmpty { "track_$trackId" }
        return if (a.isNotEmpty()) "$a - $t" else t
    }

    /** Меняем на подчёркивание всё, что нельзя использовать в имени файла. */
    private fun sanitize(s: String): String {
        val forbidden = "<>:\"/\\|?*"
        val cleaned = buildString {
            for (ch in s) {
                append(if (ch.code < 0x20 || forbidden.contains(ch)) '_' else ch)
            }
        }
        return cleaned.trim().take(120)
    }
}

/** Пакет треков с названием альбома/плейлиста. */
data class TrackBatch(
    val title: String,
    val tracks: List<Track>,
    val isCollection: Boolean,
) {
    companion object {
        /** Очищает название плейлиста/альбома для использования в качестве имени папки. */
        fun sanitizeFolder(raw: String): String {
            val forbidden = "<>:\"/\\|?*"
            val cleaned = buildString {
                for (ch in raw) {
                    append(if (ch.code < 0x20 || forbidden.contains(ch)) '_' else ch)
                }
            }
            return cleaned.trim(' ', '.').take(80).ifEmpty { "Playlist" }
        }
    }
}

/** Ссылка, поставленная пользователем в очередь на скачивание. */
data class QueuedLink(
    val url: String,
    val label: String,
)

/** Трек, не скачавшийся с первого раза, с сохранением его исходной папки/сборки. */
data class FailedTrackEntry(
    val track: Track,
    val batchTitle: String,
    val isCollection: Boolean,
    val sourceUrl: String,
)

/** Запись в журнале загрузок. */
data class LogEntry(
    val text: String,
    val isError: Boolean,
)

/** Что вернул API для скачивания: ссылка, кодек и (для FLAC) ключ расшифровки. */
data class AudioSource(
    val url: String,
    val codec: String,
    val encryptionKey: String? = null,
)

/** Разобранная ссылка Яндекс.Музыки. */
sealed class YmLink {
    data class TrackLink(val trackId: String, val albumId: String?) : YmLink()
    data class AlbumLink(val albumId: String) : YmLink()
    data class PlaylistLink(val owner: String?, val kinds: String?, val uuid: String?) : YmLink()
}

/** Качество, которое выбирает пользователь. */
enum class Quality { AUTO, FLAC, MP3_320 }
