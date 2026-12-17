package com.music.bitchord.playback

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Smart Cache Limit & LRU Auto-Cleanup (#24).
 *
 * Keeps app cache directories bounded (default 512 MB) by evicting the oldest
 * accessed files first so storage never bloats silently.
 */
object SmartCacheManager {

    private const val DEFAULT_MAX_BYTES = 512L * 1024L * 1024L

    suspend fun trimIfNeeded(
        context: Context,
        maxBytes: Long = DEFAULT_MAX_BYTES,
    ): Long = withContext(Dispatchers.IO) {
        val cacheRoot = context.cacheDir ?: return@withContext 0L
        val files = cacheRoot.walkTopDown()
            .filter { it.isFile }
            .toList()
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return@withContext total

        val target = (maxBytes * 8L) / 10L
        val sortedOldestFirst = files.sortedBy { it.lastModified() }
        for (file in sortedOldestFirst) {
            if (total <= target) break
            val len = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                total -= len
            }
        }
        total.coerceAtLeast(0L)
    }

    fun currentCacheBytes(context: Context): Long {
        val root: File = context.cacheDir ?: return 0L
        return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}
