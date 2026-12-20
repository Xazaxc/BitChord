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
import android.os.SystemClock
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
 * The home-screen player card widget (Spotify / Apple Music style).
 *
 * Two providers, [MediaWidgetSquare] (2x2) and [MediaWidgetWide] (4x2), switch cleanly
 * between compact and wide layouts at [WIDE_LAYOUT_MIN_DP]. Both layer an adaptive
 * dominant-color card bitmap (`widget_bg`) under a sharp rounded-square album cover
 * (`widget_art`) and crisp high-contrast controls anchored by a white circular Play/Pause CTA.
 */
abstract class MediaWidget : AppWidgetProvider() {

    protected abstract val fallbackWidthDp: Int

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
        for (id in ids) {
            lastBg.remove(id)
            lastThumb.remove(id)
        }
    }

    override fun onDisabled(context: Context) {
        MediaWidgetArt.clear()
        lastBg.clear()
        lastThumb.clear()
    }

    private fun renderAsync(context: Context, ids: IntArray) {
        val pending = goAsync()
        val app = context.applicationContext
        val fallback = fallbackWidthDp
        scope.launch {
            try {
                render(app, ids, fallback, SystemClock.elapsedRealtime() + BROADCAST_BUDGET_MS)
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    companion object {

        /** Midpoint between 3-cell (180dp) and 4-cell (250dp) spans. */
        const val WIDE_LAYOUT_MIN_DP = 215

        /** Redraws every placed widget of any kind, including the 4x1 bar. */
        internal fun refresh(context: Context, snapshot: MediaWidgetSnapshot? = null) {
            val app = context.applicationContext
            val seq = renderSeq.incrementAndGet()
            MediaWidgetPill.refresh(app, snapshot)
            scope.launch {
                renderMutex.withLock {
                    if (seq != renderSeq.get()) return@withLock
                    val manager = runCatching { AppWidgetManager.getInstance(app) }.getOrNull() ?: return@withLock
                    for ((provider, fallbackWidthDp) in PROVIDERS) {
                        if (seq != renderSeq.get()) return@withLock
                        val ids = runCatching {
                            manager.getAppWidgetIds(ComponentName(app, provider))
                        }.getOrNull()
                        if (ids == null || ids.isEmpty()) continue
                        render(app, ids, fallbackWidthDp, deadline = null, seq = seq, suppliedSnapshot = snapshot)
                    }
                }
            }
        }

        private suspend fun render(
            context: Context,
            ids: IntArray,
            fallbackWidthDp: Int,
            deadline: Long?,
            seq: Long = renderSeq.incrementAndGet(),
            suppliedSnapshot: MediaWidgetSnapshot? = null,
        ) {
            val manager = runCatching { AppWidgetManager.getInstance(context) }.getOrNull() ?: return
            val snapshot = suppliedSnapshot ?: MediaWidgetSnapshot.load(context)
            val artKey = snapshot.artworkUrl?.takeIf { it.isNotBlank() }
            for (id in ids) {
                if (seq != renderSeq.get()) return
                val budget = when (deadline) {
                    null -> RENDER_TIMEOUT_MS
                    else -> minOf(RENDER_TIMEOUT_MS, deadline - SystemClock.elapsedRealtime())
                }
                if (budget <= 0L) return
                withTimeoutOrNull(budget) { render(context, manager, id, snapshot, artKey, fallbackWidthDp, seq) }
            }
        }

        private suspend fun render(
            context: Context,
            manager: AppWidgetManager,
            id: Int,
            snapshot: MediaWidgetSnapshot,
            artKey: String?,
            fallbackWidthDp: Int,
            seq: Long,
        ) {
            val size = measure(context, manager, id, fallbackWidthDp)
            val bgKey = artKey ?: KEY_NO_ARTWORK
            val cachedBg = MediaWidgetArt.peekCard(bgKey, size.widthPx, size.heightPx, size.cornerRadiusPx, CARD_ALPHA)
            val cachedThumb = artKey?.let {
                MediaWidgetArt.peekRoundedSquare(it, size.thumbSizePx, size.thumbRadiusPx)
            }
            if (seq != renderSeq.get()) return
            if (cachedBg == null || (artKey != null && cachedThumb == null)) {
                val interimThumb = if (artKey == null) null else (cachedThumb ?: lastThumb[id])
                manager.push(id, views(context, snapshot, size, cachedBg ?: lastBg[id], interimThumb))
            }
            val bg = cachedBg ?: MediaWidgetArt.card(
                context = context,
                artworkUrl = snapshot.artworkUrl,
                widthPx = size.widthPx,
                heightPx = size.heightPx,
                cornerRadiusPx = size.cornerRadiusPx,
                key = artKey,
                alpha = CARD_ALPHA,
            )
            val thumb = if (artKey == null) {
                null
            } else {
                cachedThumb ?: MediaWidgetArt.roundedSquare(
                    context = context,
                    artworkUrl = snapshot.artworkUrl,
                    sizePx = size.thumbSizePx,
                    cornerRadiusPx = size.thumbRadiusPx,
                    key = artKey,
                )
            }
            if (seq != renderSeq.get()) return
            lastBg[id] = bg
            if (thumb != null) lastThumb[id] = thumb else lastThumb.remove(id)
            manager.push(id, views(context, snapshot, size, bg, thumb))
        }

        private fun views(
            context: Context,
            snapshot: MediaWidgetSnapshot,
            size: WidgetSize,
            bg: Bitmap?,
            thumb: Bitmap?,
        ): RemoteViews {
            val layout = if (size.wide) R.layout.widget_media_wide else R.layout.widget_media_compact
            val views = RemoteViews(context.packageName, layout)
            bg?.let { views.setImageViewBitmap(R.id.widget_bg, it) }
            if (thumb != null) {
                views.setImageViewBitmap(R.id.widget_art, thumb)
                views.setInt(R.id.widget_art, "setBackgroundResource", 0)
            } else {
                views.setInt(R.id.widget_art, "setBackgroundResource", R.drawable.widget_art_square_placeholder)
            }

            views.setTextViewText(
                R.id.widget_title,
                if (snapshot.hasTrack) snapshot.title else context.getString(R.string.widget_nothing_played),
            )
            if (size.wide) {
                val artist = MediaWidgetSnapshot.cleanArtist(snapshot.artist)
                views.setTextViewText(R.id.widget_artist, artist)
                views.setViewVisibility(
                    R.id.widget_artist,
                    if (artist.isBlank()) View.GONE else View.VISIBLE,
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
            }

            views.setImageViewResource(
                R.id.widget_toggle,
                if (snapshot.isPlaying) R.drawable.ic_widget_pause_dark else R.drawable.ic_widget_play_dark,
            )
            views.setContentDescription(
                R.id.widget_toggle,
                context.getString(if (snapshot.isPlaying) R.string.widget_pause else R.string.widget_play),
            )

            val open = openPlayer(context)
            views.setOnClickPendingIntent(R.id.widget_root, open)

            if (snapshot.hasTrack) {
                views.setImageAlpha(R.id.widget_toggle, ALPHA_ENABLED)
                views.setImageAlpha(
                    R.id.widget_previous,
                    if (snapshot.hasPrevious) ALPHA_ENABLED else ALPHA_DISABLED,
                )
                views.setImageAlpha(
                    R.id.widget_next,
                    if (snapshot.hasNext) ALPHA_ENABLED else ALPHA_DISABLED,
                )
                views.setOnClickPendingIntent(
                    R.id.widget_toggle,
                    MediaWidgetActions.pendingIntent(context, MediaWidgetActions.ACTION_TOGGLE),
                )
                views.setOnClickPendingIntent(
                    R.id.widget_previous,
                    MediaWidgetActions.pendingIntent(context, MediaWidgetActions.ACTION_PREVIOUS),
                )
                views.setOnClickPendingIntent(
                    R.id.widget_next,
                    MediaWidgetActions.pendingIntent(context, MediaWidgetActions.ACTION_NEXT),
                )
                if (size.wide) {
                    views.setImageAlpha(R.id.widget_like, if (snapshot.isLiked) ALPHA_ENABLED else ALPHA_SUBTLE)
                    views.setImageAlpha(
                        R.id.widget_shuffle,
                        if (snapshot.shuffleEnabled) ALPHA_ENABLED else ALPHA_SUBTLE,
                    )
                    views.setOnClickPendingIntent(
                        R.id.widget_like,
                        MediaWidgetActions.pendingIntent(context, MediaWidgetActions.ACTION_LIKE),
                    )
                    views.setOnClickPendingIntent(
                        R.id.widget_shuffle,
                        MediaWidgetActions.pendingIntent(context, MediaWidgetActions.ACTION_SHUFFLE),
                    )
                }
            } else {
                for (button in TRANSPORT_BASE) {
                    views.setImageAlpha(button, ALPHA_DISABLED)
                    views.setOnClickPendingIntent(button, open)
                }
                if (size.wide) {
                    for (button in TRANSPORT_WIDE_EXTRAS) {
                        views.setImageAlpha(button, ALPHA_DISABLED)
                        views.setOnClickPendingIntent(button, open)
                    }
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

        private class WidgetSize(
            val wide: Boolean,
            val widthPx: Int,
            val heightPx: Int,
            val cornerRadiusPx: Float,
            val thumbSizePx: Int,
            val thumbRadiusPx: Float,
        )

        private fun measure(
            context: Context,
            manager: AppWidgetManager,
            id: Int,
            fallbackWidthDp: Int,
        ): WidgetSize {
            val options = runCatching { manager.getAppWidgetOptions(id) }.getOrNull()
            val landscape =
                context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val widthDp = options?.getInt(
                if (landscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,
            )?.takeIf { it > 0 } ?: fallbackWidthDp
            val heightDp = options?.getInt(
                if (landscape) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,
            )?.takeIf { it > 0 } ?: FALLBACK_HEIGHT_DP

            val wide = widthDp >= WIDE_LAYOUT_MIN_DP
            val resources = context.resources
            val density = resources.displayMetrics.density
            val rawWidth = widthDp * density
            val rawHeight = heightDp * density
            val longest = maxOf(rawWidth, rawHeight)
            val scale = if (longest > MAX_BG_BITMAP_PX) MAX_BG_BITMAP_PX / longest else 1f
            val thumbSizePx = resources.getDimensionPixelSize(
                if (wide) R.dimen.widget_art_wide else R.dimen.widget_art_compact,
            ).coerceIn(1, MAX_THUMB_PX)
            val thumbRadiusPx = resources.getDimension(
                if (wide) R.dimen.widget_thumb_radius_wide else R.dimen.widget_thumb_radius_compact,
            )
            return WidgetSize(
                wide = wide,
                widthPx = (rawWidth * scale).roundToInt().coerceAtLeast(1),
                heightPx = (rawHeight * scale).roundToInt().coerceAtLeast(1),
                cornerRadiusPx = resources.getDimension(R.dimen.widget_corner_radius) * scale,
                thumbSizePx = thumbSizePx,
                thumbRadiusPx = thumbRadiusPx,
            )
        }

        private val PROVIDERS = listOf(
            MediaWidgetSquare::class.java to SQUARE_WIDTH_DP,
            MediaWidgetWide::class.java to WIDE_WIDTH_DP,
        )

        private val TRANSPORT_BASE =
            intArrayOf(R.id.widget_previous, R.id.widget_toggle, R.id.widget_next)
        private val TRANSPORT_WIDE_EXTRAS =
            intArrayOf(R.id.widget_like, R.id.widget_shuffle)

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val renderMutex = Mutex()
        private val renderSeq = AtomicLong(0L)

        private const val RENDER_TIMEOUT_MS = 8_000L
        private const val BROADCAST_BUDGET_MS = 8_000L

        private val lastBg = ConcurrentHashMap<Int, Bitmap>()
        private val lastThumb = ConcurrentHashMap<Int, Bitmap>()

        private const val CARD_ALPHA = 255
        private const val MAX_BG_BITMAP_PX = 640f
        private const val MAX_THUMB_PX = 360

        private const val ALPHA_ENABLED = 255
        private const val ALPHA_SUBTLE = 205
        private const val ALPHA_DISABLED = 90

        private const val KEY_NO_ARTWORK = "no-artwork"
        private const val REQUEST_OPEN_PLAYER = 0
    }
}

private const val SQUARE_WIDTH_DP = 110
private const val WIDE_WIDTH_DP = 250
private const val FALLBACK_HEIGHT_DP = 110

class MediaWidgetSquare : MediaWidget() {
    override val fallbackWidthDp = SQUARE_WIDTH_DP
}

class MediaWidgetWide : MediaWidget() {
    override val fallbackWidthDp = WIDE_WIDTH_DP
}
