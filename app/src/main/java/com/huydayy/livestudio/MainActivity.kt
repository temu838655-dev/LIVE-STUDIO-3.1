package com.huydayy.livestudio

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.media.MediaPlayer
import android.media.projection.MediaProjectionManager
import java.io.File
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.huydayy.livestudio.audio.AudioDeviceMonitor
import com.huydayy.livestudio.audio.AudioDspSettings
import com.huydayy.livestudio.audio.AudioDspPresets
import com.huydayy.livestudio.audio.AudioMonitorEngine
import com.huydayy.livestudio.audio.StudioAudioDevice
import com.huydayy.livestudio.audio.PlaybackCaptureService
import com.huydayy.livestudio.audio.PlaybackCaptureStatus

private val StudioBackground = Color(0xFF080B14)
private val StudioSurface = Color(0xFF111827)
private val StudioBlue = Color(0xFF438BFF)
private val StudioMint = Color(0xFF39D6B0)
private val StudioMuted = Color(0xFF9AA8BD)

class MainActivity : ComponentActivity() {
    private fun listStudioRecordings(): List<File> {
        val directory = getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC)
            ?.let { File(it, "LiveStudio") }
            ?: File(filesDir, "Music/LiveStudio")
        return directory.listFiles()
            ?.filter { it.isFile && it.extension.equals("wav", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val deviceMonitor = AudioDeviceMonitor(this)

        setContent {
            val monitorEngine = remember { AudioMonitorEngine(this@MainActivity) }
            var monitorStatus by remember { mutableStateOf("Chưa bật nghe thử") }
            var monitorActive by remember { mutableStateOf(false) }
            var dspSettings by remember { mutableStateOf(AudioDspSettings()) }
            var microphoneGain by remember { mutableStateOf(1.0f) }
            var musicGain by remember { mutableStateOf(1.0f) }
            var pitchSemitones by remember { mutableStateOf(0f) }
            // Keep playlist metadata through Activity recreation (rotation/process state restore).
            // URI read grants are persisted when the picker returns each document.
            var selectedTrackUriStrings by rememberSaveable {
                mutableStateOf<List<String>>(emptyList())
            }
            var selectedTrackNames by rememberSaveable {
                mutableStateOf<List<String>>(emptyList())
            }
            var selectedTrackSizeStrings by rememberSaveable {
                mutableStateOf<List<String>>(emptyList())
            }
            val selectedTrackUris = remember(selectedTrackUriStrings) {
                selectedTrackUriStrings.map(Uri::parse)
            }
            val selectedTrackSizes = remember(selectedTrackSizeStrings) {
                selectedTrackSizeStrings.map { value -> value.toLongOrNull() }
            }
            val playlistStore = remember { PlaylistStore(applicationContext) }
            var playlistLoaded by remember { mutableStateOf(false) }
            var savedPlaylists by remember { mutableStateOf<List<SavedPlaylist>>(emptyList()) }
            var activePlaylistName by rememberSaveable { mutableStateOf("Playlist 1") }
            var unavailableTrackUris by remember { mutableStateOf<Set<String>>(emptySet()) }

            // Load the saved ordered playlist once. Do not overwrite state restored
            // by Android's Activity saved-state mechanism.
            LaunchedEffect(playlistStore) {
                val playlists = playlistStore.loadAll()
                savedPlaylists = playlists
                val active = playlists.firstOrNull { it.name == activePlaylistName } ?: playlists.firstOrNull()
                if (active != null) {
                    activePlaylistName = active.name
                    if (selectedTrackUriStrings.isEmpty()) {
                        selectedTrackUriStrings = active.tracks.map { it.uri }
                        selectedTrackNames = active.tracks.map { it.name }
                        selectedTrackSizeStrings = active.tracks.map { it.sizeBytes?.toString().orEmpty() }
                    }
                }
                playlistLoaded = true
            }

            // Re-check document grants and provider availability off the main thread.
            // Keep unavailable entries visible so users can replace them deliberately.
            LaunchedEffect(selectedTrackUriStrings) {
                unavailableTrackUris = withContext(Dispatchers.IO) {
                    selectedTrackUriStrings.filterNot { rawUri ->
                        try {
                            contentResolver.openFileDescriptor(Uri.parse(rawUri), "r")?.use { true } ?: false
                        } catch (_: Exception) {
                            false
                        }
                    }.toSet()
                }
            }

            // Persist only after initial load, avoiding an empty startup write
            // racing with restoration of the previously saved playlist.
            LaunchedEffect(
                playlistLoaded,
                selectedTrackUriStrings,
                selectedTrackNames,
                selectedTrackSizeStrings,
                savedPlaylists,
                activePlaylistName
            ) {
                if (playlistLoaded) {
                    val activeTracks = selectedTrackUriStrings.mapIndexed { index, uri ->
                        SavedPlaylistTrack(
                            uri = uri,
                            name = selectedTrackNames.getOrNull(index) ?: "Bản nhạc",
                            sizeBytes = selectedTrackSizeStrings.getOrNull(index)?.toLongOrNull()
                        )
                    }
                    val activeAlreadyExists = savedPlaylists.any { it.name == activePlaylistName }
                    if (activeTracks.isNotEmpty() || activeAlreadyExists) {
                        val updated = savedPlaylists.filterNot { it.name == activePlaylistName } +
                            SavedPlaylist(activePlaylistName, activeTracks)
                        if (updated != savedPlaylists) savedPlaylists = updated
                        playlistStore.saveAll(updated)
                    } else {
                        playlistStore.saveAll(savedPlaylists)
                    }
                }
            }
            var recordings by remember { mutableStateOf(listStudioRecordings()) }
            var playingRecordingName by remember { mutableStateOf<String?>(null) }
            var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
            var devices by remember { mutableStateOf(deviceMonitor.readDevices()) }
            var microphonePermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                )
            }

            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                microphonePermission = granted
                devices = deviceMonitor.readDevices()
            }

