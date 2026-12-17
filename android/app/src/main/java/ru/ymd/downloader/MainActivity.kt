package ru.ymd.downloader

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings as AndroidSettings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val Bg = Color(0xFF0D0D1A)
private val Bg2 = Color(0xFF1A1A2E)
private val Yellow = Color(0xFFFFDB4D)
private val RedBtn = Color(0xFFD9534F)
private val GreenBtn = Color(0xFF28A745)
private val TextGrey = Color(0xFF9A9AAE)

class MainActivity : ComponentActivity() {

    private lateinit var settings: Settings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        HistoryManager.ensureLoaded(this)
        DeletedTracksManager.ensureLoaded(this)
        AudioPlayerManager.initSystemHooks(this)

        val shared = if (intent?.action == Intent.ACTION_SEND)
            intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty() else ""

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Yellow, background = Bg)) {
                MainRoot(shared)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (AudioPlayerManager.isPlayerScreenOpen || AudioPlayerManager.isPlaying) {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> {
                    AudioPlayerManager.togglePlayPause(this)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    if (!AudioPlayerManager.isPlaying) AudioPlayerManager.togglePlayPause(this)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    AudioPlayerManager.pause()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    AudioPlayerManager.next(this)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    AudioPlayerManager.prev(this)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.READ_MEDIA_AUDIO)
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list.toTypedArray()
    }

    private fun hasAudioPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun openAllFilesPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(
                    AndroidSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(AndroidSettings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: Exception) {}
            }
        }
    }

    @Composable
    private fun MainRoot(sharedUrl: String) {
        val context = LocalContext.current
        var playerTab by remember { mutableStateOf(false) }

        val systemDeleteLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { res ->
            AudioPlayerManager.onSystemDeleteResult(context, res.resultCode == Activity.RESULT_OK)
        }

        val sender = AudioPlayerManager.pendingSystemDeleteSender
        LaunchedEffect(sender) {
            if (sender != null) {
                try {
                    systemDeleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                } catch (_: Exception) {
                    AudioPlayerManager.onSystemDeleteResult(context, false)
                }
            }
        }

        LaunchedEffect(playerTab) {
            AudioPlayerManager.isPlayerScreenOpen = playerTab
            if (playerTab) {
                AudioPlayerManager.refreshLibrary(context, keepCurrentTrack = true)
                if (settings.voiceControlEnabled && VoiceControlManager.hasMicPermission(context)) {
                    VoiceControlManager.setEnabled(context, true)
                }
            } else {
                VoiceControlManager.onHostPause()
            }
        }

        if (playerTab) {
            PlayerScreen(onBackToDownloader = { playerTab = false })
        } else {
            DownloaderScreen(
                sharedUrl = sharedUrl,
                onOpenPlayer = { playerTab = true }
            )
        }
    }

    /** Широкая полоса перемотки под палец для удобного попадания в дороге. */
    @Composable
    private fun ThickCarSeekBar(
        positionMs: Long,
        durationMs: Long,
        enabled: Boolean,
        onSeek: (Long) -> Unit
    ) {
        var isDragging by remember { mutableStateOf(false) }
        var dragFraction by remember { mutableFloatStateOf(0f) }

        val safeDuration by rememberUpdatedState(durationMs.coerceAtLeast(1L))
        val currentOnSeek by rememberUpdatedState(onSeek)
        val currentEnabled by rememberUpdatedState(enabled)

        val liveFraction = (positionMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
        val displayFraction = if (isDragging) dragFraction else liveFraction
        val shownMs = if (isDragging) (dragFraction * safeDuration).toLong() else positionMs

        Column(modifier = Modifier.fillMaxWidth()) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .pointerInput(Unit) {
                        detectTapGestures { offset ->
                            if (!currentEnabled) return@detectTapGestures
                            val widthPx = size.width.toFloat().coerceAtLeast(1f)
                            val frac = (offset.x / widthPx).coerceIn(0f, 1f)
                            currentOnSeek((frac * safeDuration).toLong())
                        }
                    }
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                if (!currentEnabled) return@detectHorizontalDragGestures
                                val widthPx = size.width.toFloat().coerceAtLeast(1f)
                                isDragging = true
                                dragFraction = (offset.x / widthPx).coerceIn(0f, 1f)
                            },
                            onHorizontalDrag = { change, _ ->
                                if (!currentEnabled) return@detectHorizontalDragGestures
                                change.consume()
                                val widthPx = size.width.toFloat().coerceAtLeast(1f)
                                dragFraction = (change.position.x / widthPx).coerceIn(0f, 1f)
                            },
                            onDragEnd = {
                                if (currentEnabled && isDragging) {
                                    currentOnSeek((dragFraction * safeDuration).toLong())
                                }
                                isDragging = false
                            },
                            onDragCancel = {
                                isDragging = false
                            }
                        )
                    },
                contentAlignment = Alignment.CenterStart
            ) {
                val trackHeight = 22.dp
                val thumbWidth = 8.dp
                val maxTravelPx = (constraints.maxWidth - with(androidx.compose.ui.platform.LocalDensity.current) { thumbWidth.toPx() })
                    .coerceAtLeast(0f)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(trackHeight)
                        .clip(RoundedCornerShape(11.dp))
                        .background(Color.White.copy(alpha = 0.22f))
                        .border(1.dp, Color.White.copy(alpha = 0.28f), RoundedCornerShape(11.dp))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(displayFraction)
                            .fillMaxHeight()
                            .background(if (enabled) Yellow else Color.White.copy(alpha = 0.35f))
                    )
                }

                if (enabled) {
                    Box(
                        modifier = Modifier
                            .offset { IntOffset((displayFraction * maxTravelPx).roundToInt(), 0) }
                            .width(thumbWidth)
                            .height(32.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.White)
                            .border(1.dp, Bg, RoundedCornerShape(4.dp))
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    formatTime(shownMs),
                    color = if (isDragging) Yellow else Color.White.copy(alpha = 0.8f),
                    fontSize = 12.sp,
                    fontWeight = if (isDragging) FontWeight.Bold else FontWeight.Normal
                )
                Text(
                    formatTime(durationMs),
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 12.sp
                )
            }
        }
    }

    @Composable
    private fun PlayerScreen(onBackToDownloader: () -> Unit) {
        val context = LocalContext.current
        val track = AudioPlayerManager.currentTrack()
        val isPlaying = AudioPlayerManager.isPlaying
        val positionMs = AudioPlayerManager.positionMs
        val durationMs = AudioPlayerManager.durationMs
        val cover = AudioPlayerManager.coverBitmap
        val ambient = AudioPlayerManager.ambientColor
        val pendingDel = AudioPlayerManager.pendingDeleteTrack
        val delSec = AudioPlayerManager.deleteCountdownSec
        val deletedList = DeletedTracksManager.items
        val voiceEnabled = VoiceControlManager.isEnabled
        val voiceListening = VoiceControlManager.isListening
        val voiceHeard = VoiceControlManager.lastHeardText
        val voiceErr = VoiceControlManager.voiceError
        val activeEq = EqualizerManager.currentPreset
        val eqNote = EqualizerManager.statusNote

        var hasAllFiles by remember { mutableStateOf(AudioPlayerManager.hasAllFilesPermission()) }
        var showFolderPicker by remember { mutableStateOf(false) }
        var showDeletedList by remember { mutableStateOf(false) }
        var showEqPanel by remember { mutableStateOf(false) }
        var deletedSearch by remember { mutableStateOf("") }

        val micPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                settings.voiceControlEnabled = true
                VoiceControlManager.setEnabled(context, true)
            } else {
                settings.voiceControlEnabled = false
                VoiceControlManager.voiceError = "Доступ к микрофону запрещён"
            }
        }

        DisposableEffect(voiceEnabled) {
            val activity = context as? Activity
            if (voiceEnabled) {
                activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            onDispose {
                activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        DisposableEffect(context) {
            val activity = context as? ComponentActivity
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    hasAllFiles = AudioPlayerManager.hasAllFilesPermission()
                    if (AudioPlayerManager.isPlayerScreenOpen) {
                        VoiceControlManager.onHostResume(context)
                    }
                } else if (event == Lifecycle.Event.ON_PAUSE) {
                    VoiceControlManager.onHostPause()
                }
            }
            activity?.lifecycle?.addObserver(observer)
            onDispose {
                activity?.lifecycle?.removeObserver(observer)
            }
        }

        val bgBrush = Brush.verticalGradient(
            colors = listOf(ambient, Color(0xFF111122), Bg)
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(bgBrush)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // ── ВЕРХНИЙ БЛОК: Навигация, Голос, Эквалайзер, ЧС и КРУПНАЯ кнопка удаления ──
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Surface(
                        onClick = onBackToDownloader,
                        shape = RoundedCornerShape(10.dp),
                        color = Color.White.copy(alpha = 0.10f)
                    ) {
                        Text(
                            "⬇ Загрузчик",
                            color = Yellow,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                        )
                    }

                    Surface(
                        onClick = {
                            if (voiceEnabled) {
                                settings.voiceControlEnabled = false
                                VoiceControlManager.setEnabled(context, false)
                            } else {
                                if (VoiceControlManager.hasMicPermission(context)) {
                                    settings.voiceControlEnabled = true
                                    VoiceControlManager.setEnabled(context, true)
                                } else {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        color = if (voiceEnabled) GreenBtn else Color.White.copy(alpha = 0.12f)
                    ) {
                        Text(
                            text = when {
                                voiceEnabled && voiceListening -> "🎙 Голос: ВКЛ"
                                voiceEnabled -> "🎙 Голос: ожидание…"
                                else -> "🎙 Голос: ВЫКЛ"
                            },
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                        )
                    }

                    Surface(
                        onClick = { showEqPanel = !showEqPanel },
                        shape = RoundedCornerShape(10.dp),
                        color = if (showEqPanel || activeEq != EqPreset.FLAT) Yellow else Color.White.copy(alpha = 0.12f)
                    ) {
                        Text(
                            text = "🎛 EQ",
                            color = if (showEqPanel || activeEq != EqPreset.FLAT) Bg else Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                        )
                    }

                    Surface(
                        onClick = { showDeletedList = !showDeletedList },
                        shape = RoundedCornerShape(8.dp),
                        color = if (showDeletedList) Yellow else Color.White.copy(alpha = 0.08f)
                    ) {
                        Text(
                            "ЧС (${deletedList.size})",
                            color = if (showDeletedList) Bg else TextGrey,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp)
                        )
                    }
                }

                if (showEqPanel) {
                    Spacer(Modifier.height(6.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF141426))
                            .padding(8.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            EqPreset.entries.forEach { preset ->
                                val selected = preset == activeEq
                                Surface(
                                    onClick = { EqualizerManager.selectPreset(context, preset) },
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (selected) Yellow else Bg2
                                ) {
                                    Text(
                                        text = preset.title,
                                        color = if (selected) Bg else Color.White,
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }
                        if (eqNote.isNotEmpty()) {
                            Spacer(Modifier.height(5.dp))
                            Text(
                                text = eqNote,
                                color = Color.White.copy(alpha = 0.78f),
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                if (voiceEnabled || voiceErr.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    val statusLine = when {
                        voiceErr.isNotEmpty() -> "⚠ $voiceErr"
                        voiceHeard.isNotEmpty() -> "🗣 $voiceHeard"
                        else -> "🎙 «дальше», «пролистай», «пауза», «продолжи», «удали», «отмена»"
                    }
                    Text(
                        text = statusLine,
                        color = if (voiceErr.isNotEmpty()) Color(0xFFFF8A80) else Color(0xFF98F5B1),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (!hasAllFiles) {
                    Spacer(Modifier.height(6.dp))
                    Button(
                        onClick = { openAllFilesPermissionSettings() },
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.fillMaxWidth().height(34.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2B2B44))
                    ) {
                        Text(
                            "🔓 Разрешить удаление без запросов Android (1 раз)",
                            color = Yellow,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Spacer(Modifier.height(6.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black.copy(alpha = 0.30f))
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        onClick = { AudioPlayerManager.prevFolder(context) },
                        shape = RoundedCornerShape(8.dp),
                        color = Color.White.copy(alpha = 0.12f)
                    ) {
                        Text(
                            "◀",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { showFolderPicker = !showFolderPicker }
                            .padding(horizontal = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            "📁 ${AudioPlayerManager.selectedFolder}",
                            color = Yellow,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val countInfo = if (AudioPlayerManager.currentPlaylist.isNotEmpty()) {
                            "Трек ${AudioPlayerManager.currentIndex + 1} из ${AudioPlayerManager.currentPlaylist.size} · нажми для списка папок"
                        } else {
                            "Папка пуста"
                        }
                        Text(
                            countInfo,
                            color = Color.White.copy(alpha = 0.65f),
                            fontSize = 10.sp,
                            maxLines = 1
                        )
                    }

                    Surface(
                        onClick = { AudioPlayerManager.nextFolder(context) },
                        shape = RoundedCornerShape(8.dp),
                        color = Color.White.copy(alpha = 0.12f)
                    ) {
                        Text(
                            "▶",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }

                if (showFolderPicker) {
                    Spacer(Modifier.height(6.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 175.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF141426))
                            .padding(6.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        AudioPlayerManager.folders.forEach { folderName ->
                            val isSelected = folderName == AudioPlayerManager.selectedFolder
                            val countInFolder = if (folderName == AudioPlayerManager.ALL_FOLDERS) {
                                AudioPlayerManager.allTracks.size
                            } else {
                                AudioPlayerManager.allTracks.count { it.folderName == folderName }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSelected) Yellow else Color.Transparent)
                                    .clickable {
                                        AudioPlayerManager.selectFolder(context, folderName)
                                        showFolderPicker = false
                                    }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    folderName,
                                    color = if (isSelected) Bg else Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    "$countInFolder",
                                    color = if (isSelected) Bg else TextGrey,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }

                if (showDeletedList) {
                    Spacer(Modifier.height(6.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 210.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF141426))
                            .padding(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Удалённые песни (не скачиваются повторно)",
                                color = Yellow,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                            TextButton(
                                onClick = { showDeletedList = false },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                            ) {
                                Text("Закрыть", color = TextGrey, fontSize = 11.sp)
                            }
                        }

                        if (deletedList.size > 4) {
                            OutlinedTextField(
                                value = deletedSearch,
                                onValueChange = { deletedSearch = it },
                                placeholder = { Text("Поиск…", color = TextGrey, fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                colors = fieldColors()
                            )
                            Spacer(Modifier.height(4.dp))
                        }

                        val filteredDel = if (deletedSearch.isBlank()) {
                            deletedList
                        } else {
                            val q = deletedSearch.trim().lowercase()
                            deletedList.filter { it.title.lowercase().contains(q) }
                        }

                        if (filteredDel.isEmpty()) {
                            Text(
                                "Список удалённых песен пуст",
                                color = TextGrey,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        } else {
                            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                                filteredDel.forEach { delItem ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 2.dp)
                                            .background(Bg2, RoundedCornerShape(6.dp))
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                delItem.title,
                                                color = Color.White,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (delItem.folder.isNotEmpty()) {
                                                Text(
                                                    "Папка: ${delItem.folder}",
                                                    color = TextGrey,
                                                    fontSize = 9.sp
                                                )
                                            }
                                        }
                                        TextButton(
                                            onClick = { DeletedTracksManager.remove(context, delItem.key) },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                        ) {
                                            Text("✕", color = Color(0xFFFF7A7A), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                val isCountingDelete = pendingDel != null
                Button(
                    onClick = { AudioPlayerManager.onDeleteButtonClicked(context) },
                    enabled = track != null || isCountingDelete,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isCountingDelete) Yellow else RedBtn,
                        disabledContainerColor = Color.White.copy(alpha = 0.08f)
                    )
                ) {
                    if (isCountingDelete && pendingDel != null) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "ОТМЕНИТЬ УДАЛЕНИЕ ($delSec с)",
                                color = Bg,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                            Text(
                                text = pendingDel.title,
                                color = Bg.copy(alpha = 0.8f),
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    } else {
                        Text(
                            text = "🗑  УДАЛИТЬ ПЕСНЮ С ТЕЛЕФОНА",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }
            }

            // ── ЦЕНТРАЛЬНЫЙ БЛОК: Превьюшка + Название + Широкая полоса перемотки ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(170.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(22.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    if (cover != null) {
                        Image(
                            bitmap = cover,
                            contentDescription = "Обложка трека",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Text(
                            "♫",
                            color = Yellow.copy(alpha = 0.75f),
                            fontSize = 58.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                if (track != null) {
                    Text(
                        text = track.title,
                        color = Color.White,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = track.artist.ifBlank { "Неизвестный исполнитель" },
                        color = Color.White.copy(alpha = 0.75f),
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    Text(
                        text = "В папке MusicDownloader пока нет песен",
                        color = TextGrey,
                        fontSize = 15.sp,
                        textAlign = TextAlign.Center
                    )
                }

                if (AudioPlayerManager.playerNotice.isNotEmpty()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = AudioPlayerManager.playerNotice,
                        color = Yellow,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.height(4.dp))

                ThickCarSeekBar(
                    positionMs = positionMs,
                    durationMs = durationMs,
                    enabled = track != null,
                    onSeek = { targetMs -> AudioPlayerManager.seekTo(targetMs) }
                )
            }

            // ── НИЖНИЙ БЛОК: Кнопка быстрой промотки + огромные кнопки управления ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val nextStep = AudioPlayerManager.nextSmartSeekStepSec()
                Button(
                    onClick = { AudioPlayerManager.smartForwardSeek(context) },
                    enabled = track != null,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White.copy(alpha = 0.14f)
                    )
                ) {
                    Text(
                        text = "⏩  ПРОЛИСТАТЬ (+${nextStep} сек к припеву)",
                        color = Yellow,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { AudioPlayerManager.prev(context) },
                        enabled = track != null,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(80.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White.copy(alpha = 0.14f)
                        )
                    ) {
                        Text("⏮", color = Color.White, fontSize = 28.sp)
                    }

                    Button(
                        onClick = { AudioPlayerManager.togglePlayPause(context) },
                        enabled = track != null,
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .weight(1.35f)
                            .height(80.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Yellow
                        )
                    ) {
                        Text(
                            if (isPlaying) "⏸" else "▶",
                            color = Bg,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Button(
                        onClick = { AudioPlayerManager.next(context) },
                        enabled = track != null,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(80.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White.copy(alpha = 0.14f)
                        )
                    ) {
                        Text("⏭", color = Color.White, fontSize = 28.sp)
                    }
                }
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", min, sec)
    }

    @Composable
    private fun DownloaderScreen(sharedUrl: String, onOpenPlayer: () -> Unit) {
        val context = LocalContext.current
        val clipboard = LocalClipboardManager.current

        var token by remember { mutableStateOf(settings.token) }
        var url by remember { mutableStateOf(extractUrl(sharedUrl)) }
        var quality by remember { mutableStateOf(settings.quality) }
        var nativeFlac by remember { mutableStateOf(settings.nativeFlac) }
        var lyrics by remember { mutableStateOf(settings.lyrics) }

        var fastSkip by remember { mutableStateOf(settings.fastSkip) }
        var wifiOnly by remember { mutableStateOf(settings.wifiOnly) }
        var createM3u by remember { mutableStateOf(settings.createM3u) }
        var vibrateOnFinish by remember { mutableStateOf(settings.vibrateOnFinish) }

        var onlyErrorsLog by remember { mutableStateOf(false) }
        var showHistory by remember { mutableStateOf(false) }
        var historySearch by remember { mutableStateOf("") }

        var freeSpaceMb by remember { mutableStateOf(Downloader.getFreeMusicSpaceMb()) }
        var update by remember { mutableStateOf<UpdateChecker.Update?>(null) }
        var audioGranted by remember { mutableStateOf(hasAudioPermission()) }

        val busy = DownloadState.busy
        val paused = DownloadState.paused
        val status = DownloadState.status
        val progress = DownloadState.progress
        val log = DownloadState.log
        val failedTracks = DownloadState.failedTracks
        val linkQueue = DownloadState.linkQueue
        val historyItems = HistoryManager.items

        val permissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) {
            audioGranted = hasAudioPermission()
        }

        val importHistoryLauncher = rememberLauncherForActivityResult(
            object : ActivityResultContracts.OpenDocument() {
                override fun createIntent(context: android.content.Context, input: Array<String>): Intent {
                    val intent = super.createIntent(context, input)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val initialUri = Uri.parse(
                            "content://com.android.externalstorage.documents/document/primary%3ADocuments%2FMusicDownloader"
                        )
                        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
                    }
                    return intent
                }
            }
        ) { uri ->
            if (uri != null) {
                lifecycleScope.launch {
                    val count = withContext(Dispatchers.IO) {
                        HistoryManager.importFromUri(context, uri)
                    }
                    DownloadState.updateStatus("История загружена: $count записей")
                }
            }
        }

        LaunchedEffect(Unit) {
            if (!audioGranted) {
                permissionLauncher.launch(requiredPermissions())
            }
            update = withContext(Dispatchers.IO) { UpdateChecker.check(BuildConfig.VERSION_NAME) }
        }

        LaunchedEffect(busy) {
            if (!busy) {
                freeSpaceMb = withContext(Dispatchers.IO) { Downloader.getFreeMusicSpaceMb() }
            }
        }

        fun startQueueService() {
            if (!hasAudioPermission()) {
                permissionLauncher.launch(requiredPermissions())
            }
            DownloadState.startQueueSession()
            val intent = Intent(context, DownloadService::class.java).apply {
                action = DownloadService.ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startRetryService() {
            if (!hasAudioPermission()) {
                permissionLauncher.launch(requiredPermissions())
            }
            DownloadState.startRetrySession(failedTracks.toList())
            val intent = Intent(context, DownloadService::class.java).apply {
                action = DownloadService.ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun addCurrentUrlToQueue(): Boolean {
            val clean = extractUrl(url).ifBlank { url.trim() }
            if (clean.isBlank()) {
                DownloadState.updateStatus("Вставьте ссылку")
                return false
            }
            if (!YandexMusic.isYandexUrl(clean)) {
                DownloadState.updateStatus("Это не ссылка на Яндекс.Музыку")
                return false
            }
            val knownTitle = historyItems.firstOrNull { it.url.equals(clean, ignoreCase = true) }?.title
            val label = knownTitle ?: describeLinkFallback(clean)
            val added = DownloadState.enqueueLink(clean, label)
            url = ""
            if (added) {
                DownloadState.updateStatus("Добавлено в очередь (${linkQueue.size}): $label")
            } else {
                DownloadState.updateStatus("Эта ссылка уже есть в очереди")
            }
            return true
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Bg)
                .padding(16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Music Downloader", color = Yellow, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("Яндекс.Музыка · FLAC / MP3", color = TextGrey, fontSize = 11.sp)
                }
                Button(
                    onClick = onOpenPlayer,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Yellow)
                ) {
                    Text(
                        if (AudioPlayerManager.isPlaying) "🎧 Плеер ▶" else "🎧 Плеер",
                        color = Bg,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }
            }

            if (!audioGranted) {
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { permissionLauncher.launch(requiredPermissions()) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = RedBtn)
                ) {
                    Text(
                        "Разрешить доступ к аудио (поиск по всем папкам)",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            if (freeSpaceMb in 0..500) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Мало свободной памяти: осталось $freeSpaceMb МБ",
                    color = RedBtn,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            update?.let { u ->
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.url))) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Yellow)
                ) { Text("Вышла версия ${u.version} — скачать", color = Bg, fontWeight = FontWeight.Bold) }
            }

            Spacer(Modifier.height(18.dp))

            Text("Токен Яндекс.Музыки", color = Color.White, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                placeholder = { Text("Вставьте токен или адрес после входа", color = TextGrey) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = fieldColors(),
            )
            Spacer(Modifier.height(8.dp))
            Row {
                Button(
                    onClick = {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(YandexMusic.OAUTH_URL)))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Bg2)
                ) { Text("Получить токен", color = Color.White) }

                Spacer(Modifier.width(8.dp))

                Button(
                    onClick = {
                        val clean = Settings.extractToken(token)
                        token = clean
                        settings.token = clean
                        DownloadState.updateStatus(
                            if (clean.isBlank()) "Токен очищен"
                            else "Токен сохранён (${clean.length} символов)"
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Yellow)
                ) { Text("Сохранить", color = Bg, fontWeight = FontWeight.Bold) }
            }

            Spacer(Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "Ссылка на трек, альбом, плейлист или подкаст",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                FilterChip(
                    selected = showHistory,
                    onClick = { showHistory = !showHistory },
                    label = {
                        Text(
                            "История (${historyItems.size})",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = Bg2,
                        labelColor = Yellow,
                        selectedContainerColor = Yellow,
                        selectedLabelColor = Bg,
                    )
                )
            }
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                placeholder = { Text("https://music.yandex.ru/...", color = TextGrey) },
                singleLine = true,
                trailingIcon = if (url.isNotEmpty()) {
                    {
                        TextButton(onClick = { url = "" }) {
                            Text("✕", color = TextGrey, fontSize = 14.sp)
                        }
                    }
                } else null,
                modifier = Modifier.fillMaxWidth(),
                colors = fieldColors(),
            )

            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = {
                        val clipRaw = clipboard.getText()?.text.orEmpty()
                        val extracted = extractUrl(clipRaw).ifBlank { clipRaw.trim() }
                        if (extracted.isNotBlank()) {
                            url = extracted
                            DownloadState.updateStatus("Новая ссылка вставлена из буфера")
                        } else {
                            DownloadState.updateStatus("Буфер обмена пуст")
                        }
                    },
                    modifier = Modifier.weight(1f).height(42.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Bg2)
                ) {
                    Text("Вставить из буфера", color = Color.White, fontSize = 13.sp)
                }

                Spacer(Modifier.width(8.dp))

                Button(
                    onClick = { addCurrentUrlToQueue() },
                    modifier = Modifier.height(42.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Bg2)
                ) {
                    Text("+ В очередь", color = Yellow, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }

            if (linkQueue.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF11111D))
                        .padding(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "Очередь на скачивание (${linkQueue.size})",
                            color = Yellow,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                        TextButton(
                            onClick = { DownloadState.clearLinkQueue() },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text("Очистить", color = TextGrey, fontSize = 11.sp)
                        }
                    }

                    linkQueue.forEachIndexed { idx, item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp)
                                .background(Bg2)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "${idx + 1}. ${item.label}",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    item.url,
                                    color = TextGrey,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1
                                )
                            }
                            TextButton(
                                onClick = { DownloadState.removeQueuedLink(item.url) },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text("✕", color = Color(0xFFFF7A7A), fontSize = 13.sp)
                            }
                        }
                    }
                }
            }

            if (showHistory) {
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF11111D))
                        .padding(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "История сборок",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                        TextButton(
                            onClick = { importHistoryLauncher.launch(arrayOf("*/*")) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Загрузить history.json", color = Yellow, fontSize = 11.sp)
                        }
                    }

                    if (historyItems.size > 4) {
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = historySearch,
                            onValueChange = { historySearch = it },
                            placeholder = { Text("Поиск по названию или ссылке…", color = TextGrey, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            colors = fieldColors(),
                        )
                    }

                    Spacer(Modifier.height(6.dp))
                    val filteredHistory = if (historySearch.isBlank()) {
                        historyItems
                    } else {
                        val q = historySearch.trim().lowercase()
                        historyItems.filter {
                            it.title.lowercase().contains(q) || it.url.lowercase().contains(q)
                        }
                    }

                    if (filteredHistory.isEmpty()) {
                        Text(
                            "История пока пуста. Файл сохраняется в Documents/MusicDownloader/history.json — после переустановки нажмите «Загрузить history.json» выше.",
                            color = TextGrey,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                    } else {
                        val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            filteredHistory.forEach { item ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                        .background(Bg2)
                                        .padding(10.dp)
                                ) {
                                    Text(
                                        item.title,
                                        color = Color.White,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp
                                    )
                                    val dateStr = if (item.timestamp > 0) dateFmt.format(Date(item.timestamp)) else ""
                                    val meta = listOfNotNull(
                                        dateStr.takeIf { it.isNotEmpty() },
                                        item.summary.takeIf { it.isNotEmpty() }
                                    ).joinToString(" · ")
                                    if (meta.isNotEmpty()) {
                                        Text(
                                            meta,
                                            color = TextGrey,
                                            fontSize = 11.sp,
                                            modifier = Modifier.padding(top = 2.dp)
                                        )
                                    }
                                    Text(
                                        item.url,
                                        color = Color(0xFF9ECBFF),
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        modifier = Modifier.padding(top = 3.dp)
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Button(
                                            onClick = {
                                                url = item.url
                                                showHistory = false
                                                DownloadState.updateStatus("Выбрано: ${item.title}")
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = Yellow)
                                        ) {
                                            Text("Вставить", color = Bg, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                                        }
                                        Button(
                                            onClick = {
                                                val added = DownloadState.enqueueLink(item.url, item.title)
                                                DownloadState.updateStatus(
                                                    if (added) "Добавлено в очередь (${linkQueue.size}): ${item.title}"
                                                    else "Уже в очереди: ${item.title}"
                                                )
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = Bg)
                                        ) {
                                            Text("+ В очередь", color = Yellow, fontSize = 11.sp)
                                        }
                                        Button(
                                            onClick = {
                                                clipboard.setText(AnnotatedString(item.url))
                                                DownloadState.updateStatus("Ссылка скопирована")
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = Bg)
                                        ) {
                                            Text("Копия", color = Color.White, fontSize = 11.sp)
                                        }
                                        TextButton(
                                            onClick = { HistoryManager.remove(context, item.url) },
                                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text("✕", color = Color(0xFFFF7A7A), fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            Text("Качество", color = Color.White, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Row {
                QualityChip("Авто", quality == Quality.AUTO) {
                    quality = Quality.AUTO; settings.quality = quality
                }
                Spacer(Modifier.width(8.dp))
                QualityChip("FLAC", quality == Quality.FLAC) {
                    quality = Quality.FLAC; settings.quality = quality
                }
                Spacer(Modifier.width(8.dp))
                QualityChip("MP3 320", quality == Quality.MP3_320) {
                    quality = Quality.MP3_320; settings.quality = quality
                }
            }

            Spacer(Modifier.height(14.dp))

            if (!busy) {
                val hasInputUrl = url.trim().isNotBlank()
                val totalToRun = linkQueue.size + if (hasInputUrl) 1 else 0
                val mainBtnLabel = when {
                    linkQueue.isNotEmpty() -> "Скачать очередь ($totalToRun)"
                    else -> "Скачать"
                }

                Button(
                    onClick = {
                        if (token.isBlank()) {
                            DownloadState.updateStatus("Сначала сохраните токен")
                            return@Button
                        }
                        if (hasInputUrl) {
                            if (!addCurrentUrlToQueue()) return@Button
                        }
                        if (linkQueue.isEmpty()) {
                            DownloadState.updateStatus("Вставьте ссылку или добавьте в очередь")
                            return@Button
                        }
                        startQueueService()
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Yellow)
                ) {
                    Text(mainBtnLabel, color = Bg, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }

                if (failedTracks.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            if (token.isBlank()) {
                                DownloadState.updateStatus("Сначала сохраните токен")
                                return@Button
                            }
                            startRetryService()
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Bg2)
                    ) {
                        Text(
                            "Докачать с ошибками (${failedTracks.size})",
                            color = Yellow,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    }
                }
            } else {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            val nextPaused = !DownloadState.isPausedFlag
                            DownloadState.setPausedState(nextPaused)
                            startService(
                                Intent(context, DownloadService::class.java).apply {
                                    action = DownloadService.ACTION_UPDATE_NOTIF
                                }
                            )
                        },
                        modifier = Modifier.weight(1f).height(52.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Yellow)
                    ) {
                        Text(
                            if (paused) "Продолжить" else "Пауза",
                            color = Bg,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    }

                    Spacer(Modifier.width(10.dp))

                    Button(
                        onClick = {
                            DownloadState.isCancelledFlag = true
                            DownloadState.setPausedState(false)
                            DownloadState.updateStatus("Останавливаю…")
                            startService(
                                Intent(context, DownloadService::class.java).apply {
                                    action = DownloadService.ACTION_UPDATE_NOTIF
                                }
                            )
                        },
                        modifier = Modifier.height(52.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = RedBtn)
                    ) {
                        Text("Стоп", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            if (busy || progress > 0f) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                    color = Yellow,
                    trackColor = Bg2,
                )
                Spacer(Modifier.height(8.dp))
            }
            Text(status, color = TextGrey, fontSize = 13.sp)

            Spacer(Modifier.height(14.dp))

            CheckRow("Переупаковывать FLAC в настоящий .flac", nativeFlac) {
                nativeFlac = it; settings.nativeFlac = it
            }
            CheckRow("Сохранять текст песни", lyrics) {
                lyrics = it; settings.lyrics = it
            }
            CheckRow("Быстрый пропуск уже скачанных (по всем папкам)", fastSkip) {
                fastSkip = it; settings.fastSkip = it
            }
            CheckRow("Только по Wi-Fi (автопауза при обрыве)", wifiOnly) {
                wifiOnly = it; settings.wifiOnly = it
            }
            CheckRow("Создавать файл плейлиста .m3u", createM3u) {
                createM3u = it; settings.createM3u = it
            }
            CheckRow("Вибросигнал по завершении", vibrateOnFinish) {
                vibrateOnFinish = it; settings.vibrateOnFinish = it
            }

            if (log.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Журнал", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Row {
                        FilterChip(
                            selected = !onlyErrorsLog,
                            onClick = { onlyErrorsLog = false },
                            label = { Text("Все (${log.size})", fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = Bg2,
                                labelColor = Color.White,
                                selectedContainerColor = Yellow,
                                selectedLabelColor = Bg
                            )
                        )
                        Spacer(Modifier.width(6.dp))
                        val errCount = log.count { it.isError }
                        FilterChip(
                            selected = onlyErrorsLog,
                            onClick = { onlyErrorsLog = true },
                            label = { Text("Ошибки ($errCount)", fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = Bg2,
                                labelColor = Color.White,
                                selectedContainerColor = RedBtn,
                                selectedLabelColor = Color.White
                            )
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                val visibleLog = if (onlyErrorsLog) log.filter { it.isError } else log
                SelectionContainer {
                    Column(
                        Modifier.fillMaxWidth()
                            .background(Color(0xFF11111D))
                            .padding(10.dp)
                    ) {
                        visibleLog.forEach { entry ->
                            Text(
                                entry.text,
                                color = if (entry.isError) Color(0xFFFF7A7A) else Color(0xFFBBBBCC),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
            val freeText = if (freeSpaceMb >= 0) " · Свободно: ${freeSpaceMb / 1024} ГБ (${freeSpaceMb} МБ)" else ""
            Text(
                "Плейлисты сохраняются в отдельные папки внутри Музыка/MusicDownloader$freeText",
                color = TextGrey,
                fontSize = 11.sp
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/vladimir120307-droid/yandex-music-downloader")))
            }) { Text("Версия ${BuildConfig.VERSION_NAME} · ⭐ GitHub", color = TextGrey, fontSize = 11.sp) }
        }
    }

    private fun extractUrl(text: String): String {
        if (text.isBlank()) return ""
        return Regex("https?://\\S+").find(text)?.value ?: ""
    }

    private fun describeLinkFallback(url: String): String {
        return when (val parsed = YandexMusic.parseUrl(url)) {
            is YmLink.AlbumLink -> "Альбом / подкаст #${parsed.albumId}"
            is YmLink.TrackLink -> "Трек #${parsed.trackId}"
            is YmLink.PlaylistLink -> {
                val id = parsed.uuid ?: parsed.kinds ?: ""
                if (id.isNotEmpty()) "Плейлист (${id.take(10)})" else "Плейлист"
            }
            null -> url.take(40)
        }
    }

    @Composable
    private fun QualityChip(label: String, selected: Boolean, onClick: () -> Unit) {
        FilterChip(
            selected = selected,
            onClick = onClick,
            label = { Text(label) },
            colors = FilterChipDefaults.filterChipColors(
                containerColor = Bg2,
                labelColor = Color.White,
                selectedContainerColor = Yellow,
                selectedLabelColor = Bg,
            )
        )
    }

    @Composable
    private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = checked,
                onCheckedChange = onChange,
                colors = CheckboxDefaults.colors(checkedColor = Yellow, checkmarkColor = Bg)
            )
            Text(label, color = Color.White, fontSize = 13.sp)
        }
    }

    @Composable
    private fun fieldColors() = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = Bg2,
        unfocusedContainerColor = Bg2,
        focusedTextColor = Color.White,
        unfocusedTextColor = Color.White,
        focusedBorderColor = Yellow,
        unfocusedBorderColor = Color(0xFF2A2A3E),
        cursorColor = Yellow,
    )
}
