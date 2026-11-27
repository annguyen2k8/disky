package de.felixnuesse.disky

import de.felixnuesse.disky.cache.ScanCacheKey
import de.felixnuesse.disky.cache.SingleFlightDeduplicator
import de.felixnuesse.disky.cache.VolumeSnapshotCache
import de.felixnuesse.disky.model.StorageLeaf
import de.felixnuesse.disky.model.StorageResult
import de.felixnuesse.disky.model.StorageType
import de.felixnuesse.disky.ui.utils.SortingUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Phase3CacheTest {

    @Test
    fun volumeSnapshotCache_ttlLruAndInvalidation() {
        val now = AtomicLong(1_000L)
        val cache = VolumeSnapshotCache(maxEntries = 2, ttlMs = 5_000L, clock = { now.get() })

        val k1 = ScanCacheKey("Internal", "")
        val k2 = ScanCacheKey("SDCard", "")
        val k3 = ScanCacheKey("USB", "")

        val r1 = StorageResult().apply { used = 100 }
        val r2 = StorageResult().apply { used = 200 }
        val r3 = StorageResult().apply { used = 300 }

        cache.put(k1, r1)
        cache.put(k2, r2)
        assertSame(r1, cache.getIfFresh(k1)) // k1 is now MRU, k2 is LRU

        cache.put(k3, r3) // evicts k2
        assertNull(cache.getIfFresh(k2))
        assertNotNull(cache.getIfFresh(k1))
        assertNotNull(cache.getIfFresh(k3))

        // Advance time past TTL
        now.addAndGet(6_000L)
        assertNull(cache.getIfFresh(k1))
        assertNull(cache.getIfFresh(k3))

        // Invalidate by storage
        cache.put(ScanCacheKey("Internal", ""), r1)
        cache.put(ScanCacheKey("Internal", "Download"), r2)
        cache.put(ScanCacheKey("SDCard", ""), r3)
        cache.invalidateStorage("Internal")
        assertNull(cache.getIfFresh(ScanCacheKey("Internal", "")))
        assertNull(cache.getIfFresh(ScanCacheKey("Internal", "Download")))
        assertSame(r3, cache.getIfFresh(ScanCacheKey("SDCard", "")))
        assertEquals(9, (cache.hits.get() + cache.misses.get()).toInt())
    }

    @Test
    fun singleFlightDeduplicator_sharesInFlightExecution() {
        val dedup = SingleFlightDeduplicator<ScanCacheKey, StorageResult>()
        val executions = AtomicInteger(0)
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        val key = ScanCacheKey("Internal", "")
        val expected = StorageResult().apply { used = 42 }

        try {
            val futures = (0 until 8).map {
                pool.submit(Callable {
                    startGate.await()
                    dedup.execute(key) {
                        executions.incrementAndGet()
                        Thread.sleep(50)
                        expected
                    }
                })
            }
            startGate.countDown()
            val results = futures.map { it.get() }
            results.forEach { assertSame(expected, it) }
            assertEquals(1, executions.get())
            assertEquals(7, dedup.deduplicatedCount.get())
            assertEquals(0, dedup.inFlightCount())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun sortingUtils_sortsSizeDescendingAndNameAscending() {
        val items = listOf(
            StorageLeaf("zeta.txt", StorageType.FILE, 100),
            StorageLeaf("Alpha.txt", StorageType.FILE, 500),
            StorageLeaf("mid.txt", StorageType.FILE, 250)
        )
        val bySize = SortingUtils.sortItems(items, sortBySize = true)
        assertEquals(listOf("Alpha.txt", "mid.txt", "zeta.txt"), bySize.map { it.name })

        val byName = SortingUtils.sortItems(items, sortBySize = false)
        assertEquals(listOf("Alpha.txt", "mid.txt", "zeta.txt"), byName.map { it.name })
    }
}
