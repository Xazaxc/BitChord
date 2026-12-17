package com.music.bitchord.playback

import kotlin.math.pow

/**
 * Pure-Kotlin coordinator for per-output audio profiles (#5), LUFS loudness
 * normalization (#10), adaptive network bitrate tiering (#11), and
 * battery-aware DSP scaling (#12).
 */
object SmartAudioProfile {

    enum class OutputRoute {
        SPEAKER,
        HEADPHONES,
        ANDROID_AUTO,
    }

    enum class BitrateTier(val maxKbps: Int) {
        LOSSLESS_MAX(Int.MAX_VALUE),
        HIGH_320(320),
        BALANCED_160(160),
        SAVER_96(96),
    }

    data class RouteProfile(
        val preferSpatial: Boolean,
        val targetLufs: Double,
        val eqBassBoostDb: Float,
    )

    private val routeLock = Any()
    private val routeProfiles = mutableMapOf(
        OutputRoute.SPEAKER to RouteProfile(preferSpatial = false, targetLufs = -13.0, eqBassBoostDb = 1.5f),
        OutputRoute.HEADPHONES to RouteProfile(preferSpatial = true, targetLufs = -14.0, eqBassBoostDb = 0.0f),
        OutputRoute.ANDROID_AUTO to RouteProfile(preferSpatial = true, targetLufs = -13.5, eqBassBoostDb = 1.0f),
    )

    @Volatile
    var activeRoute: OutputRoute = OutputRoute.HEADPHONES
        private set

    @Volatile
    var batterySaverActive: Boolean = false
        private set

    @Volatile
    var currentBitrateTier: BitrateTier = BitrateTier.LOSSLESS_MAX
        private set

    private var recentStalls = 0
    private var stablePlays = 0

    fun setOutputRoute(route: OutputRoute): RouteProfile = synchronized(routeLock) {
        activeRoute = route
        routeProfiles[route] ?: RouteProfile(preferSpatial = true, targetLufs = -14.0, eqBassBoostDb = 0.0f)
    }

    fun updateRouteProfile(route: OutputRoute, profile: RouteProfile) = synchronized(routeLock) {
        routeProfiles[route] = profile
    }

    fun currentProfile(): RouteProfile = synchronized(routeLock) {
        routeProfiles[activeRoute] ?: RouteProfile(preferSpatial = true, targetLufs = -14.0, eqBassBoostDb = 0.0f)
    }

    /**
     * Updates battery-aware DSP mode (#12). When battery <= 15% or system
     * power-saver is enabled, heavy spatial/oversampling passes can be
     * scaled back to preserve smooth playback.
     */
    fun updateBatteryState(batteryPercent: Int, powerSaveMode: Boolean) {
        batterySaverActive = powerSaveMode || batteryPercent in 1..15
    }

    fun shouldUseHeavyDsp(): Boolean = !batterySaverActive

    /**
     * Computes a linear gain multiplier (#10) to normalize a track or podcast
     * toward the target LUFS (-14 LUFS for music, -16 LUFS for podcasts),
     * safely clamped to [-6 dB, +6 dB].
     */
    fun computeLoudnessGain(measuredLufs: Double?, isPodcast: Boolean): Float {
        if (measuredLufs == null || measuredLufs.isNaN()) return 1.0f
        val target = if (isPodcast) -16.0 else currentProfile().targetLufs
        val deltaDb = (target - measuredLufs).coerceIn(-6.0, 6.0)
        return 10.0.pow(deltaDb / 20.0).toFloat()
    }

    /** Records a rebuffer stall (#11) and steps down target bitrate tier. */
    fun onBufferStall(): BitrateTier = synchronized(routeLock) {
        recentStalls++
        stablePlays = 0
        currentBitrateTier = when {
            recentStalls >= 3 -> BitrateTier.SAVER_96
            recentStalls == 2 -> BitrateTier.BALANCED_160
            currentBitrateTier == BitrateTier.LOSSLESS_MAX -> BitrateTier.HIGH_320
            else -> BitrateTier.BALANCED_160
        }
        currentBitrateTier
    }

    /** Records a smooth track playback (#11) and gradually restores Lossless. */
    fun onSmoothPlayback(): BitrateTier = synchronized(routeLock) {
        stablePlays++
        if (stablePlays >= 2 && recentStalls > 0) {
            recentStalls = (recentStalls - 1).coerceAtLeast(0)
        }
        if (recentStalls == 0) {
            currentBitrateTier = BitrateTier.LOSSLESS_MAX
        } else if (stablePlays >= 2 && currentBitrateTier == BitrateTier.SAVER_96) {
            currentBitrateTier = BitrateTier.BALANCED_160
        }
        currentBitrateTier
    }

    fun resetNetworkTier() = synchronized(routeLock) {
        recentStalls = 0
        stablePlays = 0
        currentBitrateTier = BitrateTier.LOSSLESS_MAX
    }
}
