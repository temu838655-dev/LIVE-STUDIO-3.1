package com.huydayy.livestudio.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat
import kotlin.math.max

/**
 * Basic microphone monitor for in-app testing.
 *
 * This is not a system-wide microphone replacement. Android does not allow an
 * ordinary app to inject processed microphone audio into every other app.
 * Use headphones to avoid acoustic feedback while monitoring.
 */
class AudioMonitorEngine(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var running = false

    @Volatile
    private var recorder: AudioRecord? = null

    @Volatile
    private var player: AudioTrack? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var stateListener: ((String) -> Unit)? = null

    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var focusRequest: android.media.AudioFocusRequest? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private val dspProcessor = AudioDspProcessor(sampleRate = 48_000)

    fun updateDspSettings(settings: AudioDspSettings) {
        dspProcessor.settings = settings
    }

    fun start(onState: (String) -> Unit) {
        if (running || worker?.isAlive == true) return
        stateListener = onState
        running = true
        publish("Đang khởi động microphone…")
        worker = Thread({ runMonitor() }, "LiveStudio-AudioMonitor").apply {
            priority = Process.THREAD_PRIORITY_AUDIO
            start()
        }
    }

    fun stop() {
        if (!running && worker == null) return
        running = false
        try {
            recorder?.stop()
        } catch (_: IllegalStateException) {
            // The capture thread may not have started recording yet.
        }
        try {
            player?.pause()
            player?.flush()
        } catch (_: IllegalStateException) {
            // The playback thread may already be releasing the track.
        }
        publish("Đã dừng nghe thử")
    }

    @SuppressLint("MissingPermission")
    private fun runMonitor() {
        var focusGranted = false
        var modeChanged = false
        try {
            check(
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
            ) { "Ứng dụng chưa được cấp quyền microphone." }

            val sampleRate = 48_000
            val inputMin = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val outputMin = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            check(inputMin > 0 && outputMin > 0) {
                "Thiết bị không hỗ trợ cấu hình âm thanh 48 kHz."
            }

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val audioFormat = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()

            val focus = android.media.AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            )
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener { change ->
                    if (change <= AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        stop()
                    }
                }
                .build()
            focusRequest = focus
            focusGranted = audioManager.requestAudioFocus(focus) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            check(focusGranted) { "Không lấy được quyền ưu tiên âm thanh." }

            previousAudioMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            modeChanged = true

            val inputBuffer = max(inputMin * 2, sampleRate / 5)
            val outputBuffer = max(outputMin * 2, sampleRate / 5)

            val input = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(inputBuffer)
                .build()
            check(input.state == AudioRecord.STATE_INITIALIZED) {
                "Không thể khởi tạo microphone."
            }
            recorder = input

            val outputFormat = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val output = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(outputFormat)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(outputBuffer)
                .build()
            check(output.state == AudioTrack.STATE_INITIALIZED) {
                "Không thể khởi tạo đầu ra âm thanh."
            }
            player = output

            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(input.audioSessionId)?.apply {
                    enabled = true
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(input.audioSessionId)?.apply {
                    enabled = true
                }
            }

            input.startRecording()
            output.play()
            publish("Đang nghe thử")
            val pcm = ShortArray(480)

            while (running) {
                val count = input.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (count > 0) {
                    dspProcessor.process(pcm, count)
                    var written = 0
                    while (running && written < count) {
                        val result = output.write(
                            pcm,
                            written,
                            count - written,
                            AudioTrack.WRITE_BLOCKING
                        )
                        if (result < 0) {
                            error("Lỗi phát âm thanh: $result")
                        }
                        written += result
                    }
                } else if (count < 0 && count != AudioRecord.ERROR_INVALID_OPERATION) {
                    error("Lỗi thu microphone: $count")
                }
            }
        } catch (error: Exception) {
            if (running) publish("Lỗi âm thanh: ${error.message ?: "không xác định"}")
        } finally {
            running = false
            releaseAudioObjects()
            if (focusGranted) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            }
            focusRequest = null
            if (modeChanged) {
                try {
                    audioManager.mode = previousAudioMode
                } catch (_: Exception) {
                    // Audio mode may no longer be available during shutdown.
                }
            }
            worker = null
        }
    }

    private fun releaseAudioObjects() {
        try { recorder?.stop() } catch (_: Exception) { }
        try { player?.stop() } catch (_: Exception) { }
        try { echoCanceler?.release() } catch (_: Exception) { }
        try { noiseSuppressor?.release() } catch (_: Exception) { }
        try { recorder?.release() } catch (_: Exception) { }
        try { player?.release() } catch (_: Exception) { }
        recorder = null
        player = null
        echoCanceler = null
        noiseSuppressor = null
    }

    private fun publish(message: String) {
        mainHandler.post { stateListener?.invoke(message) }
    }
}
