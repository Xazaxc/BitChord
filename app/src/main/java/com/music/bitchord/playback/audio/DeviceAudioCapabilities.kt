package com.music.bitchord.playback.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodecList
import android.media.Spatializer
import android.media.audiofx.AudioEffect
import android.os.Build
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.AudioQuality
import com.music.bitchord.data.sources.DeviceCodecs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Probes the device's real hardware/OS audio capabilities:
 * - Manufacturer/model identification
 * - Vendor DSP effects via [AudioEffect.queryEffects] (Dolby Atmos/DAP, DTS:X, Dirac, Harman, etc.)
 * - Platform decoders ([DeviceCodecs.playsDolbyAtmos], AC-3/E-AC-3/JOC, DTS)
 * - Output sink encodings/sample rates (Hi-Res PCM, Float32, passthrough)
 * - Android 13+ Spatializer level and head-tracking capability
 *
 * Seeds optimal safe defaults **once** per install without overwriting user preferences on
 * every launch and without auto-enabling artificial mid/side spatial widening.
 */
object DeviceAudioCapabilities {

    data class CapabilityProfile(
        val deviceModel: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        val supportsDolbyAtmos: Boolean = false,
        val supportsDolbyDecoder: Boolean = false,
        val supportsPassthroughAtmos: Boolean = false,
        val supportsDts: Boolean = false,
        val supportsSpatializer: Boolean = false,
        val spatializerAvailable: Boolean = false,
        val hasHeadTracker: Boolean = false,
        val supportsHiResLossless: Boolean = false,
        val maxSampleRateHz: Int = 48_000,
        val maxBitDepthLabel: String = "16-bit",
        val vendorEffects: List<String> = emptyList(),
    ) {
        fun badgeSummary(): String = buildList {
            when {
                supportsDolbyDecoder && supportsPassthroughAtmos -> add("Dolby Atmos (Decoder + Passthrough)")
                supportsDolbyDecoder -> add("Dolby Atmos")
                supportsPassthroughAtmos -> add("Dolby Passthrough")
            }
            if (supportsDts) add("DTS")
            if (supportsSpatializer) {
                add(if (hasHeadTracker) "Spatializer + Head Track" else "Spatializer")
            } else if (spatializerAvailable) {
                add("Spatializer (Off)")
            }
            vendorEffects.forEach { if (it !in this && (it != "Dolby" || !supportsDolbyAtmos)) add(it) }
        }.ifEmpty { listOf("Standard PCM") }.joinToString(" · ")
    }

    private val _profile = MutableStateFlow(CapabilityProfile())
    val profile: StateFlow<CapabilityProfile> = _profile.asStateFlow()

    fun detect(context: Context): CapabilityProfile = runCatching {
        val app = context.applicationContext
        val audioManager = app.getSystemService(AudioManager::class.java)
        val devices = runCatching {
            audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
        }.getOrDefault(emptyArray()).filter {
            it.isSink && com.music.bitchord.playback.AudioRouting.kindOf(it.type) != null
        }

        val vendorEffects = detectVendorEffects()
        val hasDolbyEffect = vendorEffects.any { it.contains("Dolby", ignoreCase = true) }
        val hasDtsEffect = vendorEffects.any { it.contains("DTS", ignoreCase = true) }

        val supportsDolbyDecoder = runCatching { DeviceCodecs.playsDolbyAtmos }.getOrDefault(false)
        // Only true Atmos / TrueHD passthrough encodings (plain E_AC3 is 5.1 DD+, not Atmos).
        val supportsPassthroughAtmos = devices.any { device ->
            device.encodings.any { enc ->
                enc == AudioFormat.ENCODING_E_AC3_JOC ||
                    enc == AudioFormat.ENCODING_DOLBY_TRUEHD
            }
        }
        val supportsDts = hasDtsEffect || detectDtsSupport(devices)

        var spatializerAvailable = false
        var spatializerEnabled = false
        var hasHeadTracker = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && audioManager != null) {
            runCatching {
                val sp = audioManager.spatializer
                spatializerAvailable = sp.immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE &&
                    sp.isAvailable
                spatializerEnabled = spatializerAvailable && sp.isEnabled
                hasHeadTracker = spatializerAvailable && sp.isHeadTrackerAvailable
            }
        }

        val maxSampleRateHz = devices
            .flatMap { it.sampleRates.asIterable() }
            .filter { it > 0 }
            .maxOrNull() ?: 48_000

