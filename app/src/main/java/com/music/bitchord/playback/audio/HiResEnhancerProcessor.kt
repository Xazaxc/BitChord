package com.music.bitchord.playback.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Silent 32-bit float software audio enhancer for lossy / standard-tier streams
 * (e.g., Spotify-matched or standard Opus/AAC streams).
 *
 * Restores subtle high-frequency air (>10 kHz), vocal/instrument presence, and
 * micro-dynamic warmth without harshness or clipping. Automatically self-bypasses
 * when a verified lossless stream is playing or when bit-perfect output is active.
 */
class HiResEnhancerProcessor : FloatAudioProcessor {

    /** Enabled only when explicitly activated for lossy/standard streams; off by default so an idle DspChain stays bit-exact. */
    @Volatile
    var enabled: Boolean = false

    /** Set true while playing a verified lossless stream so bit-exact audio stays untouched. */
    @Volatile
    var bypassForLossless: Boolean = false

    private var sampleRate = 48_000
    private var channelCount = 2

    // High-shelf filter state (~10.5 kHz gentle air boost) per channel
    private var hsX1 = FloatArray(0)
    private var hsX2 = FloatArray(0)
    private var hsY1 = FloatArray(0)
    private var hsY2 = FloatArray(0)

    private var b0 = 1f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f

    override fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8_000)
        this.channelCount = channelCount.coerceAtLeast(1)
        hsX1 = FloatArray(this.channelCount)
        hsX2 = FloatArray(this.channelCount)
        hsY1 = FloatArray(this.channelCount)
        hsY2 = FloatArray(this.channelCount)
        computeHighShelf(freqHz = 10_500.0, gainDb = 2.2, q = 0.707)
    }

    override fun process(block: AudioBlock) {
        if (!enabled || bypassForLossless || block.frameCount == 0 || channelCount <= 0) return

        val data = block.samples
        val frames = block.frameCount
        val chCount = channelCount
        var idx = 0

        for (frame in 0 until frames) {
            for (ch in 0 until chCount) {
                val x0 = data[idx]

                // 1. Subtle high-frequency air restoration shelf
                val y0 = b0 * x0 + b1 * hsX1[ch] + b2 * hsX2[ch] - a1 * hsY1[ch] - a2 * hsY2[ch]
                hsX2[ch] = hsX1[ch]
                hsX1[ch] = x0
                hsY2[ch] = hsY1[ch]
                hsY1[ch] = y0

                // 2. Continuous C1-smooth soft-knee peak guard (zero step discontinuity)
                val absY = kotlin.math.abs(y0)
                val threshold = 0.90f
                data[idx] = if (absY > threshold) {
                    val excess = (absY - threshold) / (1f - threshold)
                    val shaped = threshold + (1f - threshold) * tanh(excess.toDouble()).toFloat()
                    if (y0 >= 0f) shaped else -shaped
                } else {
                    y0
                }
                idx++
            }
        }
    }

    override fun flush() {
        hsX1.fill(0f)
        hsX2.fill(0f)
        hsY1.fill(0f)
        hsY2.fill(0f)
    }

    override fun reset() {
        hsX1 = FloatArray(0)
        hsX2 = FloatArray(0)
        hsY1 = FloatArray(0)
        hsY2 = FloatArray(0)
    }

    private fun computeHighShelf(freqHz: Double, gainDb: Double, q: Double) {
        if (freqHz >= sampleRate * 0.48) {
            b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f
            return
        }
        val a = Math.pow(10.0, gainDb / 40.0)
        val w0 = 2.0 * PI * freqHz / sampleRate
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * q)
        val sqrtA2Alpha = 2.0 * kotlin.math.sqrt(a) * alpha

        val a0 = (a + 1.0) - (a - 1.0) * cosW0 + sqrtA2Alpha
        b0 = ((a * ((a + 1.0) + (a - 1.0) * cosW0 + sqrtA2Alpha)) / a0).toFloat()
        b1 = ((-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)) / a0).toFloat()
        b2 = ((a * ((a + 1.0) + (a - 1.0) * cosW0 - sqrtA2Alpha)) / a0).toFloat()
        a1 = ((2.0 * ((a - 1.0) - (a + 1.0) * cosW0)) / a0).toFloat()
        a2 = (((a + 1.0) - (a - 1.0) * cosW0 - sqrtA2Alpha) / a0).toFloat()
    }
}
