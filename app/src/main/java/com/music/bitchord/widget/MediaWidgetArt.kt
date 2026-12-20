package com.music.bitchord.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.LruCache
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.music.bitchord.data.model.CARD_ART_PX
import com.music.bitchord.data.model.HEADER_ART_PX
import com.music.bitchord.data.model.NOTIFICATION_ART_PX
import com.music.bitchord.data.model.PLAYER_ART_MEMORY_CACHE_KEY_EXTRA
import com.music.bitchord.data.model.PLAYER_ART_PX
import com.music.bitchord.data.model.ROW_ART_PX
import com.music.bitchord.data.model.artworkAt
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max

/**
 * Renders the Spotify/Apple Music-style widget visuals:
 * 1. An adaptive dominant-color rounded card backdrop with a diagonal rich gradient,
 *    ambient radial glow tinted by the cover art, and a subtle inner hairline border.
 * 2. A crisp rounded-square album cover thumbnail with a delicate translucent rim.
 *
 * Separating backdrop and thumbnail lets RemoteViews update either layer cleanly,
 * keeps artwork sharp at every launcher grid size, and avoids slow multi-pass CPU blurs.
 */
internal object MediaWidgetArt {

    private data class CardPalette(
        val start: Int,
        val mid: Int,
        val end: Int,
        val glow: Int,
    )

