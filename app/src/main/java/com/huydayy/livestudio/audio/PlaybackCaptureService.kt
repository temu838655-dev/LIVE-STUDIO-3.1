package com.huydayy.livestudio.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioPlaybackCaptureConfiguration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.sqrt
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * Diagnostic stage of system playback capture.
 *
 * Captures only usages allowed by Android and the source application.
 * The user may explicitly record the post-mix master to an app-specific WAV file;
 * this does not bypass source capture policies or protected-content restrictions.
 */
object PlaybackCaptureStatus {
    var message by mutableStateOf("Chưa bật thu âm thanh hệ thống")
        private set
    var active by mutableStateOf(false)
        private set
    var recordingMessage by mutableStateOf("Chưa thu âm WAV")
        private set
    var recordingActive by mutableStateOf(false)
        private set
    var localTrackActive by mutableStateOf(false)
        private set
    var localTrackPaused by mutableStateOf(false)
        private set
    var localTrackPositionMs by mutableStateOf(0L)
        private set
    var localTrackDurationMs by mutableStateOf(0L)
        private set
    var localTrackIndex by mutableStateOf(0)
        private set
    var canPlayPreviousTrack by mutableStateOf(false)
        private set

    internal fun updatePreviousAvailability(available: Boolean) {
        canPlayPreviousTrack = available
    }

    internal fun updateTrackIndex(index: Int) {
        localTrackIndex = index.coerceAtLeast(0)
    }

    internal fun updateTrackProgress(positionMs: Long, durationMs: Long) {
        localTrackPositionMs = positionMs.coerceAtLeast(0L)
        localTrackDurationMs = durationMs.coerceAtLeast(0L)
    }

    internal fun resetTrackProgress() {
        localTrackPositionMs = 0L
        localTrackDurationMs = 0L
        localTrackIndex = 0
    }

    internal fun update(activeNow: Boolean, text: String) {
        active = activeNow
        localTrackActive = false
        localTrackPaused = false
        message = text
    }

    internal fun updateLocalTrack(
        activeNow: Boolean,
        text: String,
        pausedNow: Boolean = false
    ) {
        active = activeNow
        localTrackActive = activeNow
        localTrackPaused = activeNow && pausedNow
        if (!activeNow) resetTrackProgress()
        message = text
    }

    internal fun updateRecording(activeNow: Boolean, text: String) {
        recordingActive = activeNow
        recordingMessage = text
    }
}

class PlaybackCaptureService : Service() {

