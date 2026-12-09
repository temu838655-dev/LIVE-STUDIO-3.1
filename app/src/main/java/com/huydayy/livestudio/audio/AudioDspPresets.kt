package com.huydayy.livestudio.audio

/**
 * Conservative starting points for common vocal-monitoring use cases.
 * These are starting presets, not substitutes for calibration to a mic/room.
 */
data class AudioDspPreset(
    val id: String,
    val title: String,
    val description: String,
    val settings: AudioDspSettings
)

object AudioDspPresets {
    val all: List<AudioDspPreset> = listOf(
        AudioDspPreset(
            id = "clean",
            title = "Clean",
            description = "Giọng tự nhiên, rõ lời",
            settings = AudioDspSettings(
                enabled = true,
                lowGainDb = -1f,
                midGainDb = 2f,
                highGainDb = 0f,
                gateThresholdDb = -60f,
                compressorThresholdDb = -18f,
                compressorRatio = 2.5f,
                deEsserAmount = 0.2f
            )
        ),
        AudioDspPreset(
            id = "warm",
            title = "Warm",
            description = "Giọng dày và ấm",
            settings = AudioDspSettings(
                enabled = true,
                lowGainDb = 2f,
                midGainDb = 1f,
                highGainDb = -2f,
                gateThresholdDb = -62f,
                compressorThresholdDb = -20f,
                compressorRatio = 3f,
                deEsserAmount = 0.15f
            )
        ),
        AudioDspPreset(
            id = "stream",
            title = "Stream",
            description = "Giọng nổi bật khi phát trực tiếp",
            settings = AudioDspSettings(
                enabled = true,
                lowGainDb = 0f,
                midGainDb = 2f,
                highGainDb = 2f,
                gateThresholdDb = -56f,
                compressorThresholdDb = -16f,
                compressorRatio = 3.5f,
                deEsserAmount = 0.3f
            )
        )
    )
}