    suspend fun card(
        context: Context,
        artworkUrl: String?,
        widthPx: Int,
        heightPx: Int,
        cornerRadiusPx: Float,
        key: String?,
        alpha: Int = 248,
    ): Bitmap {
        val safeW = widthPx.coerceAtLeast(1)
        val safeH = heightPx.coerceAtLeast(1)
        peekCard(key, safeW, safeH, cornerRadiusPx, alpha)?.let { return it }

        val cover = if (key == null || isCoolingOff(key)) null else loadArtwork(context, artworkUrl, ROW_ART_PX)
        val failed = cover == null && !artworkUrl.isNullOrBlank()
        if (failed && key != null) failures[key] = SystemClock.elapsedRealtime()

        val palette = cover?.let(::extractPalette) ?: DEFAULT_PALETTE
        val composed = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(composed)
        val bounds = RectF(0f, 0f, safeW.toFloat(), safeH.toFloat())
        val radius = cornerRadiusPx.coerceIn(0f, minOf(safeW, safeH) / 2f)

        // Base diagonal gradient extracted from artwork colors (rich, high-contrast for white ink).
        canvas.drawRoundRect(
            bounds,
            radius,
            radius,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f,
                    0f,
                    safeW.toFloat(),
                    safeH.toFloat(),
                    intArrayOf(palette.start, palette.mid, palette.end),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP,
                )
            },
        )

        // Subtle ambient artwork glow emanating behind the thumbnail area (top-left).
        val glowRadius = max(safeW, safeH) * 0.78f
        canvas.drawRoundRect(
            bounds,
            radius,
            radius,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    safeW * 0.18f,
                    safeH * 0.25f,
                    glowRadius.coerceAtLeast(1f),
                    intArrayOf(withAlpha(palette.glow, 0x52), Color.TRANSPARENT),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
            },
        )

        // Top soft specular sheen mimicking Apple Music / glass card elevation.
        canvas.drawRoundRect(
            bounds,
            radius,
            radius,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f,
                    0f,
                    0f,
                    safeH * 0.55f,
                    intArrayOf(0x1CFFFFFF, Color.TRANSPARENT),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
            },
        )

        // Crisp hairline border so the card separates cleanly from light and dark wallpapers.
        val strokePx = (safeH * 0.012f).coerceIn(1f, 2.2f)
        val halfStroke = strokePx / 2f
        canvas.drawRoundRect(
            RectF(halfStroke, halfStroke, safeW - halfStroke, safeH - halfStroke),
            (radius - halfStroke).coerceAtLeast(0f),
            (radius - halfStroke).coerceAtLeast(0f),
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokePx
                shader = LinearGradient(
                    0f,
                    0f,
                    0f,
                    safeH.toFloat(),
                    intArrayOf(0x36FFFFFF, 0x12FFFFFF),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
            },
        )

        val result = if (alpha in 0..254) {
            val translucent = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
            Canvas(translucent).drawBitmap(
                composed,
                0f,
                0f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply { this.alpha = alpha },
            )
            composed.recycle()
            translucent
        } else {
            composed
        }

        if (!failed && key != null) {
            composites.put(cardKey(key, safeW, safeH, cornerRadiusPx, alpha), result)
        }
        return result
    }

    fun peekCard(
        key: String?,
        widthPx: Int,
        heightPx: Int,
        cornerRadiusPx: Float,
        alpha: Int = 248,
    ): Bitmap? =
        key?.let { composites[cardKey(it, widthPx, heightPx, cornerRadiusPx, alpha)] }
            ?.takeIf { !it.isRecycled }

    /**
     * Sharp rounded-square cover art with a faint 1px translucent rim so dark sleeves
     * remain defined against rich dark backdrops. Returns null when unavailable so the
     * layout placeholder (with BitChord mark) shows instead.
     */
    suspend fun roundedSquare(
        context: Context,
        artworkUrl: String?,
        sizePx: Int,
        cornerRadiusPx: Float,
        key: String,
    ): Bitmap? {
        val safeSize = sizePx.coerceAtLeast(1)
        peekRoundedSquare(key, safeSize, cornerRadiusPx)?.let { return it }
        if (isCoolingOff(key)) return null
        val cover = loadArtwork(context, artworkUrl, safeSize)
        if (cover == null) {
            if (!artworkUrl.isNullOrBlank()) failures[key] = SystemClock.elapsedRealtime()
            return null
        }

        val square = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
        Canvas(square).fillCentreCropped(cover)

        val out = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
        val outCanvas = Canvas(out)
        val radius = cornerRadiusPx.coerceIn(0f, safeSize / 2f)
        val bounds = RectF(0f, 0f, safeSize.toFloat(), safeSize.toFloat())
        outCanvas.drawRoundRect(
            bounds,
            radius,
            radius,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                isFilterBitmap = true
                shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            },
        )
        square.recycle()

        val strokePx = (safeSize * 0.015f).coerceIn(1f, 2f)
        val halfStroke = strokePx / 2f
        outCanvas.drawRoundRect(
            RectF(halfStroke, halfStroke, safeSize - halfStroke, safeSize - halfStroke),
            (radius - halfStroke).coerceAtLeast(0f),
            (radius - halfStroke).coerceAtLeast(0f),
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokePx
                color = 0x2EFFFFFF
            },
        )

        composites.put(thumbKey(key, safeSize, cornerRadiusPx), out)
        return out
    }

    fun peekRoundedSquare(key: String, sizePx: Int, cornerRadiusPx: Float): Bitmap? =
        composites[thumbKey(key, sizePx, cornerRadiusPx)]?.takeIf { !it.isRecycled }

    fun clear() {
        composites.evictAll()
        failures.clear()
    }

    // ---- adaptive palette extraction ----

    private fun extractPalette(src: Bitmap): CardPalette {
        val sample = runCatching { Bitmap.createScaledBitmap(src, SAMPLE_PX, SAMPLE_PX, true) }
            .getOrNull() ?: return DEFAULT_PALETTE
        val w = sample.width
        val h = sample.height
        val pixels = IntArray(w * h)
        sample.getPixels(pixels, 0, w, 0, 0, w, h)
        if (sample !== src) sample.recycle()

        val hsv = FloatArray(3)
        var bestR = 0f
        var bestG = 0f
        var bestB = 0f
        var bestWeight = 0f

        var avgR = 0f
        var avgG = 0f
        var avgB = 0f
        var avgCount = 0f

        for (color in pixels) {
            val a = Color.alpha(color)
            if (a < 180) continue
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            avgR += r
            avgG += g
            avgB += b
            avgCount += 1f

            Color.RGBToHSV(r, g, b, hsv)
            val sat = hsv[1]
            val value = hsv[2]
            // Prefer vibrant mid-tone pixels while gently penalizing near-white/near-black noise.
            val lumScore = 1f - abs(value - 0.52f) * 1.4f
            if (lumScore <= 0.08f) continue
            val satScore = sat * sat * 3.2f + 0.08f
            val weight = satScore * lumScore
            bestR += r * weight
            bestG += g * weight
            bestB += b * weight
            bestWeight += weight
        }

        val dominant = if (bestWeight > 0.001f) {
            Color.rgb(
                (bestR / bestWeight).toInt().coerceIn(0, 255),
                (bestG / bestWeight).toInt().coerceIn(0, 255),
                (bestB / bestWeight).toInt().coerceIn(0, 255),
            )
        } else if (avgCount > 0f) {
            Color.rgb(
                (avgR / avgCount).toInt().coerceIn(0, 255),
                (avgG / avgCount).toInt().coerceIn(0, 255),
                (avgB / avgCount).toInt().coerceIn(0, 255),
            )
        } else {
            return DEFAULT_PALETTE
        }

        val baseHsv = FloatArray(3)
        Color.colorToHSV(dominant, baseHsv)
        val hue = baseHsv[0]
        val isNearNeutral = baseHsv[1] < 0.14f

        val startSat = if (isNearNeutral) baseHsv[1].coerceAtMost(0.16f) else baseHsv[1].coerceIn(0.32f, 0.72f)
        val startVal = if (isNearNeutral) 0.28f else baseHsv[2].coerceIn(0.34f, 0.54f)
        val start = Color.HSVToColor(floatArrayOf(hue, startSat, startVal))

        val midHue = (hue + 10f) % 360f
        val midSat = if (isNearNeutral) startSat * 0.9f else (startSat * 0.92f).coerceIn(0.24f, 0.62f)
        val mid = Color.HSVToColor(floatArrayOf(midHue, midSat, (startVal * 0.58f).coerceIn(0.15f, 0.30f)))
        lastDominantColor = mid

        val endHue = (hue + 22f) % 360f
        val endSat = if (isNearNeutral) startSat * 0.8f else (startSat * 0.80f).coerceIn(0.18f, 0.50f)
        val end = Color.HSVToColor(floatArrayOf(endHue, endSat, 0.10f))

        val glowSat = if (isNearNeutral) 0.12f else (startSat * 1.15f).coerceIn(0.40f, 0.85f)
        val glow = Color.HSVToColor(floatArrayOf(hue, glowSat, 0.78f))

        return CardPalette(start = start, mid = mid, end = end, glow = glow)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    // ---- artwork loading ----

    private fun isCoolingOff(key: String?): Boolean {
        val failedAt = key?.let { failures[it] } ?: return false
        val since = SystemClock.elapsedRealtime() - failedAt
        if (since in 0 until FAILURE_COOLDOWN_MS) return true
        failures.remove(key)
        return false
    }

    private suspend fun loadArtwork(context: Context, url: String?, longestSidePx: Int): Bitmap? {
        if (url.isNullOrBlank()) return null
        val px = artPxFor(longestSidePx)
        val fallbackPx = NOTIFICATION_ART_PX.takeIf { it != px }
        return load(context, url, px) ?: fallbackPx?.let { load(context, url, it) }
    }

    private suspend fun load(context: Context, url: String, px: Int): Bitmap? {
        val request = ImageRequest.Builder(context)
            .data(url.artworkAt(px) ?: url)
            .size(px)
            .apply {
                if (px == PLAYER_ART_PX) {
                    memoryCacheKeyExtra(PLAYER_ART_MEMORY_CACHE_KEY_EXTRA, px.toString())
                }
            }
            .allowHardware(false)
            .build()
        val result = runCatching { SingletonImageLoader.get(context).execute(request) }.getOrNull()
        return (result as? SuccessResult)?.image?.toBitmap()
    }

    private fun artPxFor(longestSidePx: Int): Int = when {
        longestSidePx <= ROW_ART_PX -> ROW_ART_PX
        longestSidePx <= CARD_ART_PX -> CARD_ART_PX
        longestSidePx <= NOTIFICATION_ART_PX -> NOTIFICATION_ART_PX
        longestSidePx <= HEADER_ART_PX -> HEADER_ART_PX
        else -> PLAYER_ART_PX
    }

    private fun Canvas.fillCentreCropped(src: Bitmap) {
        val scale = maxOf(width.toFloat() / src.width, height.toFloat() / src.height)
        val sampleW = (width / scale).coerceAtMost(src.width.toFloat())
        val sampleH = (height / scale).coerceAtMost(src.height.toFloat())
        val left = (src.width - sampleW) / 2f
        val top = (src.height - sampleH) / 2f
        drawBitmap(
            src,
            Rect(
                left.toInt(),
                top.toInt(),
                (left + sampleW).toInt(),
                (top + sampleH).toInt(),
            ),
            Rect(0, 0, width, height),
            Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true },
        )
    }

    private fun cardKey(key: String, w: Int, h: Int, r: Float, alpha: Int) =
        "card|$key|$w|$h|${r.toInt()}|$alpha"

    private fun thumbKey(key: String, sizePx: Int, r: Float) =
        "thumb|$key|$sizePx|${r.toInt()}"

    private val DEFAULT_PALETTE = CardPalette(
        start = 0xFF27344A.toInt(),
        mid = 0xFF1A2230.toInt(),
        end = 0xFF0D1119.toInt(),
        glow = 0xFF4F6B96.toInt(),
    )

    private const val SAMPLE_PX = 24
    private const val FAILURE_COOLDOWN_MS = 30_000L

    private val composites = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    @Volatile
    var lastDominantColor: Int = 0xFF1A2230.toInt()
        private set

    private val failures = ConcurrentHashMap<String, Long>()
}
