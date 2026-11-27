package de.felixnuesse.disky.cache

import de.felixnuesse.disky.model.StorageResult
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ScanCacheKey(val storage: String, val subpath: String)

class VolumeSnapshotCache(
    private val maxEntries: Int = 3,
    private val ttlMs: Long = 300_000L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private data class Entry(val result: StorageResult, val storedAtMs: Long)

    private val lock = ReentrantLock()
    private val map = object : LinkedHashMap<ScanCacheKey, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ScanCacheKey, Entry>?): Boolean {
            return size > maxEntries.coerceAtLeast(1)
        }
    }

    val hits = AtomicLong(0L)
    val misses = AtomicLong(0L)

    fun getIfFresh(key: ScanCacheKey): StorageResult? {
        val now = clock()
        lock.withLock {
            val entry = map[key]
            if (entry == null) {
                misses.incrementAndGet()
                return null
            }
            if ((now - entry.storedAtMs) > ttlMs) {
                map.remove(key)
                misses.incrementAndGet()
                return null
            }
            hits.incrementAndGet()
            return entry.result
        }
    }

    fun put(key: ScanCacheKey, result: StorageResult) {
        val now = clock()
        lock.withLock {
            map[key] = Entry(result, now)
        }
    }

    fun invalidateStorage(storage: String) {
        lock.withLock {
            val it = map.entries.iterator()
            while (it.hasNext()) {
                if (it.next().key.storage == storage) {
                    it.remove()
                }
            }
        }
    }

    fun clear() {
        lock.withLock {
            map.clear()
        }
    }

    fun size(): Int = lock.withLock { map.size }

    fun hitRatio(): Double {
        val h = hits.get()
        val total = h + misses.get()
        return if (total == 0L) 0.0 else h.toDouble() / total.toDouble()
    }
}