    @Volatile private var running = false
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var mixer: OboeMixerEngine? = null
    @Volatile private var recordingRequested = false
    @Volatile private var localTrackPaused = false
    private val pendingSeekPositionMs = AtomicReference<Long?>(null)
    private val pendingNextTrack = AtomicBoolean(false)
    private val pendingPreviousTrack = AtomicBoolean(false)
    private val localTrackQueue = ConcurrentLinkedDeque<String>()
    private val playedTrackHistory = ConcurrentLinkedDeque<String>()
    @Volatile private var recordingWorker: Thread? = null
    private var requestedMicrophoneGain = 1.0f
    private var requestedMusicGain = 1.0f
    private var requestedPitchSemitones = 0f
    private var requestedDspSettings = AudioDspSettings()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_LOCAL_TRACK_START) {
            val trackUri = intent.getStringExtra(EXTRA_LOCAL_TRACK_URI)?.let(android.net.Uri::parse)
            val queuedUris = intent.getStringArrayListExtra(EXTRA_QUEUE_TRACK_URIS).orEmpty()
            if (trackUri == null) {
                PlaybackCaptureStatus.updateLocalTrack(false, "Thiếu URI file nhạc")
                stopSelf()
            } else {
                requestedMicrophoneGain = intent.getFloatExtra(EXTRA_MIC_GAIN, 1.0f).coerceIn(0f, 2f)
                requestedMusicGain = intent.getFloatExtra(EXTRA_MUSIC_GAIN, 1.0f).coerceIn(0f, 2f)
                requestedPitchSemitones = intent.getFloatExtra(
                    EXTRA_PITCH_SEMITONES, 0f
                ).coerceIn(-12f, 12f)
                requestedDspSettings = readDspSettings(intent)
                createNotificationChannel()
                try {
                    val notification = buildNotification("Đang chuẩn bị phát nhạc từ thiết bị")
                    when {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                            startForeground(
                                NOTIFICATION_ID,
                                notification,
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                            )
                        }
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                            startForeground(
                                NOTIFICATION_ID,
                                notification,
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                            )
                        }
                        else -> startForeground(NOTIFICATION_ID, notification)
                    }
                    startLocalTrack(trackUri, queuedUris)
                } catch (error: Exception) {
                    stopCapture(updateStatus = false)
                    PlaybackCaptureStatus.updateLocalTrack(
                        false,
                        "Không phát được file nhạc: ${error.message ?: "lỗi không xác định"}"
                    )
                    stopSelf()
                }
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_LOCAL_TRACK_PAUSE) {
            if (running && PlaybackCaptureStatus.localTrackActive) {
                localTrackPaused = true
                mixer?.setGains(requestedMicrophoneGain, 0f)
                PlaybackCaptureStatus.updateLocalTrack(
                    true, "Đã tạm dừng nhạc nền • microphone vẫn hoạt động", pausedNow = true
                )
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_LOCAL_TRACK_NEXT) {
            if (running && PlaybackCaptureStatus.localTrackActive && localTrackQueue.isNotEmpty()) {
                pendingNextTrack.set(true)
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_LOCAL_TRACK_PREVIOUS) {
            if (running && PlaybackCaptureStatus.localTrackActive && playedTrackHistory.isNotEmpty()) {
                pendingPreviousTrack.set(true)
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_LOCAL_TRACK_SEEK) {
            if (running && PlaybackCaptureStatus.localTrackActive) {
                val requested = intent.getLongExtra(EXTRA_SEEK_POSITION_MS, 0L)
                    .coerceAtLeast(0L)
                val duration = PlaybackCaptureStatus.localTrackDurationMs
                pendingSeekPositionMs.set(
                    if (duration > 0L) requested.coerceAtMost(duration) else requested
                )
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_LOCAL_TRACK_RESUME) {
            if (running && PlaybackCaptureStatus.localTrackActive) {
                localTrackPaused = false
                mixer?.setGains(requestedMicrophoneGain, requestedMusicGain)
                PlaybackCaptureStatus.updateLocalTrack(
                    true, "Đang phát file nhạc qua Oboe • PCM 48 kHz"
                )
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RECORD_START) {
            startWavRecording()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RECORD_STOP) {
            stopWavRecording()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SET_GAINS) {
            val microphoneGain = intent.getFloatExtra(EXTRA_MIC_GAIN, requestedMicrophoneGain)
            val musicGain = intent.getFloatExtra(EXTRA_MUSIC_GAIN, requestedMusicGain)
            requestedMicrophoneGain = microphoneGain.coerceIn(0f, 2f)
            requestedMusicGain = musicGain.coerceIn(0f, 2f)
            mixer?.setGains(
                requestedMicrophoneGain,
                if (localTrackPaused) 0f else requestedMusicGain
            )
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SET_PITCH) {
            requestedPitchSemitones = intent.getFloatExtra(EXTRA_PITCH_SEMITONES, 0f).coerceIn(-12f, 12f)
            mixer?.setPitchSemitones(requestedPitchSemitones)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SET_DSP) {
            requestedDspSettings = readDspSettings(intent)
            mixer?.setDspSettings(requestedDspSettings)
            return START_NOT_STICKY
        }
        requestedMicrophoneGain = intent?.getFloatExtra(EXTRA_MIC_GAIN, 1.0f) ?: 1.0f
        requestedMusicGain = intent?.getFloatExtra(EXTRA_MUSIC_GAIN, 1.0f) ?: 1.0f
        requestedPitchSemitones = intent?.getFloatExtra(EXTRA_PITCH_SEMITONES, requestedPitchSemitones)?.coerceIn(-12f, 12f) ?: requestedPitchSemitones
        requestedDspSettings = intent?.let(::readDspSettings) ?: AudioDspSettings()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultData == null) {
            PlaybackCaptureStatus.update(false, "Thiếu dữ liệu cấp quyền MediaProjection")
            stopSelf()
            return START_NOT_STICKY
        }

        createNotificationChannel()
        try {
            val notification = buildNotification("Đang chuẩn bị thu âm thanh hệ thống")
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                }
                else -> startForeground(NOTIFICATION_ID, notification)
            }
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            startCapture(projection ?: error("MediaProjection không khả dụng"))
        } catch (error: Exception) {
            stopCapture(updateStatus = false)
            PlaybackCaptureStatus.update(
                false,
                "Không thể bắt đầu capture: ${error.message ?: "lỗi không xác định"}"
            )
            stopSelf()
        }

        return START_NOT_STICKY
    }

    /**
     * Decodes a user-selected local audio document on a worker thread and feeds
     * the shared Oboe mixer. The native microphone input stream remains active,
     * so the microphone and backing track are mixed through the same output path.
     */
    private fun startLocalTrack(uri: android.net.Uri, queuedUris: List<String>) {
        check(!running) { "Audio engine đang chạy; hãy dừng nguồn hiện tại trước" }
        check(
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        ) { "Cần quyền microphone để mở Oboe mixer" }

        val nativeMixer = OboeMixerEngine()
        val nativeResult = nativeMixer.start()
        check(nativeResult == 0) {
            nativeMixer.close()
            "Không khởi động được Oboe mixer (mã lỗi $nativeResult)"
        }
        nativeMixer.setGains(requestedMicrophoneGain, requestedMusicGain)
        nativeMixer.setPitchSemitones(requestedPitchSemitones)
        nativeMixer.setDspSettings(requestedDspSettings)
        mixer = nativeMixer
        localTrackPaused = false
        pendingSeekPositionMs.set(null)
        pendingNextTrack.set(false)
        pendingPreviousTrack.set(false)
        localTrackQueue.clear()
        playedTrackHistory.clear()
        queuedUris.forEach { localTrackQueue.offerLast(it) }
        PlaybackCaptureStatus.updatePreviousAvailability(false)
        PlaybackCaptureStatus.resetTrackProgress()
        PlaybackCaptureStatus.updateTrackIndex(0)
        running = true
        PlaybackCaptureStatus.updateLocalTrack(true, "Đang phát file nhạc qua Oboe • PCM 48 kHz")

        worker = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val resampler = Pcm16StereoResampler(SAMPLE_RATE)
            var currentUri: android.net.Uri? = uri
            try {
                while (running && currentUri != null) {
                    var hasDecoderFormat = false
                    var decoderFailure: Exception? = null
                    try {
                        MediaCodecTrackDecoder(this, currentUri).decode(
                            shouldContinue = { running && !pendingNextTrack.get() && !pendingPreviousTrack.get() },
                            onFormat = {
                                if (hasDecoderFormat && running && !pendingNextTrack.get()) {
                                    pushLocalTrackSamples(nativeMixer, resampler.flush())
                                }
                                resampler.reset()
                                hasDecoderFormat = true
                            },
                            onPcm = { pcm, format ->
                                while (
                                    running && localTrackPaused &&
                                    pendingSeekPositionMs.get() == null &&
                                    !pendingNextTrack.get() && !pendingPreviousTrack.get()
                                ) {
                                    try {
                                        Thread.sleep(10)
                                    } catch (_: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                        break
                                    }
                                }
                                if (running && !localTrackPaused && !pendingNextTrack.get() && !pendingPreviousTrack.get()) {
                                    val converted = resampler.convert(
                                        pcm, format.sampleRate, format.channelCount
                                    )
                                    pushLocalTrackSamples(nativeMixer, converted)
                                }
                            },
                            onProgress = { positionMs, durationMs ->
                                if (running && !pendingNextTrack.get() && !pendingPreviousTrack.get()) {
                                    PlaybackCaptureStatus.updateTrackProgress(positionMs, durationMs)
                                }
                            },
                            takeSeekRequest = { pendingSeekPositionMs.getAndSet(null) },
                            onSeekApplied = { positionMs ->
                                resampler.reset()
                                nativeMixer.flushPlaybackQueue()
                                PlaybackCaptureStatus.updateTrackProgress(
                                    positionMs, PlaybackCaptureStatus.localTrackDurationMs
                                )
                            }
                        )
                    } catch (error: Exception) {
                        decoderFailure = error
                    }

                    if (!running) break
                    val skipRequested = pendingNextTrack.getAndSet(false)
                    val previousRequested = pendingPreviousTrack.getAndSet(false)
                    val currentString = currentUri.toString()
                    val previousString = if (previousRequested) playedTrackHistory.pollLast() else null
                    val nextUri = if (previousString != null) {
                        localTrackQueue.addFirst(currentString)
                        android.net.Uri.parse(previousString)
                    } else {
                        localTrackQueue.pollFirst()?.let(android.net.Uri::parse)
                    }
                    if (decoderFailure != null && nextUri == null) {
                        throw decoderFailure
                    }
                    if (nextUri != null) {
                        if (!previousRequested) {
                            playedTrackHistory.addLast(currentString)
                            while (playedTrackHistory.size > 50) playedTrackHistory.pollFirst()
                        }
                        PlaybackCaptureStatus.updatePreviousAvailability(playedTrackHistory.isNotEmpty())
                        val nextTrackIndex = (PlaybackCaptureStatus.localTrackIndex + if (previousRequested) -1 else 1).coerceAtLeast(0)
                        if (skipRequested || previousRequested || decoderFailure != null) {
                            nativeMixer.flushPlaybackQueue()
                        } else {
                            pushLocalTrackSamples(nativeMixer, resampler.flush())
                        }
                        resampler.reset()
                        pendingSeekPositionMs.set(null)
                        PlaybackCaptureStatus.resetTrackProgress()
                        PlaybackCaptureStatus.updateTrackIndex(nextTrackIndex)
                        PlaybackCaptureStatus.updateLocalTrack(
                            true,
                            when {
                                localTrackPaused -> "Đã chuyển bài • nhạc vẫn tạm dừng"
                                decoderFailure != null -> "Bài trước bị lỗi • đang chuyển bài tiếp theo"
                                previousRequested -> "Đang quay lại bài trước"
                                skipRequested -> "Đang chuyển sang bài tiếp theo"
                                else -> "Đang tự động phát bài tiếp theo"
                            },
                            pausedNow = localTrackPaused
                        )
                        currentUri = nextUri
                    } else {
                        if (!skipRequested) {
                            pushLocalTrackSamples(nativeMixer, resampler.flush())
                            PlaybackCaptureStatus.updateTrackProgress(
                                PlaybackCaptureStatus.localTrackDurationMs,
                                PlaybackCaptureStatus.localTrackDurationMs
                            )
                        }
                        PlaybackCaptureStatus.updateLocalTrack(
                            false,
                            if (decoderFailure != null) {
                                "Lỗi giải mã/phát nhạc: ${decoderFailure.message ?: "không xác định"}"
                            } else if (skipRequested) {
                                "Đã hết bài trong hàng đợi"
                            } else {
                                "Đã phát hết playlist"
                            }
                        )
                        currentUri = null
                    }
                }
            } catch (error: Exception) {
                if (running) {
                    PlaybackCaptureStatus.updateLocalTrack(
                        false,
                        "Lỗi giải mã/phát nhạc: ${error.message ?: "không xác định"}"
                    )
                }
            } finally {
                running = false
                localTrackPaused = false
                pendingNextTrack.set(false)
                pendingPreviousTrack.set(false)
                localTrackQueue.clear()
                playedTrackHistory.clear()
                PlaybackCaptureStatus.updatePreviousAvailability(false)
                PlaybackCaptureStatus.updateLocalTrack(false, PlaybackCaptureStatus.message)
                stopWavRecording()
                worker = null
                stopSelf()
            }
        }, "LiveStudio-LocalTrack").apply { start() }
    }

    /**
     * Back-pressures the decoder worker when the bounded native ring is full.
     * This prevents fast MediaCodec decoding from overflowing and dropping the
     * backing track; waiting never occurs on the Oboe real-time callback.
     */
    private fun pushLocalTrackSamples(
        targetMixer: OboeMixerEngine,
        samples: ShortArray
    ) {
        var offset = 0
        while (
            offset < samples.size && running &&
            pendingSeekPositionMs.get() == null && !pendingNextTrack.get() && !pendingPreviousTrack.get()
        ) {
            val end = (offset + 2048).coerceAtMost(samples.size)
            val chunk = samples.copyOfRange(offset, end)
            val accepted = targetMixer.pushPlaybackPcm16(chunk, chunk.size)
            if (accepted > 0) {
                offset += accepted
            } else {
                try {
                    Thread.sleep(2)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun startCapture(mediaProjection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            error("Playback capture yêu cầu Android 10 trở lên")
        }
        check(!running) { "Playback capture đang chạy" }

        check(
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        ) { "Quyền microphone đã bị thu hồi; hãy cấp lại quyền RECORD_AUDIO" }

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        check(minimum > 0) { "Thiết bị không hỗ trợ PCM stereo 48 kHz" }

        val audioRecord = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(minimum * 4)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()

        recorder = audioRecord
        check(audioRecord.state == AudioRecord.STATE_INITIALIZED) {
            "Không khởi tạo được playback AudioRecord"
        }

        val nativeMixer = OboeMixerEngine()
        val nativeResult = nativeMixer.start()
        check(nativeResult == 0) {
            nativeMixer.close()
            "Không khởi động được Oboe mixer (mã lỗi $nativeResult)"
        }
        nativeMixer.setGains(requestedMicrophoneGain, requestedMusicGain)
        nativeMixer.setPitchSemitones(requestedPitchSemitones)
        nativeMixer.setDspSettings(requestedDspSettings)
        mixer = nativeMixer

        projection = mediaProjection
        mediaProjection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    stopCapture(stopProjection = false, updateStatus = false)
                    PlaybackCaptureStatus.update(false, "Quyền thu âm thanh hệ thống đã kết thúc")
                    stopSelf()
                }
            },
            android.os.Handler(mainLooper)
        )

        running = true
        audioRecord.startRecording()
        PlaybackCaptureStatus.update(true, "Đang chờ tín hiệu playback PCM 48 kHz…")

        worker = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val samples = ShortArray(FRAMES_PER_READ * CHANNELS)
            var lastReport = 0L
            var droppedSamples = 0L
            try {
                while (running) {
                    val count = audioRecord.read(
                        samples, 0, samples.size, AudioRecord.READ_BLOCKING
                    )
                    if (count > 0) {
                        // Keep interleaved stereo frames aligned; discard a possible
                        // incomplete trailing channel sample rather than shifting L/R.
                        val stereoSampleCount = count - (count % CHANNELS)
                        var accepted = 0
                        var offset = 0
                        val targetMixer = mixer
                        // AudioRecord is a real-time producer too: if the bounded
                        // Oboe ring is temporarily full, retry the exact remainder
                        // instead of silently dropping the tail of this read.
                        while (offset < stereoSampleCount && running && targetMixer != null) {
                            val remainingCount = stereoSampleCount - offset
                            val remaining = if (offset == 0 && remainingCount == samples.size) {
                                samples
                            } else {
                                samples.copyOfRange(offset, stereoSampleCount)
                            }
                            val written = targetMixer.pushPlaybackPcm16(remaining, remainingCount)
                            if (written > 0) {
                                offset += written
                                accepted += written
                            } else {
                                try {
                                    Thread.sleep(2)
                                } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    break
                                }
                            }
                        }
                        droppedSamples += (count - accepted).coerceAtLeast(0)
                        var sumSquares = 0.0
                        var peak = 0
                        for (index in 0 until stereoSampleCount) {
                            val sample = samples[index].toInt()
                            val magnitude = kotlin.math.abs(sample)
                            if (magnitude > peak) peak = magnitude
                            sumSquares += sample.toDouble() * sample.toDouble()
                        }
                        val rms = if (stereoSampleCount > 0) {
                            sqrt(sumSquares / stereoSampleCount) / 32768.0
                        } else {
                            0.0
                        }
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastReport >= REPORT_INTERVAL_MS) {
                            val dbfs = if (rms > 0.000001) {
                                20.0 * kotlin.math.log10(rms)
                            } else {
                                -120.0
                            }
                            val signal = if (peak > 0) "Có tín hiệu" else "Chưa có tín hiệu"
                            PlaybackCaptureStatus.update(
                                true,
                                "$signal • RMS ${"%.1f".format(dbfs)} dBFS • Peak $peak • Drop $droppedSamples"
                            )
                            lastReport = now
                        }
                    } else if (count < 0) {
                        error("Playback capture read lỗi: $count")
                    }
                }
            } catch (error: Exception) {
                if (running) {
                    PlaybackCaptureStatus.update(
                        false,
                        "Playback capture lỗi: ${error.message ?: "không xác định"}"
                    )
                }
                stopSelf()
            } finally {
                running = false
                releaseRecorder()
            }
        }, "LiveStudio-PlaybackCapture").apply {
            start()
        }
    }

    private fun stopCapture(
        stopProjection: Boolean = true,
        updateStatus: Boolean = true
    ) {
        stopWavRecording()
        running = false
        localTrackPaused = false
        pendingSeekPositionMs.set(null)
        pendingNextTrack.set(false)
        localTrackQueue.clear()
        try { recorder?.stop() } catch (_: Exception) { }
        val captureThread = worker
        val currentMixer = mixer
        mixer = null
        if (captureThread != null && captureThread !== Thread.currentThread()) {
            try { captureThread.join(500) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (captureThread?.isAlive == true && captureThread !== Thread.currentThread()) {
            // A MediaCodec/AudioRecord worker can outlive the short main-thread
            // shutdown wait. Keep the native mixer alive until that worker has
            // exited; closing it early can race a final PCM push or WAV drain.
            Thread({
                var interrupted = false
                while (captureThread.isAlive) {
                    try {
                        captureThread.join()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                try { currentMixer?.close() } catch (_: Exception) { }
                if (interrupted) Thread.currentThread().interrupt()
            }, "LiveStudio-AudioShutdown").apply {
                isDaemon = true
                start()
            }
        } else {
            releaseRecorder()
            try { currentMixer?.close() } catch (_: Exception) { }
        }
        val currentProjection = projection
        projection = null
        if (stopProjection) {
            try { currentProjection?.stop() } catch (_: Exception) { }
        }
        if (updateStatus) {
            PlaybackCaptureStatus.update(false, "Đã dừng audio engine")
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun startWavRecording() {
        val currentMixer = mixer
        if (!running || currentMixer == null) {
            PlaybackCaptureStatus.updateRecording(false, "Bật nguồn âm thanh (nhạc nền hoặc System Audio) trước khi thu WAV")
            return
        }
        if (recordingRequested || recordingWorker?.isAlive == true) return

        val directory = getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC)
            ?: java.io.File(filesDir, "Music")
        val stamp = java.text.SimpleDateFormat(
            "yyyyMMdd_HHmmss_SSS", java.util.Locale.US
        ).format(java.util.Date())
        val file = java.io.File(directory, "LiveStudio/LiveStudio_$stamp.wav")

        try {
            val writer = WavFileWriter(file)
            recordingRequested = true
            currentMixer.setRecordingEnabled(true)
            PlaybackCaptureStatus.updateRecording(true, "ĐANG THU MASTER • WAV 48 kHz / Stereo")
            recordingWorker = Thread({
                val samples = FloatArray(RECORD_READ_SAMPLES)
                var totalSamples = 0L
                var failure: String? = null
                try {
                    while (recordingRequested) {
                        val count = currentMixer.readRecordedMaster(samples)
                        if (count > 0) {
                            writer.writeFloatPcm(samples, count)
                            totalSamples += count
                        } else {
                            try { Thread.sleep(4) } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                break
                            }
                        }
                    }
                    while (true) {
                        val count = currentMixer.readRecordedMaster(samples)
                        if (count <= 0) break
                        writer.writeFloatPcm(samples, count)
                        totalSamples += count
                    }
                } catch (error: Exception) {
                    failure = error.message ?: "lỗi ghi WAV"
                } finally {
                    currentMixer.setRecordingEnabled(false)
                    try { writer.close() } catch (error: Exception) {
                        if (failure == null) failure = error.message ?: "không hoàn tất được WAV"
                    }
                    recordingRequested = false
                    recordingWorker = null
                    val droppedSamples = currentMixer.getRecordingDroppedSamples()
                    val overrunNote = if (droppedSamples > 0) {
                        " • cảnh báo: mất $droppedSamples sample do buffer đầy"
                    } else {
                        ""
                    }
                    val result = failure?.let { "Lỗi ghi WAV: $it" }
                        ?: "Đã lưu WAV • ${totalSamples / 2} frames$overrunNote • ${file.absolutePath}"
                    PlaybackCaptureStatus.updateRecording(false, result)
                }
            }, "LiveStudio-WavWriter").apply { start() }
        } catch (error: Exception) {
            recordingRequested = false
            currentMixer.setRecordingEnabled(false)
            PlaybackCaptureStatus.updateRecording(
                false, "Không tạo được file WAV: ${error.message ?: "lỗi không xác định"}"
            )
        }
    }

    private fun stopWavRecording() {
        val currentMixer = mixer
        recordingRequested = false
        currentMixer?.setRecordingEnabled(false)
        val thread = recordingWorker
        if (thread != null && thread !== Thread.currentThread()) {
            try { thread.join() } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun releaseRecorder() {
        val current = recorder
        recorder = null
        try { current?.release() } catch (_: Exception) { }
        worker = null
    }

    override fun onDestroy() {
        // Preserve an already-reported failure, but never leave the UI showing
        // an active capture after Android destroys this foreground service.
        val wasActive = PlaybackCaptureStatus.active
        stopCapture(updateStatus = false)
        if (wasActive) {
            PlaybackCaptureStatus.update(false, "Playback capture service đã kết thúc")
        }
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Live Studio playback capture",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("LIVE STUDIO 3.1")
            .setContentText(text)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    companion object {
        private const val CHANNEL_ID = "live_studio_playback_capture"
        private const val NOTIFICATION_ID = 3102
        private const val ACTION_START = "com.huydayy.livestudio.CAPTURE_START"
        private const val ACTION_LOCAL_TRACK_START = "com.huydayy.livestudio.LOCAL_TRACK_START"
        private const val ACTION_LOCAL_TRACK_PAUSE = "com.huydayy.livestudio.LOCAL_TRACK_PAUSE"
        private const val ACTION_LOCAL_TRACK_RESUME = "com.huydayy.livestudio.LOCAL_TRACK_RESUME"
        private const val ACTION_LOCAL_TRACK_SEEK = "com.huydayy.livestudio.LOCAL_TRACK_SEEK"
        private const val ACTION_LOCAL_TRACK_NEXT = "com.huydayy.livestudio.LOCAL_TRACK_NEXT"
        private const val ACTION_LOCAL_TRACK_PREVIOUS = "com.huydayy.livestudio.LOCAL_TRACK_PREVIOUS"
        private const val EXTRA_LOCAL_TRACK_URI = "local_track_uri"
        private const val EXTRA_QUEUE_TRACK_URIS = "local_track_queue_uris"
        private const val EXTRA_SEEK_POSITION_MS = "local_track_seek_position_ms"
        private const val ACTION_STOP = "com.huydayy.livestudio.CAPTURE_STOP"
        private const val ACTION_SET_GAINS = "com.huydayy.livestudio.CAPTURE_SET_GAINS"
        private const val ACTION_SET_DSP = "com.huydayy.livestudio.CAPTURE_SET_DSP"
        private const val ACTION_SET_PITCH = "com.huydayy.livestudio.CAPTURE_SET_PITCH"
        private const val ACTION_RECORD_START = "com.huydayy.livestudio.CAPTURE_RECORD_START"
        private const val ACTION_RECORD_STOP = "com.huydayy.livestudio.CAPTURE_RECORD_STOP"
        private const val EXTRA_DSP_ENABLED = "mixer_dsp_enabled"
        private const val EXTRA_DSP_LOW = "mixer_dsp_low"
        private const val EXTRA_DSP_MID = "mixer_dsp_mid"
        private const val EXTRA_DSP_HIGH = "mixer_dsp_high"
        private const val EXTRA_DSP_GATE = "mixer_dsp_gate"
        private const val EXTRA_DSP_COMPRESSOR = "mixer_dsp_compressor"
        private const val EXTRA_DSP_RATIO = "mixer_dsp_ratio"
        private const val EXTRA_DSP_DE_ESSER = "mixer_dsp_de_esser"
        private const val EXTRA_DSP_ECHO_MIX = "mixer_dsp_echo_mix"
        private const val EXTRA_DSP_REVERB_MIX = "mixer_dsp_reverb_mix"
        private const val EXTRA_DSP_ECHO_DELAY = "mixer_dsp_echo_delay"
        private const val EXTRA_MIC_GAIN = "mixer_microphone_gain"
        private const val EXTRA_MUSIC_GAIN = "mixer_music_gain"
        private const val EXTRA_PITCH_SEMITONES = "mixer_pitch_semitones"
        private const val EXTRA_RESULT_CODE = "projection_result_code"
        private const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val FRAMES_PER_READ = 480
        private const val RECORD_READ_SAMPLES = 4096
        private const val REPORT_INTERVAL_MS = 500L

        private fun putDspSettings(intent: Intent, settings: AudioDspSettings) {
            intent.putExtra(EXTRA_DSP_ENABLED, settings.enabled)
                .putExtra(EXTRA_DSP_LOW, settings.lowGainDb)
                .putExtra(EXTRA_DSP_MID, settings.midGainDb)
                .putExtra(EXTRA_DSP_HIGH, settings.highGainDb)
                .putExtra(EXTRA_DSP_GATE, settings.gateThresholdDb)
                .putExtra(EXTRA_DSP_COMPRESSOR, settings.compressorThresholdDb)
                .putExtra(EXTRA_DSP_RATIO, settings.compressorRatio)
                .putExtra(EXTRA_DSP_DE_ESSER, settings.deEsserAmount)
                .putExtra(EXTRA_DSP_ECHO_MIX, settings.echoMix)
                .putExtra(EXTRA_DSP_REVERB_MIX, settings.reverbMix)
                .putExtra(EXTRA_DSP_ECHO_DELAY, settings.echoDelayMs)
        }

        private fun readDspSettings(intent: Intent): AudioDspSettings = AudioDspSettings(
            enabled = intent.getBooleanExtra(EXTRA_DSP_ENABLED, false),
            lowGainDb = intent.getFloatExtra(EXTRA_DSP_LOW, 0f),
            midGainDb = intent.getFloatExtra(EXTRA_DSP_MID, 0f),
            highGainDb = intent.getFloatExtra(EXTRA_DSP_HIGH, 0f),
            gateThresholdDb = intent.getFloatExtra(EXTRA_DSP_GATE, -60f),
            compressorThresholdDb = intent.getFloatExtra(EXTRA_DSP_COMPRESSOR, -18f),
            compressorRatio = intent.getFloatExtra(EXTRA_DSP_RATIO, 2f),
            deEsserAmount = intent.getFloatExtra(EXTRA_DSP_DE_ESSER, 0f),
            echoMix = intent.getFloatExtra(EXTRA_DSP_ECHO_MIX, 0f),
            reverbMix = intent.getFloatExtra(EXTRA_DSP_REVERB_MIX, 0f),
            echoDelayMs = intent.getFloatExtra(EXTRA_DSP_ECHO_DELAY, 240f)
        )

        fun start(
            context: Context,
            resultCode: Int,
            data: Intent,
            microphoneGain: Float = 1.0f,
            musicGain: Float = 1.0f,
            pitchSemitones: Float = 0f,
            dspSettings: AudioDspSettings = AudioDspSettings()
        ) {
            val intent = Intent(context, PlaybackCaptureService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
                .putExtra(EXTRA_MIC_GAIN, microphoneGain)
                .putExtra(EXTRA_MUSIC_GAIN, musicGain)
                .putExtra(EXTRA_PITCH_SEMITONES, pitchSemitones.coerceIn(-12f, 12f))
            putDspSettings(intent, dspSettings)
            ContextCompat.startForegroundService(context, intent)
        }

        fun playLocalTrack(
            context: Context,
            uri: android.net.Uri,
            microphoneGain: Float = 1.0f,
            musicGain: Float = 1.0f,
            pitchSemitones: Float = 0f,
            dspSettings: AudioDspSettings = AudioDspSettings(),
            queueUris: List<android.net.Uri> = emptyList()
        ) {
            val intent = Intent(context, PlaybackCaptureService::class.java)
                .setAction(ACTION_LOCAL_TRACK_START)
                .putExtra(EXTRA_LOCAL_TRACK_URI, uri.toString())
                .putStringArrayListExtra(
                    EXTRA_QUEUE_TRACK_URIS,
                    ArrayList(queueUris.map { it.toString() })
                )
                .putExtra(EXTRA_MIC_GAIN, microphoneGain.coerceIn(0f, 2f))
                .putExtra(EXTRA_MUSIC_GAIN, musicGain.coerceIn(0f, 2f))
                .putExtra(EXTRA_PITCH_SEMITONES, pitchSemitones.coerceIn(-12f, 12f))
            putDspSettings(intent, dspSettings)
            ContextCompat.startForegroundService(context, intent)
        }

        fun pauseLocalTrack(context: Context) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_LOCAL_TRACK_PAUSE)
            )
        }

        fun resumeLocalTrack(context: Context) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_LOCAL_TRACK_RESUME)
            )
        }

        fun nextLocalTrack(context: Context) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_LOCAL_TRACK_NEXT)
            )
        }

        fun previousLocalTrack(context: Context) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_LOCAL_TRACK_PREVIOUS)
            )
        }

        fun seekLocalTrack(context: Context, positionMs: Long) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_LOCAL_TRACK_SEEK)
                    .putExtra(EXTRA_SEEK_POSITION_MS, positionMs.coerceAtLeast(0L))
            )
        }

        fun setMixerGains(context: Context, microphoneGain: Float, musicGain: Float) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_SET_GAINS)
                    .putExtra(EXTRA_MIC_GAIN, microphoneGain.coerceIn(0f, 2f))
                    .putExtra(EXTRA_MUSIC_GAIN, musicGain.coerceIn(0f, 2f))
            )
        }

        fun setPitchSemitones(context: Context, semitones: Float) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_SET_PITCH)
                    .putExtra(EXTRA_PITCH_SEMITONES, semitones.coerceIn(-12f, 12f))
            )
        }

        fun setDspSettings(context: Context, settings: AudioDspSettings) {
            val intent = Intent(context, PlaybackCaptureService::class.java)
                .setAction(ACTION_SET_DSP)
            putDspSettings(intent, settings)
            context.startService(intent)
        }

        fun startRecording(context: Context) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_RECORD_START)
            )
        }

        fun stopRecording(context: Context) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_RECORD_STOP)
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, PlaybackCaptureService::class.java)
                    .setAction(ACTION_STOP)
            )
        }
    }
}
