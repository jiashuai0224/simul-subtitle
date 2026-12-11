package io.github.korenkrita.simulsub.domain

/**
 * One timestamped PCM frame from a platform audio-capture adapter.
 * The Gemini engine accepts only 16 kHz, mono, signed 16-bit little-endian PCM.
 */
data class PcmAudioFrame(
    val pcm16kMono: ByteArray,
    val captureTimestampMs: Long,
    val sampleRateHz: Int = 16_000,
    val channelCount: Int = 1,
) {
    init {
        require(pcm16kMono.isNotEmpty())
        require(captureTimestampMs >= 0)
        require(sampleRateHz > 0)
        require(channelCount > 0)
        require(pcm16kMono.size % (2 * channelCount) == 0)
    }

    fun isGeminiReady(): Boolean = sampleRateHz == 16_000 && channelCount == 1
}
