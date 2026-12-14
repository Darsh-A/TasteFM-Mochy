package com.tastefm

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * In-flight request coalescing + TTL cache (including short-TTL negative entries for HTTP 204/errors)
 * so parallel Mochy Home calls (shelves, topStats, history, radio) share one network fetch.
 */
internal class CoalescingHttpCache<V : Any>(
    private val maxEntries: Int = 192,
    private val positiveTtlMs: Long = 180_000L,
    private val negativeTtlMs: Long = 75_000L,
) {
    private data class CacheSlot(val expiresAtMs: Long, val value: Any)

    private object NegativeSentinel

    private val entries = ConcurrentHashMap<String, CacheSlot>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    @Suppress("UNCHECKED_CAST")
    suspend fun getOrFetch(
        key: String,
        ttlMs: Long = positiveTtlMs,
        fetcher: suspend () -> V?,
    ): V? {
        val now = System.currentTimeMillis()
        entries[key]?.let { slot ->
            if (now < slot.expiresAtMs) {
                return if (slot.value === NegativeSentinel) null else slot.value as V
            }
        }

        val lock = locks.computeIfAbsent(key) { Mutex() }
        return lock.withLock {
            val recheckNow = System.currentTimeMillis()
            entries[key]?.let { slot ->
                if (recheckNow < slot.expiresAtMs) {
                    return@withLock if (slot.value === NegativeSentinel) null else slot.value as V
                }
            }
            val fetched = fetcher()
            if (entries.size >= maxEntries) evictExpiredOrOldest(recheckNow)
            val expiry = recheckNow + if (fetched != null) ttlMs else negativeTtlMs
            entries[key] = CacheSlot(expiry, fetched ?: NegativeSentinel)
            fetched
        }
    }

    fun clear() {
        entries.clear()
    }

    private fun evictExpiredOrOldest(now: Long) {
        val iterator = entries.entries.iterator()
        var removed = 0
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now >= entry.value.expiresAtMs || removed < maxEntries / 4) {
                iterator.remove()
                removed++
            }
        }
        if (locks.size > maxEntries * 2) {
            val lockIter = locks.entries.iterator()
            while (lockIter.hasNext()) {
                val e = lockIter.next()
                if (!e.value.isLocked && !entries.containsKey(e.key)) {
                    lockIter.remove()
                }
            }
        }
    }
}
