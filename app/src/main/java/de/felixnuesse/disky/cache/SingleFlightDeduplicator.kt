package de.felixnuesse.disky.cache

import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Deduplicates concurrent in-flight executions for the same key (single-flight pattern).
 * Supports both blocking callers and coroutine callers with independent waiter cancellation.
 */
class SingleFlightDeduplicator<K, V> {

    private val inFlight = ConcurrentHashMap<K, CompletableFuture<V>>()
    val deduplicatedCount = AtomicInteger(0)

    fun execute(key: K, supplier: () -> V): V {
        val newFuture = CompletableFuture<V>()
        val existing = inFlight.putIfAbsent(key, newFuture)
        if (existing != null) {
            deduplicatedCount.incrementAndGet()
            return awaitBlocking(existing)
        }
        return try {
            val value = supplier()
            inFlight.remove(key, newFuture)
            newFuture.complete(value)
            value
        } catch (t: Throwable) {
            inFlight.remove(key, newFuture)
            newFuture.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, newFuture)
        }
    }

    suspend fun executeSuspend(key: K, supplier: suspend () -> V): V {
        val newFuture = CompletableFuture<V>()
        val existing = inFlight.putIfAbsent(key, newFuture)
        if (existing != null) {
            deduplicatedCount.incrementAndGet()
            return awaitCancellable(existing)
        }
        return try {
            val value = supplier()
            inFlight.remove(key, newFuture)
            newFuture.complete(value)
            value
        } catch (t: Throwable) {
            inFlight.remove(key, newFuture)
            newFuture.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, newFuture)
        }
    }

    private fun awaitBlocking(future: CompletableFuture<V>): V {
        try {
            return future.get()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
    }

    private suspend fun awaitCancellable(future: CompletableFuture<V>): V =
        suspendCancellableCoroutine { cont ->
            val completionStage = future.whenComplete { result, error ->
                if (cont.isActive) {
                    if (error != null) {
                        val root = if (error is CompletionException && error.cause != null) {
                            error.cause!!
                        } else {
                            error
                        }
                        cont.resumeWithException(root)
                    } else {
                        cont.resume(result)
                    }
                }
            }
            cont.invokeOnCancellation {
                // Cancel only our derived completion listener; never cancel the shared owner future.
                completionStage.cancel(false)
            }
        }

    fun inFlightCount(): Int = inFlight.size
}