            val localTrackPicker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenMultipleDocuments()
            ) { uris ->
                if (uris.isNotEmpty()) {
                    val names = mutableListOf<String>()
                    val sizes = mutableListOf<Long?>()
                    uris.forEach { uri ->
                        try {
                            contentResolver.takePersistableUriPermission(
                                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        } catch (_: SecurityException) { }
                        var displayName = uri.lastPathSegment ?: "Bản nhạc"
                        var fileSize: Long? = null
                        contentResolver.query(
                            uri,
                            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                            null, null, null
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                                if (nameIndex >= 0) displayName = cursor.getString(nameIndex) ?: displayName
                                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) fileSize = cursor.getLong(sizeIndex)
                            }
                        }
                        names += displayName
                        sizes += fileSize
                    }
                    selectedTrackUriStrings = uris.map(Uri::toString)
                    selectedTrackNames = names
                    selectedTrackSizeStrings = sizes.map { it?.toString().orEmpty() }
                }
            }

            val playbackCaptureLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                val projectionData = result.data
                if (result.resultCode == RESULT_OK && projectionData != null) {
                    PlaybackCaptureService.start(
                        this@MainActivity,
                        result.resultCode,
                        projectionData,
                        microphoneGain = microphoneGain,
                        musicGain = musicGain,
                        pitchSemitones = pitchSemitones,
                        dspSettings = dspSettings
                    )
                } else {
                    PlaybackCaptureStatus.update(
                        false,
                        "Bạn chưa cấp quyền thu âm thanh hệ thống"
                    )
                }
            }

            DisposableEffect(deviceMonitor) {
                deviceMonitor.start { devices = deviceMonitor.readDevices() }
                onDispose { deviceMonitor.stop() }
            }

            DisposableEffect(monitorEngine) {
                onDispose { monitorEngine.stop() }
            }

            val latestMediaPlayer by rememberUpdatedState(mediaPlayer)
            DisposableEffect(Unit) {
                onDispose { latestMediaPlayer?.release() }
            }

            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = StudioBlue,
                    secondary = StudioMint,
                    background = StudioBackground,
                    surface = StudioSurface,
                    onBackground = Color.White,
                    onSurface = Color.White
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = StudioBackground
                ) {
                    StudioDashboard(
                        devices = devices,
                        microphonePermission = microphonePermission,
                        monitorStatus = monitorStatus,
                        monitorActive = monitorActive,
                        dspSettings = dspSettings,
                        playbackCaptureStatus = PlaybackCaptureStatus.message,
                        playbackCaptureActive = PlaybackCaptureStatus.active,
                        localTrackActive = PlaybackCaptureStatus.localTrackActive,
                        localTrackPaused = PlaybackCaptureStatus.localTrackPaused,
                        localTrackPositionMs = PlaybackCaptureStatus.localTrackPositionMs,
                        localTrackDurationMs = PlaybackCaptureStatus.localTrackDurationMs,
                        onSeekLocalTrack = { PlaybackCaptureService.seekLocalTrack(this@MainActivity, it) },
                        recordingStatus = PlaybackCaptureStatus.recordingMessage,
                        recordingActive = PlaybackCaptureStatus.recordingActive,
                        recordings = recordings,
                        playingRecordingName = playingRecordingName,
                        selectedTrackName = selectedTrackNames.getOrNull(PlaybackCaptureStatus.localTrackIndex),
                        selectedTrackSize = selectedTrackSizes.getOrNull(PlaybackCaptureStatus.localTrackIndex),
                        queuedTrackNames = selectedTrackNames,
                        currentTrackIndex = PlaybackCaptureStatus.localTrackIndex,
                        savedPlaylistNames = savedPlaylists.map { it.name },
                        activePlaylistName = activePlaylistName,
                        onSelectPlaylist = { name ->
                            if (!PlaybackCaptureStatus.localTrackActive) {
                                val selected = savedPlaylists.firstOrNull { it.name == name }
                                if (selected != null) {
                                    activePlaylistName = selected.name
                                    selectedTrackUriStrings = selected.tracks.map { it.uri }
                                    selectedTrackNames = selected.tracks.map { it.name }
                                    selectedTrackSizeStrings = selected.tracks.map { it.sizeBytes?.toString().orEmpty() }
                                }
                            }
                        },
                        onSavePlaylist = { rawName ->
                            val name = rawName.trim().take(40)
                            if (name.isNotEmpty() && !PlaybackCaptureStatus.localTrackActive) {
                                activePlaylistName = name
                                savedPlaylists = savedPlaylists.filterNot { it.name.equals(name, ignoreCase = true) } +
                                    SavedPlaylist(name, selectedTrackUriStrings.mapIndexed { index, uri ->
                                        SavedPlaylistTrack(
                                            uri,
                                            selectedTrackNames.getOrNull(index) ?: "Bản nhạc",
                                            selectedTrackSizeStrings.getOrNull(index)?.toLongOrNull()
                                        )
                                    })
                            }
                        },
                        onRenamePlaylist = { oldName, rawNewName ->
                            val newName = rawNewName.trim().take(40)
                            if (newName.isNotEmpty() && !PlaybackCaptureStatus.localTrackActive &&
                                savedPlaylists.none { it.name != oldName && it.name.equals(newName, ignoreCase = true) }
                            ) {
                                savedPlaylists = savedPlaylists.map { playlist ->
                                    if (playlist.name == oldName) playlist.copy(name = newName) else playlist
                                }
                                if (activePlaylistName == oldName) activePlaylistName = newName
                            }
                        },
                        onDeletePlaylist = { name ->
                            if (!PlaybackCaptureStatus.localTrackActive) {
                                val remaining = savedPlaylists.filterNot { it.name == name }
                                savedPlaylists = remaining
                                if (activePlaylistName == name) {
                                    val replacement = remaining.firstOrNull()
                                    activePlaylistName = replacement?.name ?: "Playlist 1"
                                    selectedTrackUriStrings = replacement?.tracks?.map { it.uri }.orEmpty()
                                    selectedTrackNames = replacement?.tracks?.map { it.name }.orEmpty()
                                    selectedTrackSizeStrings = replacement?.tracks?.map { it.sizeBytes?.toString().orEmpty() }.orEmpty()
                                }
                            }
                        },
                        unavailableTrackCount = unavailableTrackUris.size,
                        canEditPlaylist = !PlaybackCaptureStatus.localTrackActive,
                        onRemoveTrack = { index ->
                            if (!PlaybackCaptureStatus.localTrackActive && index in selectedTrackUriStrings.indices) {
                                selectedTrackUriStrings = selectedTrackUriStrings.toMutableList().apply { removeAt(index) }
                                selectedTrackNames = selectedTrackNames.toMutableList().apply { if (index in indices) removeAt(index) }
                                selectedTrackSizeStrings = selectedTrackSizeStrings.toMutableList().apply { if (index in indices) removeAt(index) }
                            }
                        },
                        onMoveTrack = { from, to ->
                            if (!PlaybackCaptureStatus.localTrackActive && from in selectedTrackUriStrings.indices && to in selectedTrackUriStrings.indices) {
                                selectedTrackUriStrings = selectedTrackUriStrings.toMutableList().apply { add(to, removeAt(from)) }
                                selectedTrackNames = selectedTrackNames.toMutableList().apply { if (from in indices && to <= size) add(to, removeAt(from)) }
                                selectedTrackSizeStrings = selectedTrackSizeStrings.toMutableList().apply { if (from in indices && to <= size) add(to, removeAt(from)) }
                            }
                        },
                        onNextLocalTrack = { PlaybackCaptureService.nextLocalTrack(this@MainActivity) },
                        canPlayPreviousTrack = PlaybackCaptureStatus.canPlayPreviousTrack,
                        onPreviousLocalTrack = { PlaybackCaptureService.previousLocalTrack(this@MainActivity) },
                        onChooseTrack = { localTrackPicker.launch(arrayOf("audio/*")) },
                        onPauseResumeLocalTrack = {
                            if (PlaybackCaptureStatus.localTrackPaused) {
                                PlaybackCaptureService.resumeLocalTrack(this@MainActivity)
                            } else if (PlaybackCaptureStatus.localTrackActive) {
                                PlaybackCaptureService.pauseLocalTrack(this@MainActivity)
                            }
                        },
                        onPlayLocalTrack = {
                            if (PlaybackCaptureStatus.localTrackActive) {
                                PlaybackCaptureService.stop(this@MainActivity)
                            } else if (PlaybackCaptureStatus.active) {
                                PlaybackCaptureStatus.update(
                                    true,
                                    "Hãy dừng System Audio trước khi phát file nhạc"
                                )
                            } else if (selectedTrackUris.isEmpty()) {
                                localTrackPicker.launch(arrayOf("audio/*"))
                            } else if (!microphonePermission) {
                                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                if (monitorActive) {
                                    monitorEngine.stop()
                                    monitorActive = false
                                    monitorStatus = "Đã dừng nghe thử — Oboe đang phát nhạc"
                                }
                                mediaPlayer?.release()
                                mediaPlayer = null
                                playingRecordingName = null
                                PlaybackCaptureService.playLocalTrack(
                                    this@MainActivity,
                                    selectedTrackUris.first(),
                                    microphoneGain = microphoneGain,
                                    musicGain = musicGain,
                                    pitchSemitones = pitchSemitones,
                                    dspSettings = dspSettings,
                                    queueUris = selectedTrackUris.drop(1)
                                )
                            }
                        },
                        onRefreshRecordings = { recordings = listStudioRecordings() },
                        onPlayRecording = { file ->
                            var candidate: MediaPlayer? = null
                            try {
                                mediaPlayer?.release()
                                mediaPlayer = null
                                candidate = MediaPlayer()
                                candidate.setOnPreparedListener { preparedPlayer ->
                                    preparedPlayer.start()
                                    playingRecordingName = file.name
                                }
                                candidate.setOnCompletionListener { completedPlayer ->
                                    completedPlayer.release()
                                    playingRecordingName = null
                                    mediaPlayer = null
                                }
                                candidate.setOnErrorListener { failedPlayer, what, extra ->
                                    failedPlayer.release()
                                    if (mediaPlayer === failedPlayer) mediaPlayer = null
                                    playingRecordingName = null
                                    PlaybackCaptureStatus.updateRecording(
                                        false,
                                        "Lỗi phát WAV ($what/$extra)"
                                    )
                                    true
                                }
                                candidate.setDataSource(file.absolutePath)
                                mediaPlayer = candidate
                                playingRecordingName = file.name
                                candidate.prepareAsync()
                            } catch (error: Exception) {
                                candidate?.release()
                                mediaPlayer = null
                                playingRecordingName = null
                                PlaybackCaptureStatus.updateRecording(
                                    false,
                                    "Không phát được WAV: ${error.message ?: "lỗi không xác định"}"
                                )
                            }
                        },
                        onStopRecordingPlayback = {
                            mediaPlayer?.let { player ->
                                try { player.stop() } catch (_: IllegalStateException) { }
                                player.release()
                            }
                            mediaPlayer = null
                            playingRecordingName = null
                        },
                        onShareRecording = { file ->
                            try {
                                val uri = FileProvider.getUriForFile(
                                    this@MainActivity,
                                    "${packageName}.fileprovider",
                                    file
                                )
                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "audio/wav"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(shareIntent, "Chia sẻ bản thu WAV"))
                            } catch (error: Exception) {
                                PlaybackCaptureStatus.updateRecording(
                                    false,
                                    "Không chia sẻ được file: ${error.message ?: "lỗi"}"
                                )
                            }
                        },
                        microphoneGain = microphoneGain,
                        musicGain = musicGain,
                        pitchSemitones = pitchSemitones,
                        onPitchChange = { value ->
                            pitchSemitones = value.coerceIn(-12f, 12f)
                            if (PlaybackCaptureStatus.active) {
                                PlaybackCaptureService.setPitchSemitones(this@MainActivity, pitchSemitones)
                            }
                        },
                        onMixerGainsChange = { mic, music ->
                            microphoneGain = mic
                            musicGain = music
                            if (PlaybackCaptureStatus.active) {
                                PlaybackCaptureService.setMixerGains(
                                    this@MainActivity, mic, music
                                )
                            }
                        },
                        onToggleRecording = {
                            if (PlaybackCaptureStatus.recordingActive) {
                                PlaybackCaptureService.stopRecording(this@MainActivity)
                            } else if (PlaybackCaptureStatus.active) {
                                PlaybackCaptureService.startRecording(this@MainActivity)
                            }
                        },
                        onTogglePlaybackCapture = {
                            if (PlaybackCaptureStatus.active) {
                                PlaybackCaptureService.stop(this@MainActivity)
                            } else {
                                if (monitorActive) {
                                    monitorEngine.stop()
                                    monitorActive = false
                                    monitorStatus = "Đã dừng nghe thử — Oboe đang chiếm đường microphone"
                                }
                                if (!microphonePermission) {
                                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                                    val manager = getSystemService(
                                        MEDIA_PROJECTION_SERVICE
                                    ) as MediaProjectionManager
                                    playbackCaptureLauncher.launch(
                                        manager.createScreenCaptureIntent()
                                    )
                                } else {
                                    PlaybackCaptureStatus.update(
                                        false,
                                        "Yêu cầu Android 10 trở lên"
                                    )
                                }
                            }
                        },
                        onDspSettingsChange = { settings ->
                            dspSettings = settings
                            monitorEngine.updateDspSettings(settings)
                            if (PlaybackCaptureStatus.active) {
                                PlaybackCaptureService.setDspSettings(this@MainActivity, settings)
                            }
                        },
                        onCheckMicrophone = {
                            if (!microphonePermission) {
                                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else if (monitorActive) {
                                monitorEngine.stop()
                                monitorActive = false
                                monitorStatus = "Đã dừng nghe thử"
                            } else if (PlaybackCaptureStatus.active) {
                                PlaybackCaptureService.stop(this@MainActivity)
                                monitorStatus = "Đã dừng Oboe playback — chạm lần nữa để nghe thử microphone"
                            } else {
                                monitorEngine.start { status ->
                                    monitorStatus = status
                                    monitorActive = status == "Đang nghe thử"
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun StudioDashboard(
    devices: List<StudioAudioDevice>,
    microphonePermission: Boolean,
    monitorStatus: String,
    monitorActive: Boolean,
    dspSettings: AudioDspSettings,
    playbackCaptureStatus: String,
    playbackCaptureActive: Boolean,
    localTrackActive: Boolean,
    localTrackPaused: Boolean,
    localTrackPositionMs: Long,
    localTrackDurationMs: Long,
    onSeekLocalTrack: (Long) -> Unit,
    recordingStatus: String,
    recordingActive: Boolean,
    recordings: List<File>,
    playingRecordingName: String?,
    selectedTrackName: String?,
    selectedTrackSize: Long?,
    queuedTrackNames: List<String>,
    currentTrackIndex: Int,
    savedPlaylistNames: List<String>,
    activePlaylistName: String,
    onSelectPlaylist: (String) -> Unit,
    onSavePlaylist: (String) -> Unit,
    onRenamePlaylist: (String, String) -> Unit,
    onDeletePlaylist: (String) -> Unit,
    unavailableTrackCount: Int,
    canEditPlaylist: Boolean,
    onRemoveTrack: (Int) -> Unit,
    onMoveTrack: (Int, Int) -> Unit,
    onNextLocalTrack: () -> Unit,
    canPlayPreviousTrack: Boolean,
    onPreviousLocalTrack: () -> Unit,
    onChooseTrack: () -> Unit,
    onPlayLocalTrack: () -> Unit,
    onPauseResumeLocalTrack: () -> Unit,
    onRefreshRecordings: () -> Unit,
    onPlayRecording: (File) -> Unit,
    onStopRecordingPlayback: () -> Unit,
    onShareRecording: (File) -> Unit,
    microphoneGain: Float,
    musicGain: Float,
    pitchSemitones: Float,
    onPitchChange: (Float) -> Unit,
    onMixerGainsChange: (Float, Float) -> Unit,
    onTogglePlaybackCapture: () -> Unit,
    onToggleRecording: () -> Unit,
    onDspSettingsChange: (AudioDspSettings) -> Unit,
    onCheckMicrophone: () -> Unit
) {
    val inputs = devices.filter { it.isInput }
    val outputs = devices.filterNot { it.isInput }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(StudioBackground)
            .padding(horizontal = 20.dp, vertical = 18.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "LIVE STUDIO 3.1",
                color = Color.White,
                fontSize = 27.sp,
                fontWeight = FontWeight.Black
            )
            Text(
                text = "MOBILE VOCAL WORKSTATION",
                color = StudioMuted,
                fontSize = 11.sp,
                letterSpacing = 2.sp
            )
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = StudioSurface)
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("SMART STUDIO", color = StudioMint, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Phòng thu của bạn,\nngay trong điện thoại.",
                    color = Color.White,
                    fontSize = 23.sp,
                    lineHeight = 29.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Bước đầu: kiểm tra thiết bị âm thanh trước khi kích hoạt xử lý giọng hát.",
                    color = StudioMuted,
                    fontSize = 13.sp
                )
                Button(
                    onClick = onCheckMicrophone,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = StudioBlue)
                ) {
                    Text(
                        when {
                            !microphonePermission -> "CẤP QUYỀN MICROPHONE"
                            monitorActive -> "DỪNG NGHE THỬ"
                            else -> "BẮT ĐẦU NGHE THỬ"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    monitorStatus,
                    color = if (monitorActive) StudioMint else StudioMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    "Nên dùng tai nghe để tránh hú/rít khi nghe microphone qua loa.",
                    color = StudioMuted,
                    fontSize = 11.sp
                )
            }
        }

        LocalTrackPickerCard(
            trackName = selectedTrackName,
            trackSize = selectedTrackSize,
            queuedTrackNames = queuedTrackNames,
            currentTrackIndex = currentTrackIndex,
            savedPlaylistNames = savedPlaylistNames,
            activePlaylistName = activePlaylistName,
            onSelectPlaylist = onSelectPlaylist,
            onSavePlaylist = onSavePlaylist,
            onRenamePlaylist = onRenamePlaylist,
            onDeletePlaylist = onDeletePlaylist,
            unavailableTrackCount = unavailableTrackCount,
            canEditPlaylist = canEditPlaylist,
            onRemoveTrack = onRemoveTrack,
            onMoveTrack = onMoveTrack,
            onNext = onNextLocalTrack,
            canPlayPrevious = canPlayPreviousTrack,
            onPrevious = onPreviousLocalTrack,
            isPlaying = localTrackActive,
            isPaused = localTrackPaused,
            positionMs = localTrackPositionMs,
            durationMs = localTrackDurationMs,
            onSeek = onSeekLocalTrack,
            canPlay = selectedTrackName != null && unavailableTrackCount == 0 && (!playbackCaptureActive || localTrackActive),
            onChoose = onChooseTrack,
            onPlay = onPlayLocalTrack,
            onPauseResume = onPauseResumeLocalTrack
        )

        DspControlCard(
            settings = dspSettings,
            onSettingsChange = onDspSettingsChange
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = StudioSurface)
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "SYSTEM AUDIO LOOPBACK",
                    color = StudioMint,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Thử thu âm thanh MEDIA từ ứng dụng khác khi ứng dụng nguồn cho phép.",
                    color = StudioMuted,
                    fontSize = 12.sp
                )
                Button(
                    onClick = onTogglePlaybackCapture,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (playbackCaptureActive) Color(0xFFB94B58) else StudioBlue
                    )
                ) {
                    Text(
                        if (playbackCaptureActive) {
                            if (localTrackActive) "DỪNG NHẠC / AUDIO ENGINE" else "DỪNG SYSTEM CAPTURE"
                        } else "THỬ THU ÂM THANH HỆ THỐNG",
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    playbackCaptureStatus,
                    color = if (playbackCaptureActive) StudioMint else StudioMuted,
                    fontSize = 11.sp
                )
                Text(
                    "PCM hệ thống + microphone đang được trộn qua Oboe. Hãy dùng tai nghe để tránh hú/rít.",
                    color = StudioMuted,
                    fontSize = 10.sp
                )
                Button(
                    onClick = onToggleRecording,
                    enabled = playbackCaptureActive,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (recordingActive) Color(0xFFB94B58) else StudioMint,
                        contentColor = StudioBackground,
                        disabledContainerColor = StudioSurface,
                        disabledContentColor = StudioMuted
                    )
                ) {
                    Text(
                        when {
                            recordingActive -> "DỪNG THU MASTER WAV"
                            playbackCaptureActive -> "● BẮT ĐẦU THU MASTER WAV"
                            else -> "BẬT SYSTEM AUDIO ĐỂ THU WAV"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    recordingStatus,
                    color = if (recordingActive) StudioMint else StudioMuted,
                    fontSize = 10.sp
                )
                RecordingLibraryCard(
                    recordings = recordings,
                    playingRecordingName = playingRecordingName,
                    onRefresh = onRefreshRecordings,
                    onPlay = onPlayRecording,
                    onStop = onStopRecordingPlayback,
                    onShare = onShareRecording
                )
                DspSlider(
                    label = "MICROPHONE / MIC",
                    value = microphoneGain,
                    valueRange = 0f..2f,
                    valueSuffix = "x"
                ) { onMixerGainsChange(it, musicGain) }
                DspSlider(
                    label = "BACKING TRACK / NHẠC",
                    value = musicGain,
                    valueRange = 0f..2f,
                    valueSuffix = "x"
                ) { onMixerGainsChange(microphoneGain, it) }
                DspSlider(
                    label = "PITCH NHẠC • GIỮ NGUYÊN TEMPO",
                    value = pitchSemitones,
                    valueRange = -12f..12f,
                    valueSuffix = " st"
                ) { onPitchChange(it) }
                Text(
                    if (kotlin.math.abs(pitchSemitones) < 0.01f) {
                        "0 st = gốc • ±12 semitone = ±1 quãng tám. Pitch chỉ tác động nhạc nền."
                    } else {
                        "Đang đổi tông nhạc nền, không đổi tempo. Thuật toán hiện tại có thể thêm khoảng 43–85 ms trễ xử lý; nên dùng tai nghe có dây."
                    },
                    color = if (kotlin.math.abs(pitchSemitones) < 0.01f) StudioMuted else Color(0xFFFFC56E),
                    fontSize = 10.sp
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatusTile("INPUT", inputs.size.toString(), Modifier.weight(1f))
            StatusTile("OUTPUT", outputs.size.toString(), Modifier.weight(1f))
            StatusTile("MIC", when { !microphonePermission -> "CHƯA CẤP QUYỀN"; monitorActive -> "ĐANG NGHE"; else -> "SẴN SÀNG" }, Modifier.weight(1.3f))
        }

        Text("THIẾT BỊ ĐẦU VÀO", color = StudioMint, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        DeviceList(devices = inputs, emptyText = "Chưa phát hiện thiết bị đầu vào.")

        Text("THIẾT BỊ ĐẦU RA", color = StudioBlue, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        DeviceList(devices = outputs, emptyText = "Chưa phát hiện thiết bị đầu ra.")

        Spacer(modifier = Modifier.height(2.dp))
        Text(
            "AUDIO MONITOR • PREVIEW",
            color = StudioMuted,
            fontSize = 10.sp,
            letterSpacing = 1.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
    }
}

@androidx.compose.runtime.Composable
private fun DspControlCard(
    settings: AudioDspSettings,
    onSettingsChange: (AudioDspSettings) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = StudioSurface)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("VOCAL DSP", color = StudioMint, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text("EQ 3 dải • Gate • Compressor • De-esser", color = StudioMuted, fontSize = 11.sp)
                }
                Switch(
                    checked = settings.enabled,
                    onCheckedChange = { onSettingsChange(settings.copy(enabled = it)) }
                )
            }
            Text(
                "VOICE PRESETS",
                color = StudioMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AudioDspPresets.all.forEach { preset ->
                    Button(
                        modifier = Modifier.weight(1f),
                        onClick = { onSettingsChange(preset.settings) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = StudioBackground,
                            contentColor = StudioMint
                        )
                    ) {
                        Text(preset.title, fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
            DspSlider("LOW / BASS", settings.lowGainDb) {
                onSettingsChange(settings.copy(lowGainDb = it))
            }
            DspSlider("MID / VOICE", settings.midGainDb) {
                onSettingsChange(settings.copy(midGainDb = it))
            }
            DspSlider("HIGH / AIR", settings.highGainDb) {
                onSettingsChange(settings.copy(highGainDb = it))
            }
            DspSlider(
                label = "NOISE GATE / NGƯỠNG ỒN",
                value = settings.gateThresholdDb,
                valueRange = -90f..-10f
            ) {
                onSettingsChange(settings.copy(gateThresholdDb = it))
            }
            DspSlider(
                label = "COMPRESSOR / THRESHOLD",
                value = settings.compressorThresholdDb,
                valueRange = -36f..-3f
            ) {
                onSettingsChange(settings.copy(compressorThresholdDb = it))
            }
            DspSlider(
                label = "COMPRESSOR / RATIO",
                value = settings.compressorRatio,
                valueRange = 1f..12f,
                valueSuffix = " : 1"
            ) {
                onSettingsChange(settings.copy(compressorRatio = it))
            }
            DspSlider(
                label = "DE-ESSER / GIẢM ÂM SIBILANT",
                value = settings.deEsserAmount * 100f,
                valueRange = 0f..100f,
                valueSuffix = "%"
            ) {
                onSettingsChange(settings.copy(deEsserAmount = it / 100f))
            }
            Spacer(modifier = Modifier.fillMaxWidth().height(1.dp).background(StudioMuted.copy(alpha = 0.25f)))
            Text("SPATIAL FX / HIỆU ỨNG KHÔNG GIAN", color = StudioMint, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            DspSlider(
                label = "ECHO / ĐỘ LẶP GIỌNG",
                value = settings.echoMix * 100f,
                valueRange = 0f..65f,
                valueSuffix = "%"
            ) {
                onSettingsChange(settings.copy(echoMix = it / 100f))
            }
            DspSlider(
                label = "REVERB / ĐỘ VANG PHÒNG",
                value = settings.reverbMix * 100f,
                valueRange = 0f..65f,
                valueSuffix = "%"
            ) {
                onSettingsChange(settings.copy(reverbMix = it / 100f))
            }
            DspSlider(
                label = "ECHO TIME / THỜI GIAN LẶP",
                value = settings.echoDelayMs,
                valueRange = 80f..600f,
                valueSuffix = " ms"
            ) {
                onSettingsChange(settings.copy(echoDelayMs = it))
            }
            Text(
                if (settings.enabled) "Trong System Audio: EQ, Gate, Compressor, De-esser, Echo và Reverb chạy trên microphone. Chế độ nghe thử riêng chỉ dùng chuỗi DSP cơ bản." else "DSP đang bypass — âm thanh giữ nguyên.",
                color = if (settings.enabled) StudioMint else StudioMuted,
                fontSize = 11.sp
            )
        }
    }
}

@androidx.compose.runtime.Composable
private fun RecordingLibraryCard(
    recordings: List<File>,
    playingRecordingName: String?,
    onRefresh: () -> Unit,
    onPlay: (File) -> Unit,
    onStop: () -> Unit,
    onShare: (File) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "THƯ VIỆN BẢN THU WAV",
                color = StudioMint,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
            Button(
                onClick = onRefresh,
                colors = ButtonDefaults.buttonColors(
                    containerColor = StudioBackground,
                    contentColor = StudioMint
                )
            ) {
                Text("LÀM MỚI", fontSize = 10.sp)
            }
        }
        if (recordings.isEmpty()) {
            Text(
                "Chưa có bản thu. Sau khi dừng thu, nhấn LÀM MỚI để tải danh sách.",
                color = StudioMuted,
                fontSize = 11.sp
            )
        } else {
            if (playingRecordingName != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "ĐANG PHÁT: $playingRecordingName",
                        color = StudioMint,
                        fontSize = 10.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = onStop,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFB94B58),
                            contentColor = Color.White
                        )
                    ) {
                        Text("DỪNG", fontSize = 10.sp)
                    }
                }
            }
            recordings.take(8).forEach { file ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(StudioBackground, RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            file.nameWithoutExtension,
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                        Text(
                            "${String.format(java.util.Locale.US, "%.1f", file.length() / 1_048_576f)} MB",
                            color = StudioMuted,
                            fontSize = 9.sp
                        )
                    }
                    Button(
                        onClick = { if (playingRecordingName == file.name) onStop() else onPlay(file) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = StudioBlue,
                            contentColor = Color.White
                        )
                    ) {
                        Text(if (playingRecordingName == file.name) "STOP" else "PLAY", fontSize = 9.sp)
                    }
                    Button(
                        onClick = { onShare(file) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = StudioSurface,
                            contentColor = StudioMint
                        )
                    ) {
                        Text("SHARE", fontSize = 9.sp)
                    }
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun DspSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float> = -12f..12f,
    valueSuffix: String = " dB",
    onValueChange: (Float) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(if (valueSuffix == "x") String.format(java.util.Locale.US, "%.2f%s", value, valueSuffix) else "${value.toInt()}${valueSuffix}", color = StudioMint, fontSize = 11.sp)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange
        )
    }
}

@androidx.compose.runtime.Composable
private fun StatusTile(label: String, value: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = StudioSurface)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(label, color = StudioMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Text(value, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@androidx.compose.runtime.Composable
private fun DeviceList(devices: List<StudioAudioDevice>, emptyText: String) {
    if (devices.isEmpty()) {
        Text(emptyText, color = StudioMuted, fontSize = 12.sp)
    } else {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .height((devices.size.coerceAtMost(3) * 58).dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(devices, key = { "${it.id}-${it.isInput}" }) { device ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = StudioSurface)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(device.name, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(device.type, color = StudioMuted, fontSize = 11.sp)
                        }
                        Text("ID ${device.id}", color = StudioMint, fontSize = 10.sp)
                    }
                }
            }
        }
    }
}

