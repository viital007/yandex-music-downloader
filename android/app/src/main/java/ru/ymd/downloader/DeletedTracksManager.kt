package ru.ymd.downloader

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class DeletedTrackItem(
    val key: String,
    val title: String,
    val folder: String,
    val timestamp: Long,
)

/** Хранит чёрный список удалённых песен в Documents/MusicDownloader/deleted_tracks.json. */
object DeletedTracksManager {

    private const val FILE_NAME = "deleted_tracks.json"
    private const val PREF_URI_KEY = "deletedTracksFileUri"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioLock = Any()

    val items = mutableStateListOf<DeletedTrackItem>()

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        Thread {
            val loadedItems = readFromStorage(context.applicationContext)
            if (loadedItems.isNotEmpty()) {
                mainHandler.post {
                    if (items.isEmpty()) {
                        items.addAll(loadedItems)
                    }
                }
            }
        }.start()
    }

    /** Приводит «Исполнитель - Название» к единому виду для точного сравнения. */
    fun normalizeKey(raw: String): String {
        val noExt = raw.replace(Regex("\\.(flac|mp3|m4a|ogg|wav)$", RegexOption.IGNORE_CASE), "")
        return noExt
            .lowercase()
            .replace('_', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** Проверяет, был ли трек ранее удалён пользователем. */
    fun isDeleted(track: Track): Boolean {
        if (items.isEmpty()) return false
        val candidates = buildSet {
            val base = normalizeKey(track.baseName())
            if (base.isNotEmpty()) add(base)
            val a = track.artist.trim()
            val t = track.title.trim()
            if (a.isNotEmpty() && t.isNotEmpty()) {
                add(normalizeKey("$a - $t"))
            } else if (t.isNotEmpty()) {
                add(normalizeKey(t))
            }
        }
        return items.any { it.key in candidates }
    }

    /** Добавляет удалённую песню в чёрный список. */
    fun addDeleted(context: Context, displayTitle: String, folder: String) {
        val cleanTitle = displayTitle
            .replace(Regex("\\.(flac|mp3|m4a|ogg|wav)$", RegexOption.IGNORE_CASE), "")
            .trim()
        val key = normalizeKey(cleanTitle)
        if (key.isBlank()) return

        val entry = DeletedTrackItem(
            key = key,
            title = cleanTitle.ifEmpty { key },
            folder = folder,
            timestamp = System.currentTimeMillis(),
        )

        val appCtx = context.applicationContext
        mainHandler.post {
            items.removeAll { it.key == key }
            items.add(0, entry)
            val snapshot = items.toList()
            Thread { saveToStorage(appCtx, snapshot) }.start()
        }
    }

    /** Убирает песню из чёрного списка (чтобы её снова можно было скачать). */
    fun remove(context: Context, key: String) {
        val appCtx = context.applicationContext
        mainHandler.post {
            items.removeAll { it.key == key }
            val snapshot = items.toList()
            Thread { saveToStorage(appCtx, snapshot) }.start()
        }
    }

    private fun readFromStorage(context: Context): List<DeletedTrackItem> {
        return try {
            synchronized(ioLock) {
                val prefs = context.getSharedPreferences("ymd", Context.MODE_PRIVATE)
                val resolver = context.contentResolver

                val savedUriStr = prefs.getString(PREF_URI_KEY, "") ?: ""
                if (savedUriStr.isNotBlank()) {
                    try {
                        resolver.openInputStream(Uri.parse(savedUriStr))?.use { stream ->
                            return parseJson(stream.readBytes().toString(Charsets.UTF_8))
                        }
                    } catch (_: Exception) {
                        prefs.edit().remove(PREF_URI_KEY).apply()
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val existingUri = findMediaStoreUri(context)
                    if (existingUri != null) {
                        try {
                            resolver.openInputStream(existingUri)?.use { stream ->
                                prefs.edit().putString(PREF_URI_KEY, existingUri.toString()).apply()
                                return parseJson(stream.readBytes().toString(Charsets.UTF_8))
                            }
                        } catch (_: Exception) {}
                    }
                }

                val direct = directFile()
                if (direct.exists() && direct.canRead()) {
                    try {
                        return parseJson(direct.readText(Charsets.UTF_8))
                    } catch (_: Exception) {}
                }

                emptyList()
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveToStorage(context: Context, list: List<DeletedTrackItem>) {
        try {
            synchronized(ioLock) {
                val bytes = toJson(list).toByteArray(Charsets.UTF_8)
                val prefs = context.getSharedPreferences("ymd", Context.MODE_PRIVATE)
                val resolver = context.contentResolver

                val savedUriStr = prefs.getString(PREF_URI_KEY, "") ?: ""
                if (savedUriStr.isNotBlank()) {
                    try {
                        val out = resolver.openOutputStream(Uri.parse(savedUriStr), "wt")
                        if (out != null) {
                            out.use { it.write(bytes) }
                            return
                        }
                    } catch (_: Exception) {
                        prefs.edit().remove(PREF_URI_KEY).apply()
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val existingUri = findMediaStoreUri(context)
                    if (existingUri != null) {
                        try {
                            val out = resolver.openOutputStream(existingUri, "wt")
                            if (out != null) {
                                out.use { it.write(bytes) }
                                prefs.edit().putString(PREF_URI_KEY, existingUri.toString()).apply()
                                return
                            }
                        } catch (_: Exception) {}
                    }

                    val candidateDirs = listOf(
                        "${Environment.DIRECTORY_DOCUMENTS}/MusicDownloader",
                        "${Environment.DIRECTORY_DOWNLOADS}/MusicDownloader"
                    )
                    for (relDir in candidateDirs) {
                        if (insertMediaStoreFile(resolver, prefs, relDir, bytes)) {
                            return
                        }
                    }
                } else {
                    val file = directFile()
                    file.parentFile?.mkdirs()
                    file.writeBytes(bytes)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun insertMediaStoreFile(
        resolver: android.content.ContentResolver,
        prefs: android.content.SharedPreferences,
        relDir: String,
        bytes: ByteArray,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val filesUri = MediaStore.Files.getContentUri("external")
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val newUri = resolver.insert(filesUri, values) ?: return false
            try {
                resolver.openOutputStream(newUri)?.use { it.write(bytes) }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(newUri, values, null, null)
                prefs.edit().putString(PREF_URI_KEY, newUri.toString()).apply()
                true
            } catch (_: Throwable) {
                try { resolver.delete(newUri, null, null) } catch (_: Exception) {}
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun findMediaStoreUri(context: Context): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val filesUri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val selectionArgs = arrayOf(FILE_NAME, "%MusicDownloader%")
        return try {
            context.contentResolver.query(filesUri, projection, selection, selectionArgs, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                if (cursor.moveToFirst() && idIdx >= 0) {
                    ContentUris.withAppendedId(filesUri, cursor.getLong(idIdx))
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun directFile(): File {
        @Suppress("DEPRECATION")
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "MusicDownloader"
        )
        return File(dir, FILE_NAME)
    }

    private fun toJson(list: List<DeletedTrackItem>): String {
        val arr = JSONArray()
        for (item in list) {
            val obj = JSONObject()
            obj.put("key", item.key)
            obj.put("title", item.title)
            obj.put("folder", item.folder)
            obj.put("timestamp", item.timestamp)
            arr.put(obj)
        }
        return arr.toString(2)
    }

    private fun parseJson(raw: String): List<DeletedTrackItem> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<DeletedTrackItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val key = obj.optString("key").trim()
                if (key.isBlank()) continue
                out.add(
                    DeletedTrackItem(
                        key = key,
                        title = obj.optString("title", key),
                        folder = obj.optString("folder", ""),
                        timestamp = obj.optLong("timestamp", 0L),
                    )
                )
            }
        } catch (_: Exception) {}
        return out.sortedByDescending { it.timestamp }
    }
}
