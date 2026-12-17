package com.music.bitchord.data

import java.util.Locale

/**
 * Bounded TTL memory cache for Search & Browse pages (#3), offline lyrics
 * cache (#23), and fuzzy typo-tolerant local search matching (#19).
 */
object SmartMemoryCache {

    private data class CacheEntry<T>(
        val value: T,
        val expiresAtMs: Long,
    )

    private const val DEFAULT_TTL_MS = 5 * 60 * 1_000L
    private const val MAX_ENTRIES = 64
    private const val MAX_LYRICS = 250

    private val cacheLock = Any()
    private val entries = LinkedHashMap<String, CacheEntry<Any>>(MAX_ENTRIES, 0.75f, true)
    private val lyricsCache = LinkedHashMap<String, String>(MAX_LYRICS, 0.75f, true)

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(key: String, nowMs: Long = System.currentTimeMillis()): T? = synchronized(cacheLock) {
        val hit = entries[key] ?: return@synchronized null
        if (nowMs > hit.expiresAtMs) {
            entries.remove(key)
            return@synchronized null
        }
        hit.value as? T
    }

    fun <T : Any> put(
        key: String,
        value: T,
        ttlMs: Long = DEFAULT_TTL_MS,
        nowMs: Long = System.currentTimeMillis(),
    ) = synchronized(cacheLock) {
        entries[key] = CacheEntry(value, nowMs + ttlMs)
        while (entries.size > MAX_ENTRIES) {
            val eldest = entries.entries.firstOrNull()?.key ?: break
            entries.remove(eldest)
        }
    }

    fun invalidate(prefix: String) = synchronized(cacheLock) {
        val keys = entries.keys.filter { it.startsWith(prefix) }
        keys.forEach { entries.remove(it) }
    }

    fun putLyrics(videoId: String, lyrics: String) = synchronized(cacheLock) {
        if (lyrics.isBlank()) return@synchronized
        lyricsCache[videoId] = lyrics
        while (lyricsCache.size > MAX_LYRICS) {
            val eldest = lyricsCache.entries.firstOrNull()?.key ?: break
            lyricsCache.remove(eldest)
        }
    }

    fun getLyrics(videoId: String): String? = synchronized(cacheLock) {
        lyricsCache[videoId]
    }

    /**
     * Computes a typo-tolerant similarity score in [0.0, 1.0] (#19) for
     * instant local search suggestions.
     */
    fun fuzzyMatchScore(query: String, candidate: String): Double {
        val q = query.trim().lowercase(Locale.ROOT)
        val c = candidate.trim().lowercase(Locale.ROOT)
        if (q.isEmpty() || c.isEmpty()) return 0.0
        if (c == q) return 1.0
        if (c.startsWith(q)) return 0.95
        if (c.contains(q)) return 0.85

        val dist = levenshtein(q, c)
        val maxLen = maxOf(q.length, c.length)
        val sim = 1.0 - (dist.toDouble() / maxLen)
        return if (sim >= 0.55) sim else 0.0
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }
}
