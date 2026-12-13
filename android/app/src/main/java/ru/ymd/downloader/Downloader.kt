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

    data class Result(
        val fileName: String,
        val format: String,
        val relativePath: String,
        val existingFolder: String? = null,
    )

    private data class ExistingEntry(
        val fileName: String,
        val folder: String, // "" для корня MusicDownloader, иначе имя подпапки
        val size: Long,
        val uri: Uri?,
    ) {
        val relativePath: String
            get() = if (folder.isEmpty()) fileName else "$folder/$fileName"
    }

    /** Индекс всех существующих треков во всех папках внутри Music/MusicDownloader. */
    private val existingIndex = HashMap<String, MutableList<ExistingEntry>>()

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

    /** Сканирует корневую папку Music/MusicDownloader и все её подпапки в память. */
    fun refreshIndex() {
        existingIndex.clear()

        val rootDir = rootMusicDownloaderDir()
        if (rootDir.exists() && rootDir.isDirectory) {
            try {
                rootDir.walkTopDown().forEach { file ->
                    if (file.isFile && isAudioFileName(file.name)) {
                        val relParent = file.parentFile?.relativeToOrNull(rootDir)?.path
                            ?.replace('\\', '/')
                            ?.trim('/')
                            ?: ""
                        recordEntry(file.name, relParent, file.length(), null)
                    }
                }
            } catch (_: Exception) {}
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.SIZE
            )
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("%MusicDownloader%")
            try {
                resolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                    val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val pathIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    while (cursor.moveToNext()) {
                        val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                        val relPath = if (pathIdx >= 0) cursor.getString(pathIdx) else null
                        val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else -1L
                        val id = if (idIdx >= 0) cursor.getLong(idIdx) else -1L
                        if (!name.isNullOrBlank() && !relPath.isNullOrBlank() && isAudioFileName(name)) {
                            val subFolder = extractSubFolder(relPath)
                            if (subFolder != null) {
                                val uri = if (id >= 0) {
                                    ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                                } else null
                                recordEntry(name, subFolder, size, uri)
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun isAudioFileName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext == "mp3" || ext == "flac" || ext == "m4a"
    }

    private fun extractSubFolder(relPath: String): String? {
        val norm = relPath.replace('\\', '/').trimEnd('/')
        return when {
            norm.endsWith("MusicDownloader") -> ""
            norm.contains("MusicDownloader/") -> norm.substringAfter("MusicDownloader/")
            else -> null
        }
    }

    private fun recordEntry(fileName: String, folder: String, size: Long, uri: Uri?) {
        val key = fileName.lowercase()
        val list = existingIndex.getOrPut(key) { mutableListOf() }
        val existingIdx = list.indexOfFirst { it.folder == folder }
        if (existingIdx >= 0) {
            val prev = list[existingIdx]
            list[existingIdx] = ExistingEntry(
                fileName = fileName,
                folder = folder,
                size = maxOf(prev.size, size),
                uri = uri ?: prev.uri
            )
        } else {
            list.add(ExistingEntry(fileName, folder, size, uri))
        }
    }

    /**
     * Быстрая проверка без обращения к сети по ВСЕМ папкам внутри Music/MusicDownloader.
     * Если трек (> 10 КБ) уже лежит в любой папке, возвращает информацию о нём.
     */
    fun findExistingTrackAnywhere(track: Track, quality: Quality): Result? {
        val base = track.baseName()
        val exts = when (quality) {
            Quality.FLAC -> listOf("flac", "m4a", "mp3")
            Quality.AUTO -> listOf("flac", "mp3", "m4a")
            Quality.MP3_320 -> listOf("mp3", "m4a", "flac")
        }
        for (ext in exts) {
            val fileName = "$base.$ext"
            val entries = existingIndex[fileName.lowercase()] ?: continue
            val valid = entries.firstOrNull { it.size > 10 * 1024L }
            if (valid != null) {
                return Result(
                    fileName = valid.fileName,
                    format = ext,
                    relativePath = valid.relativePath,
                    existingFolder = valid.folder
                )
            }
        }
        return null
    }

    /**
     * @param targetFolder пустая строка для корня MusicDownloader или имя подпапки плейлиста
     */
    fun downloadTrack(
        track: Track,
        token: String,
        quality: Quality,
        wantNativeFlac: Boolean,
        wantLyrics: Boolean,
        targetFolder: String = "",
        onBytes: ((Long, Long) -> Unit)? = null,
    ): Result {
        val source = YandexMusic.getAudioSource(track, quality, token)
        if (wantLyrics && track.lyrics.isBlank()) {
            track.lyrics = YandexMusic.fetchLyrics(track.trackId, token)
        }
        return save(source, track, wantNativeFlac, targetFolder, onBytes)
    }

    /**
     * Скачивает, расшифровывает и сохраняет трек в указанную подпапку.
     */
    fun save(
        source: AudioSource,
        track: Track,
        wantNativeFlac: Boolean,
        targetFolder: String = "",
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
                saveToMusic("$name.flac", "audio/flac", bytes.size.toLong(), hasCover = true, targetFolder) {
                    it.write(bytes)
                }

            FlacRemux.isMp4(bytes) -> {
                val plan = if (wantNativeFlac) {
                    try { FlacRemux.plan(bytes) } catch (e: FlacRemux.NotFlacMp4) { null }
                } else null
                if (plan != null) {
                    val counter = CountingOutputStream()
                    FlacRemux.write(bytes, plan, track, cover, counter)
                    saveToMusic("$name.flac", "audio/flac", counter.count, hasCover = cover != null, targetFolder) {
                        FlacRemux.write(bytes, plan, track, cover, it)
                    }
                } else {
                    saveToMusic("$name.m4a", "audio/mp4", bytes.size.toLong(), hasCover = true, targetFolder) {
                        it.write(bytes)
                    }
                }
            }

            else -> {
                val tagged = Id3.attach(bytes, track, cover)
                saveToMusic("$name.mp3", "audio/mpeg", tagged.size.toLong(), hasCover = cover != null, targetFolder) {
                    it.write(tagged)
                }
            }
        }
    }

    /** Создаёт или обновляет файл плейлиста .m3u в корне «Музыка/MusicDownloader». */
    fun saveM3uPlaylist(playlistTitle: String, relativePaths: List<String>): String? {
        if (relativePaths.isEmpty()) return null
        val safeTitle = TrackBatch.sanitizeFolder(playlistTitle)
        val m3uName = "$safeTitle.m3u"
        val content = buildString {
            appendLine("#EXTM3U")
            for (rel in relativePaths) {
                appendLine(rel)
            }
        }.toByteArray(Charsets.UTF_8)

        val subDir = "MusicDownloader"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val filesUri = MediaStore.Files.getContentUri("external")
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            val selectionArgs = arrayOf(m3uName, "${Environment.DIRECTORY_MUSIC}/$subDir/")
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

            val direct = File(rootMusicDownloaderDir(), m3uName)
            if (direct.exists()) {
                try { direct.delete() } catch (_: Exception) {}
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, m3uName)
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/x-mpegurl")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/$subDir")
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
            val file = File(rootMusicDownloaderDir(), m3uName)
            file.parentFile?.mkdirs()
            file.writeBytes(content)
        }
        return m3uName
    }

    private fun rootMusicDownloaderDir(): File {
        @Suppress("DEPRECATION")
        return File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            "MusicDownloader"
        )
    }

    private fun directTargetFile(fileName: String, targetFolder: String): File {
        val dir = if (targetFolder.isEmpty()) rootMusicDownloaderDir()
        else File(rootMusicDownloaderDir(), targetFolder)
        return File(dir, fileName)
    }

    /** Удаляет недокачанный файл только в целевой папке, чтобы не плодить дубли с (1). */
    private fun tryDeleteIncompleteInTarget(fileName: String, targetFolder: String): Uri? {
        var leftoverUri: Uri? = null

        val direct = directTargetFile(fileName, targetFolder)
        if (direct.exists()) {
            try { direct.delete() } catch (_: Exception) {}
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH)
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
                    val pathIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    while (cursor.moveToNext()) {
                        val relPath = if (pathIdx >= 0) cursor.getString(pathIdx) else null
                        if (relPath != null && extractSubFolder(relPath) == targetFolder && idIdx >= 0) {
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

    /** Сохранение в «Музыка/MusicDownloader» или подпапку плейлиста с проверкой уникальности по всем папкам. */
    private fun saveToMusic(
        fileName: String,
        mime: String,
        expectedSize: Long,
        hasCover: Boolean,
        targetFolder: String,
        write: (OutputStream) -> Unit
    ): Result {
        val ext = fileName.substringAfterLast('.')
        val entries = existingIndex[fileName.lowercase()].orEmpty()

        // Проверяем, нет ли уже полного файла с таким размером в ЛЮБОЙ папке
        val alreadyCompleteEntry = entries.firstOrNull { entry ->
            if (hasCover) entry.size == expectedSize && expectedSize > 0
            else entry.size >= expectedSize && expectedSize > 0
        }

        if (alreadyCompleteEntry != null) {
            return Result(
                fileName = alreadyCompleteEntry.fileName,
                format = ext,
                relativePath = alreadyCompleteEntry.relativePath,
                existingFolder = alreadyCompleteEntry.folder
            )
        }

        // Если в целевой папке лежит недокачанный огрызок — удаляем его перед записью
        var existingUriInTarget: Uri? = null
        if (entries.any { it.folder == targetFolder }) {
            existingUriInTarget = tryDeleteIncompleteInTarget(fileName, targetFolder)
        }

        val relativeDir = if (targetFolder.isEmpty()) {
            "${Environment.DIRECTORY_MUSIC}/MusicDownloader"
        } else {
            "${Environment.DIRECTORY_MUSIC}/MusicDownloader/$targetFolder"
        }
        val relResultPath = if (targetFolder.isEmpty()) fileName else "$targetFolder/$fileName"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver

            if (existingUriInTarget != null) {
                try {
                    val out = resolver.openOutputStream(existingUriInTarget, "wt")
                    if (out != null) {
                        BufferedOutputStream(out, 256 * 1024).use(write)
                        recordEntry(fileName, targetFolder, expectedSize, existingUriInTarget)
                        return Result(fileName, ext, relResultPath, existingFolder = null)
                    }
                } catch (_: Exception) {}
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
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
            recordEntry(fileName, targetFolder, expectedSize, uri)
        } else {
            val file = directTargetFile(fileName, targetFolder)
            file.parentFile?.mkdirs()
            try {
                BufferedOutputStream(file.outputStream(), 256 * 1024).use(write)
            } catch (e: Throwable) {
                file.delete()
                throw e
            }
            recordEntry(fileName, targetFolder, file.length(), null)
        }
        return Result(fileName, ext, relResultPath, existingFolder = null)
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
