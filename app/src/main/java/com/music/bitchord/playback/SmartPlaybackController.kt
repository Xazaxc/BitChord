package com.music.bitchord.playback

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.PowerManager
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Coordinates Sleep Timer with smooth fade-out (#8), Battery/Route sensing
 * (#5, #12), and Crash-Safe Queue Recovery (#26).
 */
object SmartPlaybackController {

    @Serializable
    data class PersistedTrack(
        val videoId: String,
        val title: String,
        val artist: String,
        val thumbnailUrl: String? = null,
        val isPodcast: Boolean = false,
    )

    @Serializable
    data class PersistedQueueState(
        val songs: List<PersistedTrack>,
        val currentIndex: Int,
        val positionMs: Long,
        val savedAtMs: Long,
    )

    private const val PREFS_QUEUE = "bitchord_crash_safe_queue"
    private const val KEY_QUEUE_JSON = "queue_json"

    private val json = Json { ignoreUnknownKeys = true }
    private var sleepJob: Job? = null

    @Volatile
    var sleepRemainingMs: Long = 0L
        private set

    @Volatile
    var activeVideoPipEligible: Boolean = false

    fun startSleepTimer(
        scope: CoroutineScope,
        durationMinutes: Int,
        getVolume: () -> Float,
        setVolume: (Float) -> Unit,
        onPause: () -> Unit,
    ) {
        sleepJob?.cancel()
        if (durationMinutes <= 0) {
            sleepRemainingMs = 0L
            return
        }
        val totalMs = durationMinutes * 60_000L
        sleepRemainingMs = totalMs
        sleepJob = scope.launch(Dispatchers.Main) {
            val fadeMs = 10_000L.coerceAtMost(totalMs)
            val waitMs = (totalMs - fadeMs).coerceAtLeast(0L)
            if (waitMs > 0L) {
                var left = waitMs
                while (left > 0L && isActive) {
                    val step = minOf(1_000L, left)
                    delay(step)
                    left -= step
                    sleepRemainingMs = left + fadeMs
                }
            }
            val originalVolume = getVolume().coerceIn(0.05f, 1.0f)
            val steps = 20
            val stepDelay = (fadeMs / steps).coerceAtLeast(100L)
            for (i in 1..steps) {
                if (!isActive) break
                val factor = 1f - (i.toFloat() / steps)
                setVolume((originalVolume * factor).coerceIn(0f, 1f))
                sleepRemainingMs = ((steps - i) * stepDelay).coerceAtLeast(0L)
                delay(stepDelay)
            }
            onPause()
            setVolume(originalVolume)
            sleepRemainingMs = 0L
        }
    }

    fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        sleepRemainingMs = 0L
    }

    fun refreshDeviceContext(context: Context, isAndroidAuto: Boolean = false) {
        val batteryMgr = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val powerMgr = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val level = batteryMgr?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        val powerSave = powerMgr?.isPowerSaveMode == true
        SmartAudioProfile.updateBatteryState(level, powerSave)

        val route = if (isAndroidAuto) {
            SmartAudioProfile.OutputRoute.ANDROID_AUTO
        } else {
            val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val hasExternal = audioMgr?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any { dev ->
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            } == true
            if (hasExternal) SmartAudioProfile.OutputRoute.HEADPHONES else SmartAudioProfile.OutputRoute.SPEAKER
        }
        SmartAudioProfile.setOutputRoute(route)
    }

    fun saveQueueSnapshot(
        context: Context,
        songs: List<Song>,
        currentIndex: Int,
        positionMs: Long,
    ) {
        if (songs.isEmpty()) return
        val snapshot = PersistedQueueState(
            songs = songs.take(150).map {
                PersistedTrack(
                    videoId = it.videoId,
                    title = it.title,
                    artist = it.artist,
                    thumbnailUrl = it.thumbnailUrl,
                    isPodcast = it.isPodcast,
                )
            },
            currentIndex = currentIndex.coerceIn(0, songs.lastIndex),
            positionMs = positionMs.coerceAtLeast(0L),
            savedAtMs = System.currentTimeMillis(),
        )
        runCatching {
            val encoded = json.encodeToString(snapshot)
            context.getSharedPreferences(PREFS_QUEUE, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_QUEUE_JSON, encoded)
                .apply()
        }
    }

    fun restoreQueueSnapshot(context: Context): PersistedQueueState? {
        val raw = context.getSharedPreferences(PREFS_QUEUE, Context.MODE_PRIVATE)
            .getString(KEY_QUEUE_JSON, null) ?: return null
        return runCatching { json.decodeFromString<PersistedQueueState>(raw) }.getOrNull()
    }
}
