package ru.ymd.downloader

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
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

data class HistoryItem(
    val url: String,
    val title: String,
    val isCollection: Boolean,
    val quality: String,
    val timestamp: Long,
    val summary: String,
)

/** Хранит историю скачанных ссылок и названий сборок в Documents/MusicDownloader/history.json. */
object HistoryManager {

    private const val FILE_NAME = "history.json"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioLock = Any()

    val items = mutableStateListOf<HistoryItem>()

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

    /** Добавляет новую запись или обновляет существующую и поднимает её наверх списка. */
    fun record(
        context: Context,
        url: String,
        title: String,
        isCollection: Boolean,
        quality: Quality,
        summary: String,
    ) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return
        val cleanTitle = title.trim().ifEmpty { cleanUrl }

        val newItem = HistoryItem(
            url = cleanUrl,
            title = cleanTitle,
            isCollection = isCollection,
            quality = quality.name,
            timestamp = System.currentTimeMillis(),
            summary = summary,
        )

        val appCtx = context.applicationContext
        mainHandler.post {
            items.removeAll { it.url.equals(cleanUrl, ignoreCase = true) }
            items.add(0, newItem)
            while (items.size > 500) {
                items.removeAt(items.lastIndex)
            }
            val snapshot = items.toList()
            Thread { saveToStorage(appCtx, snapshot) }.start()
        }
    }

    fun remove(context: Context, url: String) {
        val appCtx = context.applicationContext
        mainHandler.post {
            items.removeAll { it.url.equals(url, ignoreCase = true) }
            val snapshot = items.toList()
            Thread { saveToStorage(appCtx, snapshot) }.start()
        }
    }

    /** Подключает существующий файл history.json после переустановки приложения и объединяет записи. */
    fun importFromUri(context: Context, uri: Uri): Int {
        val appCtx = context.applicationContext
        try {
            appCtx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
            try {
                appCtx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
        }

        val imported = try {
            appCtx.contentResolver.openInputStream(uri)?.use { stream ->
                parseJson(stream.readBytes().toString(Charsets.UTF_8))
            }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }

        Settings(appCtx).historyFileUri = uri.toString()

        val mergedMap = LinkedHashMap<String, HistoryItem>()
        for (item in (items.toList() + imported).sortedByDescending { it.timestamp }) {
            val key = item.url.lowercase()
            if (!mergedMap.containsKey(key)) {
                mergedMap[key] = item
            }
        }
        val merged = mergedMap.values.take(500)

        mainHandler.post {
            items.clear()
            items.addAll(merged)
        }
        Thread { saveToStorage(appCtx, merged) }.start()
        return merged.size
    }

    private fun readFromStorage(context: Context): List<HistoryItem> {
        return try {
            synchronized(ioLock) {
                val settings = Settings(context)
                val resolver = context.contentResolver

                val savedUriStr = settings.historyFileUri
                if (savedUriStr.isNotBlank()) {
                    try {
                        resolver.openInputStream(Uri.parse(savedUriStr))?.use { stream ->
                            return parseJson(stream.readBytes().toString(Charsets.UTF_8))
                        }
                    } catch (_: Exception) {
                        settings.historyFileUri = ""
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val existingUri = findMediaStoreHistoryUri(context)
                    if (existingUri != null) {
                        try {
                            resolver.openInputStream(existingUri)?.use { stream ->
                                settings.historyFileUri = existingUri.toString()
                                return parseJson(stream.readBytes().toString(Charsets.UTF_8))
                            }
                        } catch (_: Exception) {}
                    }
                }

                val direct = directHistoryFile()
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

    private fun saveToStorage(context: Context, list: List<HistoryItem>) {
        try {
            synchronized(ioLock) {
                val bytes = toJson(list).toByteArray(Charsets.UTF_8)
                val settings = Settings(context)
                val resolver = context.contentResolver

                val savedUriStr = settings.historyFileUri
                if (savedUriStr.isNotBlank()) {
                    try {
                        val uri = Uri.parse(savedUriStr)
                        val out = resolver.openOutputStream(uri, "wt")
                        if (out != null) {
                            out.use { it.write(bytes) }
                            return
                        }
                    } catch (_: Exception) {
                        settings.historyFileUri = ""
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val existingUri = findMediaStoreHistoryUri(context)
                    if (existingUri != null) {
                        try {
                            val out = resolver.openOutputStream(existingUri, "wt")
                            if (out != null) {
                                out.use { it.write(bytes) }
                                settings.historyFileUri = existingUri.toString()
                                return
                            }
                        } catch (_: Exception) {}
                    }

                    // На Android 10+ MediaStore.Files разрешает .json в Documents/ и Download/
                    val candidateDirs = listOf(
                        "${Environment.DIRECTORY_DOCUMENTS}/MusicDownloader",
                        "${Environment.DIRECTORY_DOWNLOADS}/MusicDownloader"
                    )
                    for (relDir in candidateDirs) {
                        if (insertMediaStoreHistory(resolver, settings, relDir, bytes)) {
                            return
                        }
                    }
                } else {
                    val file = directHistoryFile()
                    file.parentFile?.mkdirs()
                    file.writeBytes(bytes)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun insertMediaStoreHistory(
        resolver: android.content.ContentResolver,
        settings: Settings,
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
                settings.historyFileUri = newUri.toString()
                true
            } catch (_: Throwable) {
                try { resolver.delete(newUri, null, null) } catch (_: Exception) {}
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun findMediaStoreHistoryUri(context: Context): Uri? {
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

    private fun directHistoryFile(): File {
        @Suppress("DEPRECATION")
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "MusicDownloader"
        )
        return File(dir, FILE_NAME)
    }

    private fun toJson(list: List<HistoryItem>): String {
        val arr = JSONArray()
        for (item in list) {
            val obj = JSONObject()
            obj.put("url", item.url)
            obj.put("title", item.title)
            obj.put("isCollection", item.isCollection)
            obj.put("quality", item.quality)
            obj.put("timestamp", item.timestamp)
            obj.put("summary", item.summary)
            arr.put(obj)
        }
        return arr.toString(2)
    }

    private fun parseJson(raw: String): List<HistoryItem> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<HistoryItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (url.isBlank()) continue
                out.add(
                    HistoryItem(
                        url = url,
                        title = obj.optString("title", url),
                        isCollection = obj.optBoolean("isCollection", true),
                        quality = obj.optString("quality", Quality.AUTO.name),
                        timestamp = obj.optLong("timestamp", 0L),
                        summary = obj.optString("summary", ""),
                    )
                )
            }
        } catch (_: Exception) {}
        return out.sortedByDescending { it.timestamp }
    }
}
