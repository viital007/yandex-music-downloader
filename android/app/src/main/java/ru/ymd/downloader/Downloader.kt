package ru.ymd.downloader

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream

/**
 * Скачивание трека: получить ссылку, расшифровать при необходимости,
 * переупаковать FLAC, вшить теги и сохранить в общую папку «Музыка».
 */
class Downloader(private val context: Context) {

    data class Result(val fileName: String, val format: String)

    /** Поток-счётчик: считает точный размер итогового файла без выделения памяти (0 байт ОЗУ). */
    private class CountingOutputStream : OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count += len
        }
    }

    /** Быстрая проверка без обращения к сети: если трек уже есть в папке (> 10 КБ), возвращает его имя. */
    fun findExistingTrackFile(track: Track, quality: Quality): Result? {
        val base = track.baseName()
        val exts = when (quality) {
            Quality.FLAC -> listOf("flac", "m4a", "mp3")
            Quality.AUTO -> listOf("flac", "mp3", "m4a")
            Quality.MP3_320 -> listOf("mp3", "m4a", "flac")
        }
        for (ext in exts) {
            val fileName = "$base.$ext"
            if (getExistingFileSize(fileName) > 10 * 1024L) {
                return Result(fileName, ext)
            }
        }
        return null
    }

    /**
     * @param wantNativeFlac переупаковывать FLAC-в-MP4 в настоящий .flac
     * @param wantLyrics вшивать текст песни
     */
    fun downloadTrack(
        track: Track,
        token: String,
        quality: Quality,
        wantNativeFlac: Boolean,
        wantLyrics: Boolean,
        onBytes: ((Long, Long) -> Unit)? = null,
    ): Result {
        val source = YandexMusic.getAudioSource(track, quality, token)
        if (wantLyrics && track.lyrics.isBlank()) {
            track.lyrics = YandexMusic.fetchLyrics(track.trackId, token)
        }
        return save(source, track, wantNativeFlac, onBytes)
    }

    /**
     * Скачивает, расшифровывает и сохраняет трек.
     */
    fun save(
        source: AudioSource,
        track: Track,
        wantNativeFlac: Boolean,
        onBytes: ((Long, Long) -> Unit)? = null,
    ): Result {
        val bytes = Http.getBytes(source.url, onBytes)

        if (bytes.size < 1024) {
            throw Exception(
                "Аудио скачалось пустым (${bytes.size} байт). Обычно это значит, " +
                        "что ссылка устарела — попробуйте ещё раз."
            )
        }

        source.encryptionKey?.let { Crypto.decryptAesCtrInPlace(bytes, it) }

        val cover = try {
            YandexMusic.coverUrl(track.coverUri)?.let { Http.getBytes(it) }
        } catch (e: Exception) { null }

        val name = track.baseName()
        return when {
            FlacRemux.isNativeFlac(bytes) ->
                saveToMusic("$name.flac", "audio/flac", bytes.size.toLong(), hasCover = true) {
                    it.write(bytes)
                }

            FlacRemux.isMp4(bytes) -> {
                val plan = if (wantNativeFlac) {
                    try { FlacRemux.plan(bytes) } catch (e: FlacRemux.NotFlacMp4) { null }
                } else null
                if (plan != null) {
                    val counter = CountingOutputStream()
                    FlacRemux.write(bytes, plan, track, cover, counter)
                    saveToMusic("$name.flac", "audio/flac", counter.count, hasCover = cover != null) {
                        FlacRemux.write(bytes, plan, track, cover, it)
                    }
                } else {
                    saveToMusic("$name.m4a", "audio/mp4", bytes.size.toLong(), hasCover = true) {
                        it.write(bytes)
                    }
                }
            }

            else -> {
                val tagged = Id3.attach(bytes, track, cover)
                saveToMusic("$name.mp3", "audio/mpeg", tagged.size.toLong(), hasCover = cover != null) {
                    it.write(tagged)
                }
            }
        }
    }

    /** Создаёт или обновляет файл плейлиста .m3u в папке «Музыка/MusicDownloader». */
    fun saveM3uPlaylist(playlistTitle: String, fileNames: List<String>): String? {
        if (fileNames.isEmpty()) return null
        val forbidden = "<>:\"/\\|?*"
        val safeTitle = buildString {
            for (ch in playlistTitle) {
                append(if (ch.code < 0x20 || forbidden.contains(ch)) '_' else ch)
            }
        }.trim().take(100).ifEmpty { "Playlist" }

        val m3uName = "$safeTitle.m3u"
        val content = buildString {
            appendLine("#EXTM3U")
            for (fn in fileNames) {
                appendLine(fn)
            }
        }.toByteArray(Charsets.UTF_8)

        val subDir = "MusicDownloader"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val filesUri = MediaStore.Files.getContentUri("external")
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf(m3uName, "%$subDir%")
            try {
                resolver.query(filesUri, projection, selection, selectionArgs, null)?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                    while (cursor.moveToNext()) {
                        if (idIdx >= 0) {
                            val id = cursor.getLong(idIdx)
                            val uri = ContentUris.withAppendedId(filesUri, id)
                            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                        }
                    }
                }
            } catch (_: Exception) {}

            val direct = directMusicFile(m3uName)
            if (direct.exists()) {
                try { direct.delete() } catch (_: Exception) {}
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, m3uName)
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/x-mpegurl")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC + File.separator + subDir
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(filesUri, values) ?: return null
            try {
                resolver.openOutputStream(uri)?.use { it.write(content) }
            } catch (e: Throwable) {
                resolver.delete(uri, null, null)
                return null
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            val file = directMusicFile(m3uName)
            file.parentFile?.mkdirs()
            file.writeBytes(content)
        }
        return m3uName
    }

    private fun directMusicFile(fileName: String): File {
        @Suppress("DEPRECATION")
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            "MusicDownloader"
        )
        return File(dir, fileName)
    }

    /** Возвращает размер существующего файла (и через MediaStore, и напрямую с диска) или -1. */
    private fun getExistingFileSize(fileName: String): Long {
        var maxSize = -1L

        val direct = directMusicFile(fileName)
        if (direct.exists()) {
            maxSize = direct.length()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val projection = arrayOf(MediaStore.MediaColumns.SIZE)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf(fileName, "%MusicDownloader%")
            try {
                resolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    while (cursor.moveToNext()) {
                        if (sizeIdx >= 0) {
                            val size = cursor.getLong(sizeIdx)
                            if (size > maxSize) maxSize = size
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return maxSize
    }

    /** Пытается удалить старый недокачанный файл и возвращает его Uri, если удалить не удалось. */
    private fun tryDeleteExistingFile(fileName: String): Uri? {
        var leftoverUri: Uri? = null

        val direct = directMusicFile(fileName)
        if (direct.exists()) {
            try { direct.delete() } catch (_: Exception) {}
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf(fileName, "%MusicDownloader%")
            try {
                resolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                    while (cursor.moveToNext()) {
                        if (idIdx >= 0) {
                            val id = cursor.getLong(idIdx)
                            val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                            val deleted = try {
                                resolver.delete(uri, null, null) > 0
                            } catch (_: Exception) {
                                false
                            }
                            if (!deleted && leftoverUri == null) {
                                leftoverUri = uri
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return leftoverUri
    }

    /** Сохранение в общую папку «Музыка/MusicDownloader». */
    private fun saveToMusic(
        fileName: String,
        mime: String,
        expectedSize: Long,
        hasCover: Boolean,
        write: (OutputStream) -> Unit
    ): Result {
        val existingSize = getExistingFileSize(fileName)
        val alreadyComplete = if (hasCover) {
            existingSize == expectedSize && expectedSize > 0
        } else {
            existingSize >= expectedSize && expectedSize > 0
        }

        if (alreadyComplete) {
            return Result(fileName, fileName.substringAfterLast('.'))
        }

        var existingUri: Uri? = null
        if (existingSize >= 0) {
            existingUri = tryDeleteExistingFile(fileName)
        }

        val subDir = "MusicDownloader"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver

            if (existingUri != null) {
                try {
                    val out = resolver.openOutputStream(existingUri, "wt")
                    if (out != null) {
                        BufferedOutputStream(out, 256 * 1024).use(write)
                        return Result(fileName, fileName.substringAfterLast('.'))
                    }
                } catch (_: Exception) {}
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC + File.separator + subDir
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw Exception("Не удалось создать файл в папке «Музыка»")
            try {
                val out = resolver.openOutputStream(uri) ?: throw Exception("Не удалось записать файл")
                BufferedOutputStream(out, 256 * 1024).use(write)
            } catch (e: Throwable) {
                resolver.delete(uri, null, null)
                throw e
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            val file = directMusicFile(fileName)
            file.parentFile?.mkdirs()
            try {
                BufferedOutputStream(file.outputStream(), 256 * 1024).use(write)
            } catch (e: Throwable) {
                file.delete()
                throw e
            }
        }
        return Result(fileName, fileName.substringAfterLast('.'))
    }

    companion object {
        /** Возвращает свободное место в папке Музыка в мегабайтах. */
        fun getFreeMusicSpaceMb(): Long {
            return try {
                @Suppress("DEPRECATION")
                val path = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                if (!path.exists()) path.mkdirs()
                val stat = StatFs(path.absolutePath)
                stat.availableBytes / (1024L * 1024L)
            } catch (_: Exception) {
                -1L
            }
        }
    }
}