        val hasFloat32 = devices.any { it.encodings.contains(AudioFormat.ENCODING_PCM_FLOAT) }
        val hasPcm32 = devices.any { it.encodings.contains(AudioFormat.ENCODING_PCM_32BIT) }
        val hasPcm24 = devices.any { it.encodings.contains(AudioFormat.ENCODING_PCM_24BIT_PACKED) }
        val maxBitDepthLabel = when {
            hasFloat32 -> "32-bit Float"
            hasPcm32 -> "32-bit PCM"
            hasPcm24 -> "24-bit PCM"
            else -> "16-bit PCM"
        }
        val directHiRes = audioManager?.let { mgr ->
            runCatching {
                val probe = DirectAudioProbe.probeDirectSupport(mgr, 96_000, 2, null)
                probe.supportsFloat || probe.supportsPcm24
            }.getOrDefault(false)
        } ?: false
        val supportsHiRes = hasFloat32 || hasPcm32 || hasPcm24 || maxSampleRateHz >= 88_200 || directHiRes

        CapabilityProfile(
            deviceModel = buildDeviceModel(),
            supportsDolbyAtmos = supportsDolbyDecoder || supportsPassthroughAtmos || hasDolbyEffect,
            supportsDolbyDecoder = supportsDolbyDecoder,
            supportsPassthroughAtmos = supportsPassthroughAtmos,
            supportsDts = supportsDts,
            supportsSpatializer = spatializerEnabled,
            spatializerAvailable = spatializerAvailable,
            hasHeadTracker = hasHeadTracker,
            supportsHiResLossless = supportsHiRes,
            maxSampleRateHz = maxSampleRateHz,
            maxBitDepthLabel = maxBitDepthLabel,
            vendorEffects = vendorEffects,
        ).also { _profile.value = it }
    }.getOrElse { CapabilityProfile(deviceModel = buildDeviceModel()) }

    fun applyOptimalProfile(context: Context): CapabilityProfile {
        val app = context.applicationContext
        val detected = detect(app)
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_SEEDED_V2, false)) {
            runCatching {
                // Seed conservative, high-quality defaults once without fighting user choices.
                // Never auto-enable SpatialAudioProcessor here: mid/side widening pushes hot
                // masters into the limiter on speakers and Bluetooth.
                AppSettings.setAudioQualityWifi(AudioQuality.LOSSLESS)
                AppSettings.setDirectSourceStream(true)
                AppSettings.setPreferUsbDac(true)
                AppSettings.setDolbyAtmos(detected.supportsDolbyDecoder)
                prefs.edit().putBoolean(KEY_SEEDED_V2, true).apply()
            }
        }
        return detected
    }

    private fun buildDeviceModel(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return when {
            model.isBlank() -> manufacturer.ifBlank { "Android" }
            manufacturer.isBlank() -> model
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
    }

    private fun detectVendorEffects(): List<String> = runCatching {
        val effects = AudioEffect.queryEffects() ?: return@runCatching emptyList()
        val labels = LinkedHashSet<String>()
        for (descriptor in effects) {
            val text = "${descriptor.name} ${descriptor.implementor}".lowercase()
            when {
                "atmos" in text || "dap" in text && "dolby" in text -> labels.add("Dolby Atmos")
                "dolby" in text -> labels.add("Dolby")
                "dts:x" in text || "dtsx" in text -> labels.add("DTS:X")
                "dts" in text -> labels.add("DTS")
                "dirac" in text -> labels.add("Dirac")
                "harman" in text -> labels.add("Harman")
                "soundalive" in text -> labels.add("SoundAlive")
                "spatial" in text || "3d" in text && "audio" in text -> labels.add("Spatial DSP")
                "hi-fi" in text || "hifi" in text -> labels.add("Hi-Fi DSP")
            }
        }
        labels.toList()
    }.getOrDefault(emptyList())

    private fun detectDtsSupport(devices: List<AudioDeviceInfo>): Boolean {
        val sinkDts = devices.any { device ->
            device.encodings.any { enc ->
                enc == AudioFormat.ENCODING_DTS ||
                    enc == AudioFormat.ENCODING_DTS_HD ||
                    enc == ENCODING_DTS_UHD_P1
            }
        }
        if (sinkDts) return true
        return runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any { type ->
                    type.startsWith("audio/vnd.dts", ignoreCase = true)
                }
            }
        }.getOrDefault(false)
    }

    private const val PREFS_NAME = "bitchord_audio_caps"
    private const val KEY_SEEDED_V2 = "seeded_v2"
    private const val ENCODING_DTS_UHD_P1 = 27
}
