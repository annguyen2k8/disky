package de.felixnuesse.disky.cache

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deduplicates concurrent in-flight executions for the same key (single-flight pattern).
 */
class SingleFlightDeduplicator<K, V> {

    private val inFlight = ConcurrentHashMap<K, CompletableFuture<V>>()
    val deduplicatedCount = AtomicInteger(0)

    fun execute(key: K, supplier: () -> V): V {
        val newFuture = CompletableFuture<V>()
        val existing = inFlight.putIfAbsent(key, newFuture)
        if (existing != null) {
            deduplicatedCount.incrementAndGet()
            return existing.get()
        }
        return try {
            val value = supplier()
            newFuture.complete(value)
            value
        } catch (t: Throwable) {
            newFuture.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, newFuture)
        }
    }

    fun inFlightCount(): Int = inFlight.size
}
