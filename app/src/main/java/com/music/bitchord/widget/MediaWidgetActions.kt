package com.music.bitchord.widget

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.music.bitchord.playback.ACTION_TOGGLE_FAVORITE
import com.music.bitchord.playback.ACTION_TOGGLE_SHUFFLE
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.dispatchWidgetAction
import java.util.ArrayDeque

/**
 * Reliable, spam-safe widget action dispatcher.
 *
 * Fast path: when [PlaybackService] is alive in-process, dispatches directly on the main
 * thread via [dispatchWidgetAction] so taps take effect instantaneously in strict FIFO order
 * and the service pushes the single authoritative state back to every widget and app surface.
 *
 * Cold-start fallback: when the service process is dead, uses a single process-wide
 * [MediaController] connection and a serialized command queue while holding [goAsync] until
 * the connection drains or times out.
 */
class MediaWidgetActions : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action?.takeIf { it in ACTIONS } ?: return
        // Fast in-process path: zero MediaController bind, zero goAsync(), zero desync.
        if (dispatchWidgetAction(action)) return

        val app = context.applicationContext
        val pending = goAsync()

        synchronized(queueLock) {
            val current = MediaWidgetSnapshot.load(app)
            if (current.hasTrack) {
                val nextSnapshot = when (action) {
                    ACTION_TOGGLE -> {
                        val target = !(desiredPlaying ?: current.isPlaying)
                        desiredPlaying = target
                        current.copy(isPlaying = target)
                    }
                    ACTION_LIKE -> if (current.canLike) current.copy(isLiked = !current.isLiked) else current
                    ACTION_SHUFFLE -> current.copy(shuffleEnabled = !current.shuffleEnabled)
                    else -> null
                }
                if (nextSnapshot != null && nextSnapshot != current) {
                    MediaWidgetSnapshot.save(app, nextSnapshot)
                    MediaWidget.refresh(app, nextSnapshot)
                }
            }

            // Coalesce back-to-back toggle commands onto the final desired play state.
            if (action == ACTION_TOGGLE) {
                pendingQueue.removeAll { it == ACTION_TOGGLE }
            } else if (pendingQueue.size >= MAX_QUEUED_ACTIONS) {
                pendingQueue.removeFirst()
            }
            pendingQueue.addLast(action)
            activePendingResults.addLast(pending)
        }

        mainHandler.post { pump(app) }
    }

    companion object {

        const val ACTION_TOGGLE = "com.music.bitchord.widget.TOGGLE"
        const val ACTION_NEXT = "com.music.bitchord.widget.NEXT"
        const val ACTION_PREVIOUS = "com.music.bitchord.widget.PREVIOUS"
        const val ACTION_LIKE = "com.music.bitchord.widget.LIKE"
        const val ACTION_SHUFFLE = "com.music.bitchord.widget.SHUFFLE"

        fun pendingIntent(context: Context, action: String): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                REQUEST_BASE + ACTIONS.indexOf(action),
                Intent(context, MediaWidgetActions::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private val mainHandler = Handler(Looper.getMainLooper())
        private val queueLock = Any()
        private val pendingQueue = ArrayDeque<String>()
        private val activePendingResults = ArrayDeque<PendingResult>()

        @Volatile
        private var desiredPlaying: Boolean? = null
        private var activeFuture: ListenableFuture<MediaController>? = null

        private val idleRelease = Runnable {
            synchronized(queueLock) {
                if (pendingQueue.isNotEmpty()) return@Runnable
                val old = activeFuture
                activeFuture = null
                desiredPlaying = null
                if (old != null) runCatching { MediaController.releaseFuture(old) }
            }
        }

        private fun finishPendingResults() {
            val toFinish = synchronized(queueLock) {
                ArrayList(activePendingResults).also { activePendingResults.clear() }
            }
            for (result in toFinish) {
                runCatching { result.finish() }
            }
        }

        private fun pump(app: Context) {
            mainHandler.removeCallbacks(idleRelease)

            val future = synchronized(queueLock) {
                val existing = activeFuture
                if (existing != null) {
                    existing
                } else {
                    val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
                    val created = MediaController.Builder(app, token).buildAsync()
                    activeFuture = created
                    created.addListener(
                        { drain(app, created) },
                        ContextCompat.getMainExecutor(app),
                    )
                    mainHandler.postDelayed(
                        {
                            val shouldDrop = synchronized(queueLock) {
                                activeFuture === created && !created.isDone
                            }
                            if (shouldDrop) {
                                synchronized(queueLock) {
                                    activeFuture = null
                                    pendingQueue.clear()
                                    desiredPlaying = null
                                }
                                runCatching { MediaController.releaseFuture(created) }
                                finishPendingResults()
                            }
                        },
                        CONNECT_TIMEOUT_MS,
                    )
                    created
                }
            }

            if (future.isDone) {
                drain(app, future)
            }
        }

        private fun drain(app: Context, future: ListenableFuture<MediaController>) {
            val controller = runCatching { future.get() }.getOrNull()
            if (controller == null) {
                synchronized(queueLock) {
                    if (activeFuture === future) {
                        activeFuture = null
                    }
                    pendingQueue.clear()
                    desiredPlaying = null
                }
                runCatching { MediaController.releaseFuture(future) }
                finishPendingResults()
                return
            }

            try {
                while (true) {
                    val (nextAction, targetPlay) = synchronized(queueLock) {
                        if (pendingQueue.isEmpty()) return@synchronized null to null
                        val act = pendingQueue.removeFirst()
                        val want = if (act == ACTION_TOGGLE) desiredPlaying.also { desiredPlaying = null } else null
                        act to want
                    }
                    if (nextAction == null) break
                    runCatching { controller.execute(nextAction, targetPlay) }
                }
            } finally {
                finishPendingResults()
            }

            mainHandler.removeCallbacks(idleRelease)
            mainHandler.postDelayed(idleRelease, IDLE_RELEASE_MS)
        }

        private fun MediaController.execute(action: String, targetPlaying: Boolean?) {
            if (mediaItemCount == 0) return
            when (action) {
                ACTION_TOGGLE -> {
                    val shouldPlay = targetPlaying ?: !playWhenReady
                    if (shouldPlay) {
                        if (playbackState == Player.STATE_ENDED) seekTo(0L)
                        prepareIfIdle()
                        play()
                    } else {
                        pause()
                    }
                }
                ACTION_NEXT -> {
                    seekToNextMediaItem()
                    prepareIfIdle()
                }
                ACTION_PREVIOUS -> {
                    seekToPreviousMediaItem()
                    prepareIfIdle()
                }
                ACTION_LIKE -> sendCustomCommand(
                    SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY),
                    Bundle.EMPTY,
                )
                ACTION_SHUFFLE -> sendCustomCommand(
                    SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY),
                    Bundle.EMPTY,
                )
            }
        }

        private fun MediaController.prepareIfIdle() {
            if (playbackState == Player.STATE_IDLE) prepare()
        }

        private val ACTIONS =
            listOf(ACTION_TOGGLE, ACTION_NEXT, ACTION_PREVIOUS, ACTION_LIKE, ACTION_SHUFFLE)

        private const val REQUEST_BASE = 100
        private const val MAX_QUEUED_ACTIONS = 8
        private const val IDLE_RELEASE_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 6_000L
    }
}
