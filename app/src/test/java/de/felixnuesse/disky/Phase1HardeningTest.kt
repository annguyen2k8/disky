package de.felixnuesse.disky

import android.content.ComponentCallbacks2
import de.felixnuesse.disky.cache.AppMetadata
import de.felixnuesse.disky.cache.AppMetadataCache
import de.felixnuesse.disky.cache.SingleFlightDeduplicator
import de.felixnuesse.disky.model.StoragePrototype
import de.felixnuesse.disky.model.StorageType
import de.felixnuesse.disky.scanner.FsScanner
import de.felixnuesse.disky.scanner.FullyMulticoreFsScanner
import de.felixnuesse.disky.scanner.ScanConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Phase1HardeningTest {

    @Test
    fun singleFlight_waiterCancellationDoesNotAffectOwnerOrOtherWaiters() = runBlocking {
        val dedup = SingleFlightDeduplicator<String, String>()
        val ownerStarted = CompletableDeferred<Unit>()
        val allowOwnerFinish = CompletableDeferred<Unit>()

        val owner = async(Dispatchers.Default) {
            dedup.executeSuspend("k") {
                ownerStarted.complete(Unit)
                allowOwnerFinish.await()
                "owner_done"
            }
        }
        ownerStarted.await()

        val cancelledWaiter = launch(Dispatchers.Default) {
            dedup.executeSuspend("k") { "should_not_run" }
        }
        val healthyWaiter = async(Dispatchers.Default) {
            dedup.executeSuspend("k") { "should_not_run" }
        }

        // Wait briefly so both waiters subscribe to the in-flight future
        delay(30)
        cancelledWaiter.cancel()
        cancelledWaiter.join()
        assertTrue(cancelledWaiter.isCancelled)

        // Owner and healthy waiter must complete cleanly
        allowOwnerFinish.complete(Unit)
        assertEquals("owner_done", owner.await())
        assertEquals("owner_done", healthyWaiter.await())
        assertEquals(0, dedup.inFlightCount())
        assertEquals(2, dedup.deduplicatedCount.get())
    }

    @Test
    fun singleFlight_ownerCancellationClearsInFlightAndUnblocksWaiters() = runBlocking {
        val dedup = SingleFlightDeduplicator<String, String>()
        val ownerStarted = CompletableDeferred<Unit>()

        val owner = launch(Dispatchers.Default) {
            dedup.executeSuspend("k2") {
                ownerStarted.complete(Unit)
                delay(5_000)
                "never"
            }
        }
        ownerStarted.await()

        val waiter = async(Dispatchers.Default) {
            dedup.executeSuspend("k2") { "never" }
        }
        delay(30)
        owner.cancel()
        owner.join()

        var waiterFailedWithCancellation = false
        try {
            waiter.await()
        } catch (_: CancellationException) {
            waiterFailedWithCancellation = true
        }
        assertTrue("Waiter should observe CancellationException when owner cancels", waiterFailedWithCancellation)
        assertEquals("inFlight must not retain stranded entries", 0, dedup.inFlightCount())

        // Subsequent retry must execute fresh
        val retried = dedup.executeSuspend("k2") { "recovered" }
        assertEquals("recovered", retried)
    }

    @Test
    fun appMetadataCache_dedupAsyncTrimAndInvalidation() {
        val cache = AppMetadataCache(maxEntries = 10)
        val loaderCalls = AtomicInteger(0)
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)

        try {
            val futures = (0 until 8).map {
                pool.submit<AppMetadata> {
                    startGate.await()
                    cache.loadAsyncWithLoader("com.example.app", { pkg ->
                        loaderCalls.incrementAndGet()
                        Thread.sleep(30)
                        AppMetadata(label = "Example", icon = null, disabledIcon = null, isEnabled = true)
                    }).get(2, TimeUnit.SECONDS)
                }
            }
            startGate.countDown()
            val results = futures.map { it.get() }
            results.forEach { assertEquals("Example", it.label) }
            assertEquals("Concurrent requests for same package must deduplicate to 1 load", 1, loaderCalls.get())
            assertEquals(0, cache.inFlightCount())
            assertNotNull(cache.getCached("com.example.app"))

            // Package-change invalidation
            cache.onPackageChanged("com.example.app")
            assertNull(cache.getCached("com.example.app"))

            // Trim memory levels
            for (i in 0 until 8) {
                cache.loadAsyncWithLoader("pkg.$i", { p -> AppMetadata(p, null, null, true) }).get()
            }
            assertEquals(8, cache.size())

            cache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            assertEquals(4, cache.size())

            cache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            assertEquals(0, cache.size())
        } finally {
            pool.shutdownNow()
        }
    }

    private fun countFiles(node: StoragePrototype): Pair<Int, Long> {
        if (node.storageType == StorageType.FILE) {
            return 1 to node.getCalculatedSize(false)
        }
        var files = 0
        var bytes = 0L
        for (c in node.getChildren()) {
            val (f, b) = countFiles(c)
            files += f
            bytes += b
        }
        return files to bytes
    }

    @Test
    fun followSymlinksTrue_detectsCyclesAndDuplicatesGracefully() {
        val tempRoot = Files.createTempDirectory("disky_p1_sym_cycle_").toFile()
        try {
            val realDir = File(tempRoot, "real").apply { mkdirs() }
            File(realDir, "payload.bin").writeBytes(ByteArray(300))

            // Cyclic symlink pointing back to root, plus a duplicate symlink pointing to realDir
            Files.createSymbolicLink(File(realDir, "loop_to_root").toPath(), tempRoot.toPath())
            Files.createSymbolicLink(File(tempRoot, "alias_real").toPath(), realDir.toPath())

            val scanner = FullyMulticoreFsScanner(null, ScanConfig(fsConcurrency = 4, followSymlinks = true))
            val root = scanner.scan(tempRoot, "")
            val (files, bytes) = countFiles(root)

            assertEquals("Payload must be counted exactly once despite diamond/cyclic symlinks", 1, files)
            assertEquals(300L, bytes)
            assertTrue("Expected at least 2 skipped symlink cycles/duplicates", scanner.skippedCycles.get() >= 2L)
            assertEquals(0, scanner.errorCount.get())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun fsScanner_followSymlinksFalsePreservedAndTrueSafe() {
        val tempRoot = Files.createTempDirectory("disky_p1_fs_sym_").toFile()
        try {
            val sub = File(tempRoot, "sub").apply { mkdirs() }
            File(sub, "f.bin").writeBytes(ByteArray(50))
            Files.createSymbolicLink(File(sub, "loop").toPath(), tempRoot.toPath())

            val noFollow = FsScanner(null, ScanConfig(fsConcurrency = 2, followSymlinks = false))
            val rootNoFollow = noFollow.scan(tempRoot, "")
            assertEquals(50L, rootNoFollow.getCalculatedSize(true))

            val follow = FsScanner(null, ScanConfig(fsConcurrency = 2, followSymlinks = true))
            val rootFollow = follow.scan(tempRoot, "")
            assertEquals(50L, rootFollow.getCalculatedSize(true))
            assertTrue(follow.skippedCycles.get() >= 1L)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