private fun formatTrackTime(timeMs: Long): String {
    val totalSeconds = (timeMs.coerceAtLeast(0L) / 1_000L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "%d:%02d".format(minutes, seconds)
}

@androidx.compose.runtime.Composable
private fun LocalTrackPickerCard(
    trackName: String?,
    trackSize: Long?,
    queuedTrackNames: List<String>,
    currentTrackIndex: Int,
    savedPlaylistNames: List<String>,
    activePlaylistName: String,
    onSelectPlaylist: (String) -> Unit,
    onSavePlaylist: (String) -> Unit,
    onRenamePlaylist: (String, String) -> Unit,
    onDeletePlaylist: (String) -> Unit,
    unavailableTrackCount: Int,
    canEditPlaylist: Boolean,
    onRemoveTrack: (Int) -> Unit,
    onMoveTrack: (Int, Int) -> Unit,
    onNext: () -> Unit,
    canPlayPrevious: Boolean,
    onPrevious: () -> Unit,
    isPlaying: Boolean,
    isPaused: Boolean,
    positionMs: Long,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    canPlay: Boolean,
    onChoose: () -> Unit,
    onPlay: () -> Unit,
    onPauseResume: () -> Unit
) {
    var seekDraftMs by remember { mutableStateOf(positionMs.toFloat()) }
    var isSeeking by remember { mutableStateOf(false) }
    var showSavePlaylistDialog by remember { mutableStateOf(false) }
    var showRenamePlaylistDialog by remember { mutableStateOf(false) }
    var renameTargetName by remember { mutableStateOf("") }
    var renameDraft by remember { mutableStateOf("") }
    var deleteTargetName by remember { mutableStateOf<String?>(null) }
    var playlistNameDraft by remember(activePlaylistName) { mutableStateOf(activePlaylistName) }
    LaunchedEffect(positionMs) {
        if (!isSeeking) seekDraftMs = positionMs.toFloat()
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = StudioSurface)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Text("KARAOKE • NHẠC TỪ ĐIỆN THOẠI", color = StudioMint, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text("ĐANG CHỌN: $activePlaylistName", color = StudioMint, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            if (savedPlaylistNames.isNotEmpty()) {
                Text("PLAYLIST ĐÃ LƯU", color = StudioMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    savedPlaylistNames.forEach { name ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(0.dp)
                        ) {
                            OutlinedButton(
                                onClick = { onSelectPlaylist(name) },
                                enabled = canEditPlaylist,
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(if (name == activePlaylistName) "✓ $name" else name, maxLines = 1)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                TextButton(
                                    onClick = {
                                        renameTargetName = name
                                        renameDraft = name
                                        showRenamePlaylistDialog = true
                                    },
                                    enabled = canEditPlaylist
                                ) { Text("ĐỔI TÊN", fontSize = 9.sp) }
                                TextButton(
                                    onClick = { deleteTargetName = name },
                                    enabled = canEditPlaylist
                                ) { Text("XÓA", color = Color(0xFFFF8A8A), fontSize = 9.sp) }
                            }
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = { playlistNameDraft = activePlaylistName; showSavePlaylistDialog = true },
                enabled = canEditPlaylist && queuedTrackNames.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp)
            ) { Text("LƯU THÀNH PLAYLIST RIÊNG") }
            if (showRenamePlaylistDialog) {
                AlertDialog(
                    onDismissRequest = { showRenamePlaylistDialog = false },
                    title = { Text("Đổi tên playlist") },
                    text = {
                        TextField(
                            value = renameDraft,
                            onValueChange = { renameDraft = it.take(40) },
                            singleLine = true,
                            label = { Text("Tên mới") }
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                onRenamePlaylist(renameTargetName, renameDraft)
                                showRenamePlaylistDialog = false
                            },
                            enabled = renameDraft.isNotBlank() &&
                                !savedPlaylistNames.any { it != renameTargetName && it.equals(renameDraft.trim(), ignoreCase = true) }
                        ) { Text("LƯU TÊN") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showRenamePlaylistDialog = false }) { Text("HỦY") }
                    }
                )
            }
            deleteTargetName?.let { name ->
                AlertDialog(
                    onDismissRequest = { deleteTargetName = null },
                    title = { Text("Xóa playlist?") },
                    text = { Text("Playlist “$name” và danh sách bài bên trong sẽ bị xóa khỏi ứng dụng. File nhạc gốc không bị xóa.") },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                onDeletePlaylist(name)
                                deleteTargetName = null
                            }
                        ) { Text("XÓA PLAYLIST", color = Color(0xFFFF8A8A)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { deleteTargetName = null }) { Text("GIỮ LẠI") }
                    }
                )
            }
            if (showSavePlaylistDialog) {
                AlertDialog(
                    onDismissRequest = { showSavePlaylistDialog = false },
                    title = { Text("Lưu playlist") },
                    text = {
                        TextField(
                            value = playlistNameDraft,
                            onValueChange = { playlistNameDraft = it.take(40) },
                            singleLine = true,
                            label = { Text("Tên playlist") }
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                onSavePlaylist(playlistNameDraft)
                                showSavePlaylistDialog = false
                            },
                            enabled = playlistNameDraft.isNotBlank()
                        ) { Text("LƯU") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showSavePlaylistDialog = false }) { Text("HỦY") }
                    }
                )
            }
            Text(trackName ?: "Chưa chọn bài hát", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (unavailableTrackCount > 0) {
                Text(
                    "$unavailableTrackCount file không còn truy cập được. Hãy chọn lại playlist trước khi phát.",
                    color = Color(0xFFFFB86B),
                    fontSize = 10.sp
                )
            }
            if (queuedTrackNames.isNotEmpty()) {
                Text("PLAYLIST • ${queuedTrackNames.size} BÀI • ${(currentTrackIndex + 1).coerceAtMost(queuedTrackNames.size)}/${queuedTrackNames.size}", color = StudioMint, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                queuedTrackNames.forEachIndexed { index, name ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            "${index + 1}. $name",
                            color = if (index == currentTrackIndex && isPlaying) StudioMint else StudioMuted,
                            fontSize = 10.sp,
                            maxLines = 1,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = { onMoveTrack(index, index - 1) },
                            enabled = canEditPlaylist && index > 0,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 7.dp, vertical = 0.dp)
                        ) { Text("↑", fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = { onMoveTrack(index, index + 1) },
                            enabled = canEditPlaylist && index < queuedTrackNames.lastIndex,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 7.dp, vertical = 0.dp)
                        ) { Text("↓", fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = { onRemoveTrack(index) },
                            enabled = canEditPlaylist,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 7.dp, vertical = 0.dp)
                        ) { Text("×", fontSize = 11.sp) }
                    }
                }
                if (!canEditPlaylist) {
                    Text("Tạm khóa chỉnh sửa playlist khi đang phát để tránh lệch hàng đợi.", color = StudioMuted, fontSize = 9.sp)
                }
            }
            if (trackSize != null) {
                Text(
                    if (trackSize >= 1_048_576L) "Dung lượng: %.1f MB".format(trackSize / 1_048_576.0)
                    else "Dung lượng: ${trackSize / 1024} KB",
                    color = StudioMuted,
                    fontSize = 10.sp
                )
            }
            if (isPlaying && durationMs > 0L) {
                Slider(
                    value = seekDraftMs.coerceIn(0f, durationMs.toFloat()),
                    onValueChange = {
                        isSeeking = true
                        seekDraftMs = it
                    },
                    valueRange = 0f..durationMs.toFloat().coerceAtLeast(1f),
                    enabled = isPlaying,
                    onValueChangeFinished = {
                        onSeek(seekDraftMs.toLong())
                        isSeeking = false
                    }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(formatTrackTime(if (isSeeking) seekDraftMs.toLong() else positionMs), color = StudioMuted, fontSize = 10.sp)
                    Text(formatTrackTime(durationMs), color = StudioMuted, fontSize = 10.sp)
                }
            } else if (isPlaying) {
                Text("Đang giải mã • thời lượng chưa được cung cấp bởi file", color = StudioMuted, fontSize = 10.sp)
            }
            Button(
                onClick = onChoose,
                enabled = canEditPlaylist,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = StudioBlue)
            ) {
                Text(if (trackName == null) "CHỌN PLAYLIST" else "CHỌN / THAY PLAYLIST", fontWeight = FontWeight.Bold)
            }
            Button(
                onClick = onPlay,
                enabled = canPlay || isPlaying,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isPlaying) Color(0xFFB94B58) else StudioMint,
                    contentColor = Color(0xFF06121A),
                    disabledContainerColor = StudioSurface
                )
            ) {
                Text(
                    if (isPlaying) "DỪNG PHÁT NHẠC" else "PHÁT NHẠC + MICROPHONE",
                    fontWeight = FontWeight.Bold
                )
            }
            OutlinedButton(
                onClick = onPrevious,
                enabled = isPlaying && canPlayPrevious,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text("BÀI TRƯỚC", fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = onNext,
                enabled = isPlaying && currentTrackIndex < queuedTrackNames.lastIndex,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text("BÀI TIẾP THEO", fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = onPauseResume,
                enabled = isPlaying,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    if (isPaused) "TIẾP TỤC PHÁT" else "TẠM DỪNG NHẠC",
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                "Chọn nhiều file để tạo playlist. Có thể quay lại tối đa 50 bài đã phát hoặc bỏ qua bài; playlist tự chạy tiếp khi hết bài. Bộ giải mã chuyển bài trên cùng Oboe mixer nên microphone không phải khởi động lại. Dùng tai nghe để hạn chế hú/rít.",
                color = StudioMuted,
                fontSize = 10.sp
            )
        }
    }
}
