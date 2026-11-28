package de.felixnuesse.disky

import de.felixnuesse.disky.cache.AppMetadata
import de.felixnuesse.disky.cache.AppMetadataCache
import de.felixnuesse.disky.model.StorageBranch
import de.felixnuesse.disky.model.StorageLeaf
import de.felixnuesse.disky.model.StorageResult
import de.felixnuesse.disky.model.StorageType
import de.felixnuesse.disky.ui.utils.SortingUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger

class ReleaseAcceptanceTest {

    private fun resolveRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (!File(dir, "app/build.gradle.kts").exists()) {
            dir = dir.parentFile ?: break
        }
        return dir
    }

    @Test
    fun storageResult_serializationRoundTripRestoresParentTree() {
        val root = StorageBranch("/storage/emulated/0", StorageType.FOLDER)
        val sub = StorageBranch("Download", StorageType.FOLDER)
        val leaf = StorageLeaf("sample.bin", StorageType.FILE, 2048L)
        sub.addChildren(leaf)
        root.addChildren(sub)

        val result = StorageResult().apply {
            rootElement = root
            free = 100_000L
            used = root.getCalculatedSize(true)
            total = 200_000L
            isPartialScan = false
        }

        val json = result.asJsonString()
        val decoded = StorageResult.fromString(json)
        val decodedRoot = decoded.rootElement!!
        val decodedSub = decodedRoot.getChildren().first()
        val decodedLeaf = decodedSub.getChildren().first()

        assertEquals(2048L, decoded.used)
        assertEquals(100_000L, decoded.free)
        assertEquals(200_000L, decoded.total)
        assertSame(decodedRoot, decodedSub.parent)
        assertSame(decodedSub, decodedLeaf.parent)
        assertEquals("/storage/emulated/0/Download/sample.bin", decodedLeaf.getParentPath())
    }

    @Test
    fun appMetadataCache_lruEvictionAndFailureRetryRecovery() {
        val cache = AppMetadataCache(maxEntries = 2)
        cache.loadAsyncWithLoader("pkg.a", { AppMetadata("A", null, null, true) }).get()
        cache.loadAsyncWithLoader("pkg.b", { AppMetadata("B", null, null, true) }).get()
        // Touch pkg.a so pkg.b becomes LRU
        assertEquals("A", cache.getCached("pkg.a")?.label)
        cache.loadAsyncWithLoader("pkg.c", { AppMetadata("C", null, null, true) }).get()

        assertEquals(2, cache.size())
        assertNull(cache.getCached("pkg.b"))
        assertEquals("A", cache.getCached("pkg.a")?.label)
        assertEquals("C", cache.getCached("pkg.c")?.label)

        // Loader failure must clean up inFlight and allow subsequent retry
        val attempts = AtomicInteger(0)
        var failed = false
        try {
            cache.loadAsyncWithLoader("pkg.flaky", {
                if (attempts.incrementAndGet() == 1) {
                    throw IllegalStateException("Transient IPC error")
                }
                AppMetadata("Recovered", null, null, true)
            }).get()
        } catch (_: ExecutionException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(0, cache.inFlightCount())

        val recovered = cache.loadAsyncWithLoader("pkg.flaky", {
            AppMetadata("Recovered", null, null, true)
        }).get()
        assertEquals("Recovered", recovered.label)
        assertEquals(0, cache.inFlightCount())
    }

    @Test
    fun sortingUtils_handlesEmptyAndEqualSizedLists() {
        assertTrue(SortingUtils.sortItems(emptyList(), sortBySize = true).isEmpty())
        assertTrue(SortingUtils.sortItems(emptyList(), sortBySize = false).isEmpty())

        val equal = listOf(
            StorageLeaf("b.txt", StorageType.FILE, 100L),
            StorageLeaf("A.txt", StorageType.FILE, 100L),
            StorageLeaf("c.txt", StorageType.FILE, 100L)
        )
        val byName = SortingUtils.sortItems(equal, sortBySize = false)
        assertEquals(listOf("A.txt", "b.txt", "c.txt"), byName.map { it.name })
    }

    @Test
    fun proguardRulesAndVerificationScript_enforceReleaseGuards() {
        val root = resolveRepoRoot()
        val proguard = File(root, "app/proguard-rules.pro").readText()
        listOf(
            "de.felixnuesse.disky.worker.BackgroundWorker",
            "de.felixnuesse.disky.background.ErrorCopyReceiver",
            "de.felixnuesse.disky.background.ScanService",
            "de.felixnuesse.disky.model.**"
        ).forEach { rule ->
            assertTrue("Missing ProGuard keep rule for $rule", proguard.contains(rule))
        }

        val verifyScript = File(root, "scripts/verify-release-apk.sh").readText()
        assertTrue(verifyScript.contains("--allow-unsigned"))
        assertTrue(verifyScript.contains("application-debuggable"))
        assertTrue(verifyScript.contains("apksigner.jar"))
        assertTrue(verifyScript.contains("ErrorCopyReceiver"))
        assertTrue(verifyScript.contains("ScanService"))
    }
}
