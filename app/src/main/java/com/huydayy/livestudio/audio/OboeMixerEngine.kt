package com.huydayy.livestudio.audio

/**
 * JNI facade for the low-latency Oboe mixer.
 *
 * The native callback performs no allocations, locks, logging, or JNI calls.
 * Playback PCM is submitted from the capture worker, not from the audio callback.
 */
class OboeMixerEngine : AutoCloseable {
    private var handle: Long = nativeCreate()

    val isCreated: Boolean
        get() = handle != 0L

    @Synchronized
    fun start(): Int {
        check(handle != 0L) { "Oboe mixer đã được giải phóng" }
        return nativeStart(handle)
    }

    @Synchronized
    fun stop() {
        if (handle != 0L) nativeStop(handle)
    }

    @Synchronized
    fun setGains(microphone: Float, music: Float) {
        if (handle != 0L) nativeSetGains(handle, microphone, music)
    }

    @Synchronized
    fun setPitchSemitones(semitones: Float) {
        if (handle != 0L) nativeSetPitchSemitones(handle, semitones.coerceIn(-12f, 12f))
    }

    @Synchronized
    fun setDspSettings(settings: AudioDspSettings) {
        if (handle != 0L) {
            nativeSetDspSettings(
                handle, settings.enabled, settings.lowGainDb, settings.midGainDb,
                settings.highGainDb, settings.gateThresholdDb,
                settings.compressorThresholdDb, settings.compressorRatio,
                settings.deEsserAmount, settings.echoMix, settings.reverbMix,
                settings.echoDelayMs
            )
        }
    }

    @Synchronized
    fun setRecordingEnabled(enabled: Boolean) {
        if (handle != 0L) nativeSetRecordingEnabled(handle, enabled)
    }

    @Synchronized
    fun getRecordingDroppedSamples(): Int {
        return if (handle != 0L) nativeGetRecordingDroppedSamples(handle) else 0
    }

    @Synchronized
    fun readRecordedMaster(destination: FloatArray, maxSamples: Int = destination.size): Int {
        if (handle == 0L || maxSamples <= 0) return 0
        return nativeReadRecordedMaster(handle, destination, maxSamples.coerceAtMost(destination.size))
    }

    @Synchronized
    fun flushPlaybackQueue() {
        if (handle != 0L) nativeFlushPlaybackQueue(handle)
    }

    @Synchronized
    fun pushPlaybackPcm16(interleavedStereo: ShortArray, sampleCount: Int = interleavedStereo.size): Int {
        if (handle == 0L || sampleCount <= 0) return 0
        return nativePushPlaybackPcm16(handle, interleavedStereo, sampleCount)
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeStart(handle: Long): Int
    private external fun nativeStop(handle: Long)
    private external fun nativeSetGains(handle: Long, microphone: Float, music: Float)
    private external fun nativeSetPitchSemitones(handle: Long, semitones: Float)
    private external fun nativeSetDspSettings(
        handle: Long,
        enabled: Boolean,
        lowDb: Float,
        midDb: Float,
        highDb: Float,
        gateDb: Float,
        compressorDb: Float,
        ratio: Float,
        deEsser: Float,
        echoMix: Float,
        reverbMix: Float,
        echoDelayMs: Float
    )
    private external fun nativeSetRecordingEnabled(handle: Long, enabled: Boolean)
    private external fun nativeGetRecordingDroppedSamples(handle: Long): Int
    private external fun nativeReadRecordedMaster(
        handle: Long,
        destination: FloatArray,
        maxSamples: Int
    ): Int
    private external fun nativeFlushPlaybackQueue(handle: Long)
    private external fun nativePushPlaybackPcm16(
        handle: Long,
        pcm: ShortArray,
        sampleCount: Int
    ): Int
    private external fun nativeDestroy(handle: Long)

    companion object {
        init {
            System.loadLibrary("live_studio_audio")
        }
    }
}
