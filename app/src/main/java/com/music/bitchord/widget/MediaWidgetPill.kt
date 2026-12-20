package com.music.bitchord.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.RemoteViews
import com.music.bitchord.MainActivity
import com.music.bitchord.R
import com.music.bitchord.playback.PlayerDeepLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * The 4x1 Spotify/Apple Music-style player bar: solid adaptive artwork palette card,
 * bold rounded-square cover art, clean 2-line Title + Artist (with " - Topic" stripped),
 * subtle BitChord wave emblem, and responsive 5-button transport anchored by a white Play CTA.
 *
 * Uses an atomic [renderSeq] generation guard so slow earlier renders never overwrite newer
 * track or play/pause state updates.
 */
class MediaWidgetPill : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        renderAsync(context, ids)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        id: Int,
        newOptions: Bundle?,
    ) {
        renderAsync(context, intArrayOf(id))
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) lastBody.remove(id)
    }

    override fun onDisabled(context: Context) {
        lastThumb = null
        lastBody.clear()
    }

    private fun renderAsync(context: Context, ids: IntArray) {
        val pending = goAsync()
        val app = context.applicationContext
        val seq = renderSeq.incrementAndGet()
        scope.launch {
            try {
                render(app, ids, seq)
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    companion object {

        internal fun refresh(context: Context, snapshot: MediaWidgetSnapshot? = null) {
            val app = context.applicationContext
            val seq = renderSeq.incrementAndGet()
            scope.launch {
                renderMutex.withLock {
                    if (seq != renderSeq.get()) return@withLock
                    val manager = runCatching { AppWidgetManager.getInstance(app) }.getOrNull() ?: return@withLock
                    val ids = runCatching {
                        manager.getAppWidgetIds(ComponentName(app, MediaWidgetPill::class.java))
                    }.getOrNull()
                    if (ids == null || ids.isEmpty()) return@withLock
                    render(app, ids, seq, suppliedSnapshot = snapshot)
                }
            }
        }

        private suspend fun render(
            context: Context,
            ids: IntArray,
            seq: Long,
            suppliedSnapshot: MediaWidgetSnapshot? = null,
        ) {
            val manager = runCatching { AppWidgetManager.getInstance(context) }.getOrNull() ?: return
            val snapshot = suppliedSnapshot ?: MediaWidgetSnapshot.load(context)
            val artKey = snapshot.artworkUrl?.takeIf { it.isNotBlank() }
            val resources = context.resources
            val thumbPx = resources.getDimensionPixelSize(R.dimen.widget_pill_art)
            val thumbRadiusPx = resources.getDimension(R.dimen.widget_thumb_radius_pill)
            val heightPx = resources.getDimensionPixelSize(R.dimen.widget_pill_height)
            val cornerRadiusPx = resources.getDimension(R.dimen.widget_corner_radius)
            for (id in ids) {
                if (seq != renderSeq.get()) return
                val rawWidthPx = widthPx(context, manager, id)
                val bgScale = if (rawWidthPx > MAX_BG_WIDTH_PX) MAX_BG_WIDTH_PX.toFloat() / rawWidthPx else 1f
                val bgW = (rawWidthPx * bgScale).roundToInt().coerceAtLeast(1)
                val bgH = (heightPx * bgScale).roundToInt().coerceAtLeast(1)
                val bgR = cornerRadiusPx * bgScale

                val cachedThumb = artKey?.let { MediaWidgetArt.peekRoundedSquare(it, thumbPx, thumbRadiusPx) }
                val cachedBody = artKey?.let { MediaWidgetArt.peekCard(it, bgW, bgH, bgR, PILL_ALPHA) }
                if (cachedBody == null || (artKey != null && cachedThumb == null)) {
                    val interimThumb = if (artKey == null) null else (cachedThumb ?: lastThumb)
                    manager.push(id, views(context, snapshot, interimThumb, cachedBody ?: lastBody[id]))
                }
                val drawn = withTimeoutOrNull(RENDER_TIMEOUT_MS) {
                    val thumb = if (artKey == null) {
                        null
                    } else {
                        cachedThumb ?: MediaWidgetArt.roundedSquare(
                            context = context,
                            artworkUrl = snapshot.artworkUrl,
                            sizePx = thumbPx,
                            cornerRadiusPx = thumbRadiusPx,
                            key = artKey,
                        )
                    }
                    val body = cachedBody ?: MediaWidgetArt.card(
                        context = context,
                        artworkUrl = snapshot.artworkUrl,
                        widthPx = bgW,
                        heightPx = bgH,
                        cornerRadiusPx = bgR,
                        key = artKey,
                        alpha = PILL_ALPHA,
                    )
                    thumb to body
                } ?: continue
                if (seq != renderSeq.get()) return
                val (thumb, body) = drawn
                lastThumb = thumb
                lastBody[id] = body
                manager.push(id, views(context, snapshot, thumb, body))
            }
        }

        private fun widthPx(context: Context, manager: AppWidgetManager, id: Int): Int {
            val options = runCatching { manager.getAppWidgetOptions(id) }.getOrNull()
            val landscape =
                context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val widthDp = options?.getInt(
                if (landscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,
            )?.takeIf { it > 0 } ?: FALLBACK_WIDTH_DP
            return (widthDp * context.resources.displayMetrics.density).roundToInt().coerceIn(1, MAX_WIDTH_PX)
        }

        private fun views(
            context: Context,
            snapshot: MediaWidgetSnapshot,
            thumb: Bitmap?,
            body: Bitmap?,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_media_pill)
            if (thumb != null) {
                views.setImageViewBitmap(R.id.widget_art, thumb)
                views.setInt(R.id.widget_art, "setBackgroundResource", 0)
            } else {
                views.setInt(R.id.widget_art, "setBackgroundResource", R.drawable.widget_pill_art_placeholder)
            }
            body?.let {
                views.setImageViewBitmap(R.id.widget_pill_bg, it)
                views.setInt(R.id.widget_pill_bg, "setBackgroundResource", 0)
            }

            val titleText: CharSequence = when {
                !snapshot.hasTrack -> context.getString(R.string.widget_nothing_played)
                else -> {
                    val artist = MediaWidgetSnapshot.cleanArtist(snapshot.artist)
                    if (artist.isBlank()) snapshot.title
                    else SpannableStringBuilder(snapshot.title).apply {
                        val start = length
                        append(" · ")
                        append(artist)
                        setSpan(
                            ForegroundColorSpan(ARTIST_COLOR),
                            start,
                            length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                }
            }
            views.setTextViewText(R.id.widget_title, titleText)

            views.setImageViewResource(
                R.id.widget_toggle,
                if (snapshot.isPlaying) R.drawable.ic_widget_pause_dark else R.drawable.ic_widget_play_dark,
            )
            views.setContentDescription(
                R.id.widget_toggle,
                context.getString(if (snapshot.isPlaying) R.string.widget_pause else R.string.widget_play),
            )
            views.setViewVisibility(R.id.widget_like, if (snapshot.canLike) View.VISIBLE else View.GONE)
            views.setImageViewResource(
                R.id.widget_like,
                if (snapshot.isLiked) R.drawable.ic_widget_star_filled else R.drawable.ic_widget_star,
            )
            views.setContentDescription(
                R.id.widget_like,
                context.getString(if (snapshot.isLiked) R.string.remove_from_liked else R.string.like),
            )
            views.setInt(
                R.id.widget_shuffle,
                "setBackgroundResource",
                if (snapshot.shuffleEnabled) R.drawable.widget_toggle_on else R.drawable.widget_transport_button,
            )
            views.setContentDescription(
                R.id.widget_shuffle,
                context.getString(if (snapshot.shuffleEnabled) R.string.shuffle_on else R.string.shuffle_off),
            )

            val open = openPlayer(context)
            views.setOnClickPendingIntent(R.id.widget_pill, open)

            if (snapshot.hasTrack) {
                views.setImageAlpha(R.id.widget_toggle, ALPHA_ENABLED)
                views.setImageAlpha(R.id.widget_like, if (snapshot.isLiked) ALPHA_ENABLED else ALPHA_SUBTLE)
                views.setImageAlpha(
                    R.id.widget_shuffle,
                    if (snapshot.shuffleEnabled) ALPHA_ENABLED else ALPHA_SUBTLE,
                )
                views.setImageAlpha(
                    R.id.widget_previous,
                    if (snapshot.hasPrevious) ALPHA_ENABLED else ALPHA_DISABLED,
                )
                views.setImageAlpha(
                    R.id.widget_next,
                    if (snapshot.hasNext) ALPHA_ENABLED else ALPHA_DISABLED,
                )
                for ((button, action) in ACTIONS) {
                    views.setOnClickPendingIntent(button, MediaWidgetActions.pendingIntent(context, action))
                }
            } else {
                for ((button, _) in ACTIONS) {
                    views.setImageAlpha(button, ALPHA_DISABLED)
                    views.setOnClickPendingIntent(button, open)
                }
            }
            return views
        }

        private fun RemoteViews.setImageAlpha(viewId: Int, alpha: Int) =
            setInt(viewId, "setImageAlpha", alpha)

        private fun openPlayer(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(PlayerDeepLink.EXTRA_OPEN_PLAYER, true)
            return PendingIntent.getActivity(
                context,
                REQUEST_OPEN_PLAYER,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun AppWidgetManager.push(id: Int, views: RemoteViews) {
            runCatching { updateAppWidget(id, views) }
        }

        private val ACTIONS = listOf(
            R.id.widget_like to MediaWidgetActions.ACTION_LIKE,
            R.id.widget_previous to MediaWidgetActions.ACTION_PREVIOUS,
            R.id.widget_toggle to MediaWidgetActions.ACTION_TOGGLE,
            R.id.widget_next to MediaWidgetActions.ACTION_NEXT,
            R.id.widget_shuffle to MediaWidgetActions.ACTION_SHUFFLE,
        )

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val renderMutex = Mutex()
        private val renderSeq = AtomicLong(0L)

        @Volatile
        private var lastThumb: Bitmap? = null
        private val lastBody = ConcurrentHashMap<Int, Bitmap>()

        private const val FALLBACK_WIDTH_DP = 250
        private const val MAX_WIDTH_PX = 1_600
        private const val MAX_BG_WIDTH_PX = 640
        private const val PILL_ALPHA = 255
        private const val ARTIST_COLOR = 0xB8FFFFFF.toInt()
        private const val RENDER_TIMEOUT_MS = 8_000L

        private const val ALPHA_ENABLED = 255
        private const val ALPHA_SUBTLE = 205
        private const val ALPHA_DISABLED = 90
        private const val REQUEST_OPEN_PLAYER = 0
    }
}
