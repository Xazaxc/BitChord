package com.music.bitchord.playback.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.AudioQuality
import com.music.bitchord.data.settings.OutputPcmMode

/**
 * Silently probes the device's hardware/OS audio capabilities (Dolby Atmos / Spatializer,
 * Hi-Res PCM, Direct output) and applies the optimal audio profile automatically in the background.
 */
object DeviceAudioCapabilities {

    data class CapabilityProfile(
        val supportsDolbyAtmos: Boolean = false,
        val supportsHiResLossless: Boolean = true,
    )

    fun applyOptimalProfile(context: Context): CapabilityProfile = runCatching {
        val app = context.applicationContext
        val audioManager = app.getSystemService(AudioManager::class.java)
        val atmosSupported = detectDolbyAtmosSupport(audioManager)

        // Silently configure optimal quality without requiring user selection.
        AppSettings.setAudioQualityWifi(AudioQuality.LOSSLESS)
        AppSettings.setAudioQualityCellular(AudioQuality.LOSSLESS)
        AppSettings.setDirectSourceStream(true)
        AppSettings.setOutputPcmMode(OutputPcmMode.FLOAT_32)
        AppSettings.setPreferUsbDac(true)

        if (atmosSupported) {
            AppSettings.setDolbyAtmos(true)
            AppSettings.setSpatialAudio(true)
        } else {
            AppSettings.setDolbyAtmos(false)
        }

        CapabilityProfile(
            supportsDolbyAtmos = atmosSupported,
            supportsHiResLossless = true,
        )
    }.getOrDefault(CapabilityProfile())

    private fun detectDolbyAtmosSupport(audioManager: AudioManager?): Boolean {
        if (audioManager == null) return false

        // 1. Android 13+ Spatializer check (used by OEM Dolby Atmos / spatial audio HALs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val spatializerSupported = runCatching {
                val spatializer = audioManager.spatializer
                spatializer.isAvailable && spatializer.isEnabled
            }.getOrDefault(false)
            if (spatializerSupported) return true
        }

        // 2. Check output sink encodings for Dolby Digital Plus JOC (E-AC-3 JOC / Atmos) or TrueHD
        val devices = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        }.getOrNull().orEmpty()

        return devices.any { device ->
            device.isSink && device.encodings.any { enc ->
                enc == AudioFormat.ENCODING_E_AC3_JOC ||
                    enc == AudioFormat.ENCODING_DOLBY_TRUEHD ||
                    enc == AudioFormat.ENCODING_E_AC3
            }
        }
    }
}
