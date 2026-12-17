package com.music.bitchord.data.sources

/**
 * Verifies whether a stream and its playback output path are genuinely lossless
 * rather than a lossy transcode or upsampled container.
 */
object LosslessVerifier {

    enum class Verdict {
        /** Verified lossless codec + realistic lossless byte rate + bit-exact/lossless output path. */
        TRUE_LOSSLESS,

        /** Verified lossless hi-res (> 48 kHz or > 16-bit) + lossless output path. */
        HI_RES_LOSSLESS,

        /** Lossless container/codec, but byte rate or output path cannot guarantee bit-exact delivery. */
        UNVERIFIED_OR_REENCODED,

        /** Stream claims lossless codec, but file size / byte rate is too low to be genuine lossless music. */
        SUSPECT_TRANSCODE,

        /** Lossy codec (e.g. Opus, AAC, MP3, Dolby Atmos E-AC-3 JOC). */
        LOSSY,
    }

    data class VerificationResult(
        val verdict: Verdict,
        val isTrueLossless: Boolean,
        val measuredKbps: Int? = null,
        val reason: String,
    )

    /**
     * Minimum plausible average bitrate (kbps) for a genuine stereo lossless music file.
     * Even quiet acoustic 16-bit/44.1kHz FLACs almost always average well above 300 kbps;
     * 240 kbps safely catches 128-192 kbps lossy transcodes masquerading as FLAC while
     * avoiding false positives on sparse/ambient tracks.
     */
    const val MIN_PLAUSIBLE_LOSSLESS_KBPS = 240

    /** Minimum track duration (seconds) before byte-rate sanity checks apply. */
    private const val MIN_DURATION_FOR_BYTERATE_SEC = 30

    /**
     * Evaluates a [StreamFormat] and optional measured file size ([contentBytes]) + [durationSec]
     * and output capability ([outputIsLossless], [outputIsBitExact]).
     */
    fun verify(
        format: StreamFormat,
        contentBytes: Long? = null,
        durationSec: Int? = null,
        outputIsLossless: Boolean = true,
        outputIsBitExact: Boolean = true,
    ): VerificationResult {
        if (format.isLossless != true) {
            return VerificationResult(
                verdict = Verdict.LOSSY,
                isTrueLossless = false,
                measuredKbps = format.kbps,
                reason = "Lossy codec (${format.codec ?: "unknown"})",
            )
        }

        val measuredKbps = if (contentBytes != null && contentBytes > 0 && durationSec != null && durationSec >= MIN_DURATION_FOR_BYTERATE_SEC) {
            ((contentBytes * 8.0) / (durationSec * 1000.0)).toInt()
        } else {
            format.kbps?.takeIf { !format.kbpsInferred && it > 0 }
        }

        if (measuredKbps != null && measuredKbps < MIN_PLAUSIBLE_LOSSLESS_KBPS) {
            return VerificationResult(
                verdict = Verdict.SUSPECT_TRANSCODE,
                isTrueLossless = false,
                measuredKbps = measuredKbps,
                reason = "Measured bitrate ($measuredKbps kbps) is below lossless floor ($MIN_PLAUSIBLE_LOSSLESS_KBPS kbps)",
            )
        }

        if (!outputIsLossless || !outputIsBitExact) {
            return VerificationResult(
                verdict = Verdict.UNVERIFIED_OR_REENCODED,
                isTrueLossless = false,
                measuredKbps = measuredKbps,
                reason = if (!outputIsLossless) {
                    "Output device is using a lossy route/codec"
                } else {
                    "Output route resamples or re-encodes audio"
                },
            )
        }

        val isHiRes = (format.sampleRateHz ?: 0) > 48_000 || (format.bitDepth ?: 0) > 16
        return VerificationResult(
            verdict = if (isHiRes) Verdict.HI_RES_LOSSLESS else Verdict.TRUE_LOSSLESS,
            isTrueLossless = true,
            measuredKbps = measuredKbps,
            reason = if (isHiRes) "Verified Hi-Res lossless (${format.summary})" else "Verified lossless (${format.summary})",
        )
    }

    /**
     * Quick check for source selection: returns true only if [format] is lossless and
     * passes byte-rate sanity (when known).
     */
    fun isGenuineLossless(
        format: StreamFormat,
        contentBytes: Long? = null,
        durationSec: Int? = null,
    ): Boolean = verify(
        format = format,
        contentBytes = contentBytes,
        durationSec = durationSec,
        outputIsLossless = true,
        outputIsBitExact = true,
    ).isTrueLossless
}
